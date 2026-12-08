<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { locale, t } from '../../../shared/i18n/index'
import type { PlayableTrack } from '../../../shared/player/store'
import { platform } from '../../../platform'
import { createSongShareVideo, getPlaybackLyrics, getSongShareVideo, songShareVideoFile, songShareVideoSource } from '../api/detail'
import { copyInternationalShareLink, internationalShareChannels, shareInternationalCard } from '../model/international-song-sharing'
import { chorusStart, preferredShareExcerpt, shareVideoFilename, videoShareData } from '../model/song-share-video'
import { browserSongVideoType, recordBrowserSongVideo } from '../model/browser-song-share-video'
import YoutubeUpload from './YoutubeUpload.vue'
import WechatMediaDownload from './WechatMediaDownload.vue'
import type { YoutubeAccount } from '../api/youtube'

type Channel = typeof internationalShareChannels[number]['id']
const props = defineProps<{ work: string; asset: string; track: PlayableTrack; lyrics: string; artist: string;
  link: string; card?: Blob; target?: Channel; insideWechat: boolean; mobileVideoShare?: boolean; ios?: boolean;
  desktopUploadHref?: string; instagramHref?: string; youtubeAccount?: YoutubeAccount; youtubeResume?: string; youtubeDesktopRequest?: number }>()
const emit = defineEmits<{ youtubeDisconnected: [] }>()
const youtubeIntegrated = computed(() => !props.mobileVideoShare && props.target === 'youtube' && props.youtubeAccount?.enabled)
const serverVideo = ref<string>()
const panel = ref<HTMLElement>()
const copyInput = ref<HTMLInputElement>()
const readingLyrics = ref(true)
const hasChorus = ref(false)
const generationFailed = ref(false)
const status = ref('')
const busy = ref(false)
const sending = ref(false)
const preparingFile = ref(false)
const preparingShare = computed(() => readingLyrics.value || busy.value || preparingFile.value)
const video = ref<File>()
const preview = ref('')
const audioDownload = ref('')
const videoDownload = ref('')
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

