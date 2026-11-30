<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { locale, t } from '../../../shared/i18n/index'
import { usePlayer, type PlayableTrack } from '../../../shared/player/store'
import { platform } from '../../../platform'
import { createSongShareVideo, getPlaybackLyrics, getSongShareVideo, songShareVideoFile } from '../api/detail'
import { copyInternationalShareLink, internationalShareChannels, shareInternationalCard } from '../model/international-song-sharing'
import { chorusStart, shareExcerptSeconds, shareVideoFilename, videoShareData } from '../model/song-share-video'

type Channel = typeof internationalShareChannels[number]['id']
const props = defineProps<{ work: string; asset: string; track: PlayableTrack; lyrics: string; artist: string;
  link: string; target?: Channel; insideWechat: boolean }>()
const panel = ref<HTMLElement>()
const copyInput = ref<HTMLInputElement>()
const player = usePlayer()
const duration = ref(0)
const start = ref(0)
const suggested = ref(false)
const selected = ref(false)
const status = ref('')
const busy = ref(false)
const sending = ref(false)
const video = ref<File>()
const preview = ref('')
const audioDownload = ref('')
const maxStart = computed(() => duration.value > 0 ? Math.min(3585, Math.max(0, Math.floor((duration.value - shareExcerptSeconds) * 10) / 10)) : 3585)
const filename = computed(() => shareVideoFilename(props.track.title))
const targetName = computed(() => {
  const channel = internationalShareChannels.find(value => value.id === props.target)
  return channel ? (locale.value === 'en' ? channel.label : channel.chineseLabel) : ''
})
let alive = true
let turn = 0
let transfer: AbortController | undefined
let auditioning = false

onMounted(async () => {
  try {
    const snapshot = await getPlaybackLyrics(props.work, props.asset)
    if (!alive || selected.value || snapshot.status !== 'READY') return
    const cue = chorusStart(snapshot.text || props.lyrics, snapshot.lines) ?? chorusStart(props.lyrics, snapshot.lines)
    if (cue === undefined || cue > maxStart.value) return
    start.value = Math.round(cue * 10) / 10
    suggested.value = true
    selected.value = true
  } catch { /* Manual selection remains available. */ }
})
watch([() => props.target, suggested], ([target, hasCue]) => {
  if (target === 'wechat' && hasCue && !preview.value && !busy.value) void generate()
})

function audioLoaded(event: Event) {
  const total = (event.target as HTMLAudioElement).duration
  if (!Number.isFinite(total) || total <= 0) return
  duration.value = total
  if (start.value > maxStart.value) {
    // Metadata can arrive after a suggested excerpt has started rendering.
    ++turn
    busy.value = false
    clearVideo()
    start.value = maxStart.value
    suggested.value = false
    selected.value = false
  }
}
function clearVideo() {
  transfer?.abort()
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
  audioDownload.value = ''
  video.value = undefined
}
function setStart(event: Event) {
  const value = (event.target as HTMLInputElement).valueAsNumber
  if (!Number.isFinite(value)) return
  stopAudition()
  start.value = Math.max(0, Math.min(maxStart.value, value))
  suggested.value = false
  selected.value = true
  status.value = ''
  clearVideo()
}
function stopAudition() {
  if (auditioning && player.current?.id === props.track.id) player.stopSegment(true)
  auditioning = false
}
function audition() {
  selected.value = true
  auditioning = true
  status.value = ''
  void player.playSegment(props.track, start.value, start.value + shareExcerptSeconds, false)
}
async function generate() {
  if (busy.value || !selected.value) return
  stopAudition()
  clearVideo()
  status.value = ''
  busy.value = true
  const task = ++turn
  const current = () => alive && task === turn
  try {
    let job = await createSongShareVideo(props.work, props.asset, Math.round(start.value * 1000))
    const deadline = Date.now() + 150_000
    while (current() && job.state === 'PENDING' && Date.now() < deadline) {
      await new Promise(resolve => setTimeout(resolve, 1300))
      if (current()) job = await getSongShareVideo(props.work, props.asset, job.id)
    }
    if (!current()) return
    if (job.state !== 'READY') throw new Error('Share clip is not ready')
    transfer = new AbortController()
    const response = await fetch(songShareVideoFile(props.work, props.asset, job.id), {
      credentials: platform.kind === 'web' ? 'same-origin' : 'include', signal: transfer.signal,
    })
    if (!response.ok || response.headers.get('content-type')?.split(';')[0] !== 'video/mp4') throw new Error('Unexpected share media')
    const blob = await response.blob()
    if (!blob.size) throw new Error('Empty share media')
    if (!current()) return
    video.value = new File([blob], filename.value, { type: 'video/mp4' })
    preview.value = URL.createObjectURL(blob)
    audioDownload.value = songShareVideoFile(props.work, props.asset, job.id) + '?audio=true&download=true'
  } catch {
    if (current()) status.value = '有声封面生成失败，请重试。'
  } finally {
    if (current()) busy.value = false
  }
}
function shareData(target: Channel | undefined) {
  // WeChat should receive a video attachment even on devices that also accept a link.
  return videoShareData(video.value, props.track.title, props.link, target === 'wechat' || target === 'instagram')
}
const canSend = computed(() => !props.insideWechat && !!shareData(props.target))
function send(target = props.target) {
  if (props.insideWechat || sending.value || !preview.value) return false
  const data = shareData(target)
  if (!data) return false
  sending.value = true
  status.value = ''
  void shareInternationalCard(data).then(result => {
    if (!alive) return
    if (result === 'unavailable') status.value = target === 'wechat'
      ? '保存视频后，在微信聊天中发送，好友可直接播放。'
      : '请保存视频后在目标应用上传。'
    sending.value = false
  })
  return true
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
  stopAudition()
  clearVideo()
})
</script>

