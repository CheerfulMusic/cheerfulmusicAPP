<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { locale, t } from '../../../shared/i18n/index'
import type { PlayableTrack } from '../../../shared/player/store'
import { platform } from '../../../platform'
import { ApiError, currentCreatorId } from '../../../shared/http/api-client'
import { createSongShareVideo, getPlaybackLyrics, getSongShareVideo, songShareVideoFile } from '../api/detail'
import { copyInternationalShareLink, internationalShareChannels, shareInternationalCard, youtubeUploadUrl } from '../model/international-song-sharing'
import { chorusStart, preferredShareExcerpt, shareVideoFilename, videoShareData, type ShareVideoReadiness } from '../model/song-share-video'
import { cachedShareVideoJob, clearShareVideoJobs, forgetShareVideoJob, rememberShareVideoJob } from '../model/share-video-job-cache'
import { browserSongVideoType, recordBrowserSongVideo } from '../model/browser-song-share-video'

type Channel = typeof internationalShareChannels[number]['id']
const props = defineProps<{ work: string; asset: string; track: PlayableTrack; lyrics: string; artist: string;
  link: string; target?: Channel; insideWechat: boolean; contextKey?: string; youtubePreparation?: boolean }>()
const emit = defineEmits<{
  readiness: [value: ShareVideoReadiness]
  'youtube-handoff': [result: 'shared' | 'cancelled' | 'unavailable', context: string]
}>()
const panel = ref<HTMLElement>()
const copyInput = ref<HTMLInputElement>()
const readingLyrics = ref(true)
const hasChorus = ref(false)
const generationFailed = ref(false)
const status = ref('')
const busy = ref(false)
const sending = ref(false)
const video = ref<File>()
const preview = ref('')
const audioDownload = ref('')
const videoDownload = ref('')
const filePhase = ref<ShareVideoReadiness['filePhase']>('idle')
const localAvailable = ref(false)
const localRecording = ref(false)
const filename = computed(() => shareVideoFilename(props.track.title))
const targetName = computed(() => {
  const channel = internationalShareChannels.find(value => value.id === props.target)
  return channel ? (locale.value === 'en' ? channel.label : channel.chineseLabel) : ''
})
let alive = true
let turn = 0
let transfer: AbortController | undefined
let startMillis = 0
let pendingJob: string | undefined
let chorusRenderFailed = false
const owner = currentCreatorId()
const context = props.contextKey ?? ''
const ownerCurrent = () => owner === currentCreatorId() && context === (props.contextKey ?? '')

const readiness = computed<ShareVideoReadiness>(() => {
  const downloadReady = !!videoDownload.value
  const canHandoff = filePhase.value === 'ready' && !props.insideWechat && !!shareData('youtube')
  return {
    context: props.contextKey ?? '',
    phase: generationFailed.value && !downloadReady ? 'failed'
      : canHandoff ? 'file-ready' : downloadReady ? 'download-ready' : 'preparing',
    filePhase: filePhase.value, downloadReady, canHandoff,
  }
})
watch(readiness, value => emit('readiness', value), { immediate: true })

function identityChanged() {
  clearShareVideoJobs()
  ++turn
  clearVideo()
  busy.value = false
}
watch(() => props.youtubePreparation, youtube => {
  if (!youtube && chorusRenderFailed && startMillis > 0 && !pendingJob && ownerCurrent()) {
    chorusRenderFailed = false
    startMillis = 0
    hasChorus.value = false
    void generate(true)
  }
})