onMounted(async () => {
  if (youtubeIntegrated.value) {
    readingLyrics.value = false
    void generate()
    return
  }
  let timer: number | undefined
  try {
    const snapshot = await Promise.race([getPlaybackLyrics(props.work, props.asset),
      new Promise<undefined>(resolve => { timer = window.setTimeout(resolve, 2500) })])
    if (!alive) return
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
  if (!alive) return
  readingLyrics.value = false
  void generate()
})
function clearVideo() {
  transfer?.abort()
  preparingFile.value = false
  if (preview.value.startsWith('blob:')) URL.revokeObjectURL(preview.value)
  preview.value = ''
  serverVideo.value = undefined
  videoDownload.value = ''
  audioDownload.value = ''
  video.value = undefined
}
async function awaitRender(start: number, current: () => boolean) {
  let job = pendingJob ? await getSongShareVideo(props.work, props.asset, pendingJob)
    : youtubeIntegrated.value
      ? await createSongShareVideo(props.work, props.asset, 0, true)
      : await createSongShareVideo(props.work, props.asset, start, false, props.card)
  const full = youtubeIntegrated.value
  const deadline = Date.now() + (full ? 240_000 : 120_000)
  while (current() && (job.state === 'PENDING' || (full && job.state === 'MISSING')) && Date.now() < deadline) {
    pendingJob = job.id
    status.value = job.phase === 'upload' ? '正在保存有声封面…' : job.phase === 'download' ? '正在准备歌曲音频…' : '正在生成有声封面…'
    await new Promise(resolve => setTimeout(resolve, 1300))
    if (current()) job = await getSongShareVideo(props.work, props.asset, job.id)
  }
  if (current() && job.state !== 'PENDING') pendingJob = undefined
  return job
}
async function generate() {
  if (busy.value || readingLyrics.value) return
  clearVideo()
  status.value = ''
  generationFailed.value = false
  busy.value = true
  const task = ++turn
  const current = () => alive && task === turn
  const offerLocal = () => { if (current() && !youtubeIntegrated.value) localAvailable.value = !!browserSongVideoType() }
  const offerTimer = setTimeout(offerLocal, 5000)
  try {
    let job = await awaitRender(startMillis, current)
    if (current() && startMillis > 0 && job.state === 'FAILED') {
      // A legacy timestamp can outlast its recorded audio. Try the start once.
      startMillis = 0
      hasChorus.value = false
      job = await awaitRender(startMillis, current)
    }
    if (!current()) return
    if (job.state !== 'READY') throw new Error('Share clip is not ready')
    const fileUrl = songShareVideoFile(props.work, props.asset, job.id)
    serverVideo.value = job.id
    preview.value = fileUrl
    videoDownload.value = fileUrl + '?download=true'
    audioDownload.value = fileUrl + '?audio=true&download=true'
    busy.value = false
    localAvailable.value = false
    clearTimeout(offerTimer)
    // Stream the preview immediately. Only devices that can hand off a file need a copy in memory.
    if (props.desktopUploadHref || (props.insideWechat && !props.mobileVideoShare) || typeof navigator.canShare !== 'function'
      || typeof navigator.share !== 'function') return
    const controller = new AbortController()
    transfer = controller
    preparingFile.value = true
    const timeout = setTimeout(() => controller.abort(), 20_000)
    try {
      const response = await fetch(fileUrl + '?transfer=true', {
        credentials: platform.kind === 'web' ? 'same-origin' : 'include', signal: controller.signal,
      })
      if (!response.ok || response.headers.get('content-type')?.split(';')[0] !== 'video/mp4') return
      const blob = await response.blob()
      if (current() && blob.size) {
        video.value = new File([blob], filename.value, { type: 'video/mp4' })
      }
    } catch { /* The authorized streaming and download URLs remain usable. */ }
    finally {
      clearTimeout(timeout)
      if (current()) preparingFile.value = false
    }
  } catch {
    if (current()) {
      generationFailed.value = true
      offerLocal()
      status.value = pendingJob ? '服务端仍在处理，可稍后查看进度。' : '有声封面生成失败，请重试。'
    }
  } finally {
    clearTimeout(offerTimer)
    if (current()) busy.value = false
  }
}
async function generateLocally() {
  if (!props.card || !localAvailable.value || localRecording.value) return
  const task = ++turn
  clearVideo()
  const controller = new AbortController()
  transfer = controller
  localRecording.value = busy.value = true
  status.value = ''
  generationFailed.value = false
  const timeout = setTimeout(() => controller.abort(), 60_000)
  try {
    const result = await recordBrowserSongVideo(props.card, songShareVideoSource(props.work, props.asset), startMillis / 1000, controller.signal)
    if (!alive || task !== turn) return
    if (result.start === 0) hasChorus.value = false
    video.value = new File([result.blob], filename.value, { type: 'video/mp4' })
    preview.value = videoDownload.value = URL.createObjectURL(result.blob)
    localAvailable.value = false
  } catch {
    if (alive && task === turn) {
      generationFailed.value = true
      status.value = '本机生成未完成，请重试或查看服务端进度。'
    }
  } finally {
    clearTimeout(timeout)
    if (alive && task === turn) localRecording.value = busy.value = false
  }
}
function previewFailed() {
  if (!preview.value) return
  localAvailable.value = !youtubeIntegrated.value && !!browserSongVideoType()
  generationFailed.value = true
  status.value = '视频预览未能加载，可重试或下载视频。'
}
function shareData(target: Channel | undefined) {
  if (props.insideWechat && !props.mobileVideoShare) return
  const filesOnly = !!props.mobileVideoShare || target === 'instagram'
  return videoShareData(video.value, props.track.title, props.link, filesOnly)
}
const canSend = computed(() => !props.desktopUploadHref && !!shareData(props.target))
const iosPhotoSave = computed(() => props.mobileVideoShare && props.ios && !props.insideWechat)
const quarkAudioDownload = computed(() => props.mobileVideoShare && !props.insideWechat && /\bQuark\b/i.test(navigator.userAgent))
function send(target = props.target, unavailableMessage = target === 'wechat'
  ? '保存视频后，在微信聊天中发送，好友可直接播放。'
  : '请保存视频后在目标应用上传。') {
  if (props.desktopUploadHref || sending.value || !preview.value) return false
  const data = shareData(target)
  if (!data) return false
  sending.value = true
  status.value = ''
  void shareInternationalCard(data).then(result => {
    if (!alive) return
    if (result === 'unavailable') status.value = unavailableMessage
    sending.value = false
  })
  return true
}
function saveToPhotos() {
  send(props.target, '暂时无法打开相册保存菜单，请重试。')
}
async function copy() {
  const copied = await copyInternationalShareLink(props.link, copyInput.value, () => alive)
  if (!alive) return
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
defineExpose({ focusControls, send })
onBeforeUnmount(() => {
  alive = false
  ++turn
  clearVideo()
})
</script>

<template>
  <section ref="panel" class="share-video-composer" :class="{ 'share-video-compact': mobileVideoShare }"
    :aria-label="mobileVideoShare ? t('有声封面') : undefined" :aria-labelledby="mobileVideoShare ? undefined : 'share-video-title'"
    :aria-busy="mobileVideoShare ? preparingShare : readingLyrics || busy">
    <div v-if="!mobileVideoShare" class="share-video-text">
      <h3 id="share-video-title" tabindex="-1">{{ t(youtubeIntegrated ? 'YouTube 完整歌曲视频' : '有声封面') }}</h3>
      <p v-if="youtubeIntegrated">{{ t('完整音轨 · 16:9 · 1280 × 720') }}</p>
      <p v-else>{{ t(hasChorus ? '15 秒副歌 · 9:16 · 1080 × 1920' : '15 秒试听 · 9:16 · 1080 × 1920') }}</p>
    </div>
    <div v-if="preview && !mobileVideoShare" class="share-video-result" :class="{ landscape: youtubeIntegrated }">
      <video :src="preview" controls playsinline preload="metadata" :aria-label="t('有声封面预览')" @error="previewFailed"></video>
      <div class="share-video-result-info">
        <strong>{{ track.title }}</strong>
        <span v-if="artist">{{ artist }}</span>
        <p v-if="target === 'wechat'">{{ t(canSend
          ? '在系统分享菜单中选择微信，再选择要发送的聊天。'
          : '保存视频后，在微信聊天中发送，好友可直接播放。') }}</p>
        <p v-if="target === 'wechat'">{{ t('如果微信只带入了视频，请一并发送完整歌曲链接。') }}</p>
        <p v-else-if="target === 'instagram'">{{ t('上传到 Instagram 快拍后，用链接贴纸添加歌曲短链。') }}</p>
        <p v-else-if="desktopUploadHref && target === 'youtube'">{{ t('选择要上传的视频，再把歌曲链接粘贴到视频简介里。') }}</p>
        <p v-else-if="targetName && !youtubeIntegrated">{{ t('保存视频后，在{platform}上传，并在支持的链接位置粘贴歌曲短链。', { platform: targetName }) }}</p>
        <p v-else>{{ t('保存视频后，在目标应用上传。') }}</p>
      </div>
    </div>
    <p v-if="(readingLyrics || busy) && youtubeIntegrated" role="status">{{ t('正在生成完整歌曲视频…') }}</p>
    <p v-else-if="readingLyrics || busy" role="status">{{ t(localRecording ? '正在本机生成 15 秒有声封面…' : status || '正在生成有声封面…') }}</p>
    <p v-else-if="(mobileVideoShare || target === 'instagram') && preparingFile" role="status">{{ t('正在准备分享用的视频文件…') }}</p>
    <div class="share-video-actions">
      <button v-if="localAvailable && !localRecording" type="button" class="primary" @click="generateLocally">{{ t('在本机生成') }}</button>
      <button v-if="generationFailed" type="button" @click="generate">{{ t(pendingJob ? '查看进度' : '重试') }}</button>
      <button v-if="mobileVideoShare" type="button" class="primary mobile-video-share" :disabled="preparingShare || !canSend || sending"
        aria-describedby="mobile-video-guide" @click="send()">{{ t('分享有声封面') }}</button>
      <button v-else-if="canSend && !youtubeIntegrated && !insideWechat" type="button" class="primary" :disabled="sending" @click="send()">
        {{ t(target === 'wechat' ? '分享到微信' : '分享视频') }}
      </button>
      <WechatMediaDownload v-if="videoDownload && insideWechat" :class="{ 'mobile-video-save': mobileVideoShare }" :url="videoDownload" :filename="filename"
        type="video/mp4" label="保存视频" inside-wechat />
      <button v-else-if="iosPhotoSave" type="button" class="mobile-video-save" :disabled="preparingShare || !canSend || sending"
        :aria-describedby="videoDownload && !preparingShare ? 'mobile-video-photos-note' : undefined" @click="saveToPhotos">{{ t('保存视频') }}</button>
      <a v-else-if="videoDownload" :class="{ primary: !canSend && !mobileVideoShare, 'mobile-video-save': mobileVideoShare }"
        :href="videoDownload" :download="filename">
        {{ t(desktopUploadHref ? (target === 'youtube' ? '下载 Shorts 视频' : '下载 Instagram 视频') : '保存视频') }}
      </a>
      <button v-else-if="mobileVideoShare" type="button" class="mobile-video-save" disabled>{{ t('保存视频') }}</button>
      <p v-if="iosPhotoSave && videoDownload && !preparingShare" id="mobile-video-photos-note" class="mobile-video-photos-note">
        {{ t(canSend ? '在系统分享菜单里选择「保存视频」，即可存到相册。' : '此浏览器暂时无法打开相册保存菜单。') }}
      </p>
      <div v-if="mobileVideoShare" id="mobile-video-guide" class="mobile-video-guide">
        <p v-if="!preparingShare && videoDownload && !canSend">{{ t(ios
          ? '此浏览器无法分享视频。' : '此浏览器无法分享视频，请保存后到 YouTube 或 Instagram 上传。') }}</p>
        <template v-else>
          <p>{{ t('在手机分享菜单中选择 YouTube 或 Instagram。') }}</p>
          <p v-if="ios">{{ t('找不到应用？横滑应用一栏，点「更多」。') }}</p>
        </template>
      </div>
      <a v-if="videoDownload && desktopUploadHref" :href="desktopUploadHref" target="_blank" rel="noopener noreferrer">
        {{ t(target === 'youtube' ? '打开 YouTube 上传页面' : '打开 Instagram') }}
      </a>
      <a v-else-if="videoDownload && target === 'instagram' && !canSend && instagramHref"
        :href="instagramHref" target="_blank" rel="noopener noreferrer">{{ t('打开 Instagram') }}</a>
      <a v-if="preview && target === 'wechat' && !insideWechat && !canSend" href="weixin://">{{ t('打开微信') }}</a>
      <div v-if="audioDownload && !desktopUploadHref" class="share-video-audio">
        <WechatMediaDownload v-if="insideWechat || (mobileVideoShare && ios) || quarkAudioDownload"
          :url="audioDownload" :inside-wechat="insideWechat" :use-attachment="quarkAudioDownload"
          :filename="filename.replace(/-music-video\.mp4$/, '-preview.m4a')" type="audio/mp4" label="保存试听音频" />
        <a v-else :href="audioDownload" download>{{ t('保存试听音频') }}</a>
      </div>
      <button v-if="preview && !mobileVideoShare" type="button" @click="copy">{{ t(target === 'wechat' ? '复制完整歌曲链接' : '复制歌曲链接') }}</button>
    </div>
    <YoutubeUpload v-if="youtubeIntegrated && youtubeAccount" :account="youtubeAccount" :work="work" :asset="asset"
      :video="serverVideo" :render-failed="generationFailed && !serverVideo" :song-title="track.title" :artist="artist" :link="link" :resume="youtubeResume" :desktop-request="youtubeDesktopRequest"
      @disconnected="emit('youtubeDisconnected')" />
    <p v-if="preview && insideWechat && !mobileVideoShare">{{ t('微信未显示保存入口时，请用系统浏览器打开后再保存视频。') }}</p>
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
.share-video-result.landscape video { aspect-ratio: 16 / 9; }
.share-video-result-info { overflow-wrap: anywhere; }
.share-video-result-info span { display: block; color: #535a52; margin-top: 4px; }
.share-video-actions { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 10px; }
.share-video-actions :is(button, a), .share-video-actions :deep(.wechat-media-download :is(button, a)) { border: 1px solid #cdd8ca; border-radius: 10px; padding: 8px 11px; background: white; color: #184b35; text-decoration: none; font: inherit; }
.share-video-actions .primary { border-color: #117342; background: #117342; color: white; }
.share-video-actions button:disabled, .share-video-actions :deep(.wechat-media-download button:disabled) { opacity: .54; cursor: default; }
.share-video-compact { background: #edf5ec; border-color: #cfdfcf; }
.share-video-compact .share-video-actions { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin: 0; }
.share-video-compact > p[role="status"] { margin: 0 0 8px; }
.share-video-compact .share-video-actions > :not(.mobile-video-share, .mobile-video-save),
.mobile-video-save :deep(> p) { grid-column: 1 / -1; }
.mobile-video-save.wechat-media-download { display: contents; }
.share-video-compact :is(.mobile-video-share, .mobile-video-save:is(a, button)),
.share-video-compact .mobile-video-save :deep(> :is(button, a)) {
  display: grid; place-content: center; min-height: 44px; text-align: center; font-size: .94rem;
}
.mobile-video-save :deep(> p), .share-video-composer .mobile-video-photos-note,
.share-video-compact .share-video-audio :deep(p), .mobile-video-guide p {
  margin: 0; color: #535a52; font-size: .85rem; line-height: 1.45;
}
.mobile-video-guide p + p { margin-top: 4px; }
.share-video-audio { display: contents; }
.share-video-compact .share-video-audio { display: block; border-top: 1px solid #cfdfcf; padding-top: 8px; }
.share-video-compact .share-video-audio :deep(p) { margin-top: 6px; }
.share-video-compact .share-video-audio > a,
.share-video-compact .share-video-audio :deep(.wechat-media-download :is(button, a)) {
  display: inline-flex; align-items: center; box-sizing: border-box; min-height: 44px; font-size: .88rem;
}
</style>