<template>
  <section ref="panel" class="share-video-composer" aria-labelledby="share-video-title" :aria-busy="busy">
    <audio :src="track.audio" preload="metadata" @loadedmetadata="audioLoaded"></audio>
    <div class="share-video-text">
      <h3 id="share-video-title" tabindex="-1">{{ t('有声封面') }}</h3>
      <p>{{ t('15 秒副歌 · 9:16 · 1080 × 1920') }}</p>
    </div>
    <div v-if="preview" class="share-video-result">
      <video :src="preview" controls playsinline preload="metadata" :aria-label="t('有声封面预览')" @play="stopAudition"></video>
      <div class="share-video-result-info">
        <strong>{{ track.title }}</strong>
        <span v-if="artist">{{ artist }}</span>
        <p v-if="target === 'wechat'">{{ t(canSend
          ? '在系统分享菜单中选择微信，再选择要发送的聊天。'
          : '保存视频后，在微信聊天中发送，好友可直接播放。') }}</p>
        <p v-else-if="target === 'instagram'">{{ t('上传到 Instagram 快拍后，用链接贴纸添加歌曲短链。') }}</p>
        <p v-else-if="targetName">{{ t('保存视频后，在{platform}上传，并在支持的链接位置粘贴歌曲短链。', { platform: targetName }) }}</p>
        <p v-else>{{ t('保存视频后，在目标应用上传。') }}</p>
      </div>
    </div>
    <label class="share-video-cut">
      <span>{{ t('副歌起点（秒）') }} <strong>{{ start.toFixed(1) }}</strong></span>
      <input :value="start" :type="duration > 0 ? 'range' : 'number'" min="0" :max="maxStart" step="0.1"
        :disabled="busy" @input="setStart">
    </label>
    <p v-if="suggested">{{ t('已定位副歌，可试听后微调。') }}</p>
    <p v-else-if="!selected">{{ t('请选择副歌起点，再试听这 15 秒。') }}</p>
    <p v-if="player.current?.id === track.id && player.error" role="alert">{{ t(player.error) }}</p>
    <div class="share-video-actions">
      <button type="button" :disabled="busy" @click="audition">{{ t('试听选段') }}</button>
      <button v-if="!preview" type="button" class="primary" :disabled="busy || !selected" @click="generate">
        {{ t(busy ? '正在生成有声封面…' : '生成有声封面') }}
      </button>
      <button v-if="canSend" type="button" class="primary" :disabled="sending" @click="send()">
        {{ t(target === 'wechat' ? '分享到微信' : '分享视频') }}
      </button>
      <a v-if="preview" :class="{ primary: !canSend }" :href="preview" :download="filename">{{ t('保存视频') }}</a>
      <a v-if="preview && target === 'wechat' && !insideWechat" href="weixin://">{{ t('打开微信') }}</a>
      <a v-if="audioDownload" :href="audioDownload" download>{{ t('保存试听音频') }}</a>
      <button v-if="preview" type="button" @click="copy">{{ t('复制歌曲链接') }}</button>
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
.share-video-cut { display: grid; gap: 6px; margin-top: 12px; }
.share-video-cut input { min-width: 0; width: 100%; accent-color: #117342; }
.share-video-actions { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 10px; }
.share-video-actions :is(button, a) { border: 1px solid #cdd8ca; border-radius: 10px; padding: 8px 11px; background: white; color: #184b35; text-decoration: none; font: inherit; }
.share-video-actions .primary { border-color: #117342; background: #117342; color: white; }
.share-video-actions button:disabled { opacity: .54; cursor: default; }
</style>