onMounted(async () => {
  window.addEventListener('qingfeng:identity-changed', identityChanged)
  let timer: number | undefined
  try {
    const snapshot = await Promise.race([getPlaybackLyrics(props.work, props.asset),
      new Promise<undefined>(resolve => { timer = window.setTimeout(resolve, 2500) })])
    if (!alive || !ownerCurrent()) return
    if (snapshot?.status === 'READY') {
      const cue = chorusStart(snapshot.text, snapshot.lines)
        ?? preferredShareExcerpt(props.lyrics, snapshot.lines)
      if (cue !== undefined && cue <= 3585) {
        startMillis = Math.round(cue * 10) * 100
        hasChorus.value = true
      }
    }
  } catch { /* Use the opening excerpt when timed lyrics are unavailable. */ }
  finally { clearTimeout(timer) }
  if (!alive || !ownerCurrent()) return
  readingLyrics.value = false
  void generate()
})
function clearVideo() {
  transfer?.abort()
  if (preview.value.startsWith('blob:')) URL.revokeObjectURL(preview.value)
  preview.value = ''
  videoDownload.value = ''
  audioDownload.value = ''
  video.value = undefined
  filePhase.value = 'idle'
}
async function awaitRender(start: number, current: () => boolean) {
  const cached = cachedShareVideoJob(owner, context, start)
  if (cached?.state === 'RATE_LIMITED') throw new ApiError('视频生成任务较多，请稍后手动重试。', 429)
  const existing = pendingJob ?? cached?.id
  let job = existing ? await getSongShareVideo(props.work, props.asset, existing)
    : await createSongShareVideo(props.work, props.asset, start)
  if (current() && (job.state === 'PENDING' || job.state === 'READY')) {
    rememberShareVideoJob(owner, context, start, job.id, job.state)
  }
  const deadline = Date.now() + 25_000
  while (current() && job.state === 'PENDING' && Date.now() < deadline) {
    pendingJob = job.id
    await new Promise(resolve => setTimeout(resolve, 1300))
    if (current()) {
      job = await getSongShareVideo(props.work, props.asset, job.id)
      if (current() && (job.state === 'PENDING' || job.state === 'READY')) {
        rememberShareVideoJob(owner, context, start, job.id, job.state)
      }
    }
  }
  if (current() && job.state !== 'PENDING') {
    pendingJob = undefined
    if (job.state === 'FAILED' || job.state === 'MISSING') forgetShareVideoJob(owner, context, start)
  }
  return job
}
async function generate(force = false) {
  if (!ownerCurrent() || busy.value || readingLyrics.value) return
  if (force) {
    pendingJob = undefined
    chorusRenderFailed = false
    forgetShareVideoJob(owner, context, startMillis)
  }
  clearVideo()
  status.value = ''
  generationFailed.value = false
  busy.value = true
  const task = ++turn
  const current = () => alive && task === turn && ownerCurrent()
  const offerLocal = () => { if (current()) localAvailable.value = !!browserSongVideoType() }
  const offerTimer = setTimeout(offerLocal, 5000)
  try {
    let job = await awaitRender(startMillis, current)
    if (current() && startMillis > 0 && job.state === 'FAILED') {
      if (props.youtubePreparation) chorusRenderFailed = true
      else {
        // A legacy timestamp can outlast its recorded audio. Try the start once.
        startMillis = 0
        hasChorus.value = false
        job = await awaitRender(startMillis, current)
      }
    }
    if (!current()) return
    if (job.state !== 'READY') throw new Error('Share clip is not ready')
    chorusRenderFailed = false
    const fileUrl = songShareVideoFile(props.work, props.asset, job.id)
    preview.value = fileUrl
    videoDownload.value = fileUrl + '?download=true'
    audioDownload.value = fileUrl + '?audio=true&download=true'
    busy.value = false
    localAvailable.value = false
    clearTimeout(offerTimer)
    // Stream the preview immediately. Only devices that can hand off a file need a copy in memory.
    if (props.insideWechat || typeof navigator.canShare !== 'function' || typeof navigator.share !== 'function') {
      filePhase.value = 'unavailable'
      return
    }
    filePhase.value = 'loading'
    const controller = new AbortController()
    transfer = controller
    const timeout = setTimeout(() => controller.abort(), 20_000)
    try {
      const response = await fetch(fileUrl, {
        credentials: platform.kind === 'web' ? 'same-origin' : 'include', signal: controller.signal,
      })
      if (!response.ok || response.headers.get('content-type')?.split(';')[0] !== 'video/mp4') return
      const blob = await response.blob()
      if (current() && blob.size) {
        video.value = new File([blob], filename.value, { type: 'video/mp4' })
        filePhase.value = shareData('youtube') ? 'ready' : 'unavailable'
      }
    } catch { /* The authorized streaming and download URLs remain usable. */ }
    finally {
      clearTimeout(timeout)
      if (current() && filePhase.value === 'loading') filePhase.value = 'unavailable'
    }
  } catch (cause) {
    if (current()) {
      if (cause instanceof ApiError && cause.status === 404) {
        pendingJob = undefined
        forgetShareVideoJob(owner, context, startMillis)
      }
      if (cause instanceof ApiError && cause.status === 429 && props.youtubePreparation) {
        rememberShareVideoJob(owner, context, startMillis, '', 'RATE_LIMITED')
      }
      generationFailed.value = true
      offerLocal()
      status.value = pendingJob ? '服务端仍在处理，可稍后查看进度。'
        : cause instanceof ApiError && cause.status === 429 ? '视频生成任务较多，请稍后手动重试。'
          : cause instanceof ApiError && cause.status === 403 ? '当前账号无权生成或下载视频，请检查账号权益。'
            : cause instanceof ApiError && cause.status === 404 ? '歌曲分享或视频任务已失效，请刷新分享状态后重试。'
          : '有声封面生成失败，请重试。'
    }
  } finally {
    clearTimeout(offerTimer)
    if (current()) busy.value = false
  }
}
function retryGeneration() {
  if (chorusRenderFailed && props.youtubePreparation && startMillis > 0) {
    startMillis = 0
    hasChorus.value = false
    chorusRenderFailed = false
  }
  void generate(!pendingJob)
}
async function generateLocally() {
  if (!ownerCurrent() || !localAvailable.value || localRecording.value) return
  const task = ++turn
  clearVideo()
  const controller = new AbortController()
  transfer = controller
  localRecording.value = busy.value = true
  status.value = ''
  generationFailed.value = false
  const timeout = setTimeout(() => controller.abort(), 60_000)
  try {
    const result = await recordBrowserSongVideo({
      title: props.track.title, artist: props.artist, cover: props.track.cover, link: props.link,
      scanLabel: t('扫码试听'),
    }, props.track.audio, startMillis / 1000, controller.signal)
    if (!alive || task !== turn || !ownerCurrent()) return
    if (result.start === 0) hasChorus.value = false
    video.value = new File([result.blob], filename.value, { type: 'video/mp4' })
    preview.value = videoDownload.value = URL.createObjectURL(result.blob)
    filePhase.value = shareData('youtube') ? 'ready' : 'unavailable'
    localAvailable.value = false
  } catch {
    if (alive && task === turn && ownerCurrent()) {
      generationFailed.value = true
      status.value = '本机生成未完成，请重试或查看服务端进度。'
    }
  } finally {
    clearTimeout(timeout)
    if (alive && task === turn && ownerCurrent()) localRecording.value = busy.value = false
  }
}
function previewFailed() {
  if (!preview.value) return
  localAvailable.value = !!browserSongVideoType()
  generationFailed.value = true
  status.value = '视频预览未能加载，可重试或下载视频。'
}
function shareData(target: Channel | undefined) {
  return videoShareData(video.value, props.track.title, props.link, target === 'instagram')
}
const canSend = computed(() => !props.insideWechat && !!shareData(props.target))
function send(target = props.target) {
  if (!ownerCurrent() || props.insideWechat || sending.value || !preview.value) return false
  const data = shareData(target)
  if (!data) return false
  sending.value = true
  status.value = ''
  void shareInternationalCard(data).then(result => {
    if (!alive || !ownerCurrent()) return
    if (target === 'youtube') emit('youtube-handoff', result, context)
    if (result === 'unavailable') status.value = target === 'wechat'
      ? '保存视频后，在微信聊天中发送，好友可直接播放。'
      : '请保存视频后在目标应用上传。'
    sending.value = false
  })
  return true
}
function beginDownload() {
  if (!alive || !ownerCurrent() || !videoDownload.value) return false
  const anchor = document.createElement('a')
  anchor.href = videoDownload.value
  anchor.download = filename.value
  anchor.rel = 'noopener noreferrer'
  document.body.appendChild(anchor)
  try { anchor.click(); return true }
  finally { anchor.remove() }
}
async function copy() {
  if (!ownerCurrent()) return
  const copied = await copyInternationalShareLink(props.link, copyInput.value, () => alive && ownerCurrent())
  if (!alive || !ownerCurrent()) return
  status.value = copied ? '复制成功' : '请选中链接手动复制。'
  if (!copied) {
    await nextTick()
    copyInput.value?.focus()
  }
}
function focusControls() {
  panel.value?.scrollIntoView?.({ block: 'nearest' })
  panel.value?.querySelector('h3')?.focus({ preventScroll: true })
}
function guardVideoAction(event: Event) {
  if (!alive || !ownerCurrent()) event.preventDefault()
}
function guardPreview(event: Event) {
  if (ownerCurrent()) return
  const player = event.target as HTMLVideoElement
  player.pause()
  ++turn
  clearVideo()
}
defineExpose({ focusControls, send, beginDownload })
onBeforeUnmount(() => {
  window.removeEventListener('qingfeng:identity-changed', identityChanged)
  alive = false
  ++turn
  clearVideo()
})
</script>

<template>
  <section ref="panel" class="share-video-composer" aria-labelledby="share-video-title" :aria-busy="readingLyrics || busy">
    <div class="share-video-text">
      <h3 id="share-video-title" tabindex="-1">{{ t('有声封面') }}</h3>
      <p>{{ t(hasChorus ? '15 秒副歌 · 9:16 · 1080 × 1920' : '15 秒试听 · 9:16 · 1080 × 1920') }}</p>
    </div>
    <div v-if="preview" class="share-video-result">
      <video :src="preview" controls playsinline preload="metadata" :aria-label="t('有声封面预览')" @error="previewFailed" @play="guardPreview"></video>
      <div class="share-video-result-info">
        <strong>{{ track.title }}</strong>
        <span v-if="artist">{{ artist }}</span>
        <p v-if="target === 'wechat'">{{ t(canSend
          ? '在系统分享菜单中选择微信，再选择要发送的聊天。'
          : '保存视频后，在微信聊天中发送，好友可直接播放。') }}</p>
        <p v-if="target === 'wechat'">{{ t('如果微信只带入了视频，请一并发送完整歌曲链接。') }}</p>
        <p v-else-if="target === 'instagram'">{{ t('上传到 Instagram 快拍后，用链接贴纸添加歌曲短链。') }}</p>
        <p v-else-if="targetName">{{ t('保存视频后，在{platform}上传，并在支持的链接位置粘贴歌曲短链。', { platform: targetName }) }}</p>
        <p v-else>{{ t('保存视频后，在目标应用上传。') }}</p>
      </div>
    </div>
    <p v-if="readingLyrics || busy" role="status">{{ t(localRecording ? '正在本机生成 15 秒有声封面…' : '正在生成有声封面…') }}</p>
    <p v-else-if="target === 'youtube' && filePhase === 'loading'" role="status">{{ t('正在准备视频文件…') }}</p>
    <div class="share-video-actions">
      <button v-if="localAvailable && !localRecording" type="button" class="primary" @click="generateLocally">{{ t('在本机生成') }}</button>
      <button v-if="generationFailed" type="button" @click="retryGeneration">{{ t(pendingJob ? '查看进度' : '重试') }}</button>
      <button v-if="canSend" type="button" class="primary" :disabled="sending" @click="send()">
        {{ t(target === 'wechat' ? '分享到微信' : '分享视频') }}
      </button>
      <a v-if="videoDownload" :class="{ primary: !canSend }" :href="videoDownload" :download="filename" @click="guardVideoAction">{{ t('保存视频') }}</a>
      <a v-if="target === 'youtube' && videoDownload" :href="youtubeUploadUrl" target="_blank" rel="noopener noreferrer" @click="guardVideoAction">{{ t('打开 YouTube 上传页面') }}</a>
      <a v-if="preview && target === 'wechat' && !insideWechat && !canSend" href="weixin://" @click="guardVideoAction">{{ t('打开微信') }}</a>
      <a v-if="audioDownload" :href="audioDownload" download @click="guardVideoAction">{{ t('保存试听音频') }}</a>
      <button v-if="preview" type="button" @click="copy">{{ t(target === 'wechat' ? '复制完整歌曲链接' : '复制歌曲链接') }}</button>
    </div>
    <p v-if="preview && insideWechat">{{ t('微信未显示保存入口时，请用系统浏览器打开后再保存视频。') }}</p>
    <p v-if="status" role="status">{{ t(status) }}</p>
    <input v-if="status === '请选中链接手动复制。'" ref="copyInput" :value="link" readonly
      :aria-label="t('歌曲分享链接')" @focus="($event.target as HTMLInputElement).select()">
  </section>
</template>

<style scoped>
.share-video-composer { margin: 14px 0 4px; padding: 14px; border: 1px solid #dfddd2; border-radius: 16px; background: #f5f1e8; color: #151e17; }
.share-video-text h3 { margin: 0; font-size: 1.1rem; }
.share-video-composer p { margin: 6px 0; color: #535a52; line-height: 1.4; }
.share-video-result { display: grid; grid-template-columns: minmax(84px, 132px) minmax(0, 1fr); gap: 14px; align-items: center; margin: 12px 0; }
.share-video-result video { width: 100%; aspect-ratio: 9 / 16; background: #211b20; border-radius: 12px; }
.share-video-result-info { overflow-wrap: anywhere; }
.share-video-result-info span { display: block; color: #535a52; margin-top: 4px; }
.share-video-actions { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 10px; }
.share-video-actions :is(button, a) { border: 1px solid #cdd8ca; border-radius: 10px; padding: 8px 11px; background: white; color: #184b35; text-decoration: none; font: inherit; }
.share-video-actions .primary { border-color: #117342; background: #117342; color: white; }
.share-video-actions button:disabled { opacity: .54; cursor: default; }
</style>
