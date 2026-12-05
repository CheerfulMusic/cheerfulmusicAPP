<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { t } from '../../../shared/i18n'
import { currentCreatorId } from '../../../shared/http/api-client'
import { rememberYoutubeDesktopIntent, consumeYoutubeDesktopIntent, clearYoutubeDesktopIntent } from '../model/youtube-desktop-intent'
import { connectYoutube, disconnectYoutube, uploadYoutubeVideo, youtubeUploadStatus,
  type YoutubeAccount, type YoutubePrivacy, type YoutubeUpload } from '../api/youtube'

const props = defineProps<{
  account: YoutubeAccount
  work: string
  asset: string
  video?: string
  desktopRequest?: number
  artist?: string
  songTitle: string
  link: string
  resume?: string
  renderFailed?: boolean
}>()
const emit = defineEmits<{ disconnected: [] }>()
const title = ref(Array.from(props.songTitle.replace(/[<>]/g, '')).slice(0, 100).join(''))
const description = ref([props.artist, t('完整歌曲试听'), props.link].filter(Boolean).join('\n'))
const desktopFlow = ref(false), desktopPending = ref(false)
const privacy = ref<YoutubePrivacy>('private')
function audiencePreference(): 'yes' | 'no' | '' {
  try {
    const saved = localStorage.getItem('qingfeng.youtube.audience.' + props.account.channelId)
    return saved === 'yes' || saved === 'no' ? saved : ''
  } catch { return '' }
}
const audience = ref(audiencePreference())
watch(() => props.account.channelId, () => { audience.value = audiencePreference() })
type UploadMetadata = Parameters<typeof uploadYoutubeVideo>[3]
const confirmed = ref<UploadMetadata>()
const upload = ref<YoutubeUpload>()
const checkedVideo = ref<string>()
const busy = ref(false), authorizing = ref(false)
let alive = true
let leavingForConsent = false
const owner = currentCreatorId()
const ownerCurrent = () => alive && owner === currentCreatorId()
const issue = ref('')
let turn = 0

const studio = computed(() => upload.value?.state === 'READY' && /^[a-zA-Z0-9_-]{11}$/.test(upload.value.videoId || '')
  ? 'https://studio.youtube.com/video/' + upload.value.videoId + '/edit' : '')
const locked = computed(() => ['PENDING', 'UNKNOWN', 'RECONNECT', 'READY', 'FAILED'].includes(upload.value?.state || ''))
const valid = computed(() => !props.renderFailed && audience.value !== '' && !!title.value.trim()
  && Array.from(title.value).length <= 100 && !/[<>]/.test(title.value + description.value)
  && new TextEncoder().encode(description.value).length <= 5000)

async function authorize() {
  if (busy.value || authorizing.value) return
  const work = props.work, asset = props.asset, channel = props.account.channelId
  const current = () => ownerCurrent() && props.work === work && props.asset === asset && props.account.channelId === channel
  authorizing.value = true
  issue.value = ''
  if (desktopFlow.value) rememberYoutubeDesktopIntent(desktopContext())
  try {
    const url = await connectYoutube(work, asset)
    if (current()) {
      leavingForConsent = true
      window.location.assign(url)
    }
  } catch {
    if (current()) {
      leavingForConsent = false
      clearYoutubeDesktopIntent()
      issue.value = '暂时无法连接 YouTube，请重试。'
    }
  } finally {
    if (alive) authorizing.value = false
  }
}

async function disconnect() {
  if (busy.value) return
  busy.value = true
  issue.value = ''
  try {
    await disconnectYoutube()
    emit('disconnected')
  } catch { issue.value = '暂时无法断开 YouTube，请重试。' }
  finally { busy.value = false }
}

async function check(openStudio: boolean) {
  const video = props.video, channel = props.account.channelId
  if (!ownerCurrent() || !video || !channel || busy.value) return
  const id = ++turn
  busy.value = true
  issue.value = ''
  try {
    const deadline = Date.now() + 180_000
    do {
      const found = await youtubeUploadStatus(props.work, props.asset, video, channel)
      if (id !== turn || !ownerCurrent()) return
      checkedVideo.value = video
      upload.value = found
      if (found.state === 'READY' && openStudio && studio.value) window.location.assign(studio.value)
      if (found.state !== 'PENDING' || !openStudio) return found
      await new Promise(resolve => window.setTimeout(resolve, 2000))
    } while (id === turn && ownerCurrent() && Date.now() < deadline)
  } catch {
    if (id === turn) issue.value = '暂时无法核对上传状态，请查看进度。'
  } finally {
    if (id === turn) busy.value = false
  }
}

function confirmUpload() {
  const channel = props.account.channelId
  if (!ownerCurrent() || !channel || !valid.value || busy.value || locked.value || confirmed.value) return
  desktopPending.value = false
  confirmed.value = { title: title.value, description: description.value, privacy: desktopFlow.value ? 'private' : privacy.value,
    madeForKids: audience.value === 'yes', channelId: channel }
  try { localStorage.setItem('qingfeng.youtube.audience.' + channel, audience.value) }
  catch { /* A future upload can ask for the audience again. */ }
  if (props.video) void start()
}
async function start() {
  const video = props.video, channel = props.account.channelId
  const metadata = confirmed.value
  if (!ownerCurrent() || !video || !channel || !metadata || metadata.channelId !== channel || busy.value || locked.value) return
  const id = ++turn
  busy.value = true
  issue.value = ''
  upload.value = { state: 'PENDING', videoId: null }
  confirmed.value = undefined
  try {
    const found = await uploadYoutubeVideo(props.work, props.asset, video, metadata)
    if (id !== turn || !ownerCurrent()) return
    upload.value = found
    if (found.state === 'READY' && studio.value) window.location.assign(studio.value)
  } catch (error) {
    if (id !== turn || !ownerCurrent()) return
    if (typeof error === 'object' && error !== null && 'status' in error && error.status === 403)
      upload.value = { state: 'RECONNECT', videoId: null }
  } finally {
    if (id === turn) busy.value = false
  }
  if (id === turn && upload.value?.state === 'PENDING') await check(true)
}

watch([() => props.work, () => props.asset, () => props.account.channelId], () => {
  ++turn
  busy.value = false
  confirmed.value = undefined
  upload.value = undefined
  issue.value = ''
  desktopFlow.value = desktopPending.value = false
}, { flush: 'sync' })
watch([() => props.video, () => props.account.channelId], async ([video], [previous]) => {
  ++turn
  busy.value = false
  checkedVideo.value = undefined
  upload.value = undefined
  if (previous) confirmed.value = undefined
  if (!video) return
  // Resolve a previous upload before sending a confirmed request again.
  const checking = check(!!confirmed.value)
  const request = turn
  const found = await checking
  if (turn === request && confirmed.value && found?.state === 'NEW') void start()
}, { immediate: true })
watch(() => props.renderFailed, failed => {
  if (failed) { confirmed.value = undefined; desktopPending.value = false }
})
function desktopContext() {
  return { owner: currentCreatorId(), work: props.work, asset: props.asset,
    title: props.songTitle, artist: props.artist || '', link: props.link }
}
function beginDesktop() {
  if (!ownerCurrent() || !owner || (busy.value && locked.value) || authorizing.value) return
  desktopFlow.value = desktopPending.value = true
  privacy.value = 'private'
  if (!props.account.channelId) void authorize()
}
watch(() => props.desktopRequest, request => {
  if (request && request > 0) beginDesktop()
}, { immediate: true })
// A return URL alone is never permission to upload. Consume the matching intent
// written in this tab before the user's Google consent redirect.
if (props.desktopRequest !== undefined && ['failed', 'cancelled', 'expired'].includes(props.resume || ''))
  clearYoutubeDesktopIntent()
if (props.resume === 'connected' && props.desktopRequest !== undefined
    && consumeYoutubeDesktopIntent(desktopContext())) {
  desktopFlow.value = desktopPending.value = true
}
watch([desktopPending, audience, busy, () => props.account.channelId], () => {
  if (!ownerCurrent() || !desktopPending.value || !props.account.channelId || busy.value) return
  if (studio.value) {
    desktopPending.value = false
    window.location.assign(studio.value)
  } else if (upload.value?.state === 'PENDING') {
    desktopPending.value = false
    void check(true)
  } else if (locked.value) desktopPending.value = false
  else if (!confirmed.value && valid.value && (!props.video || checkedVideo.value === props.video)) confirmUpload()
}, { immediate: true })
function cancelAutomaticUpload() {
  confirmed.value = undefined
  desktopPending.value = false
  clearYoutubeDesktopIntent()
}
onBeforeUnmount(() => {
  alive = false
  ++turn
  confirmed.value = undefined
  if (!leavingForConsent && desktopFlow.value) clearYoutubeDesktopIntent()
})
</script>

<template>
  <section class="youtube-upload-controls" aria-label="YouTube">
    <template v-if="!account.channelId">
      <p>{{ t('连接你的 YouTube 频道，允许青妙Ai将你确认的视频上传到该频道。') }}</p>
      <p v-if="resume === 'failed' || resume === 'cancelled'" role="status">{{ t('YouTube 未连接，可以重新授权。') }}</p>
      <button type="button" :disabled="busy || authorizing" @click="authorize">{{ t('连接 YouTube 频道') }}</button>
      <p class="youtube-policy">
        <a href="https://www.youtube.com/t/terms" target="_blank" rel="noopener noreferrer">{{ t('YouTube 服务条款') }}</a>
        <a href="https://policies.google.com/privacy" target="_blank" rel="noopener noreferrer">{{ t('Google 隐私政策') }}</a>
      </p>
    </template>
    <template v-else>
      <p v-if="desktopFlow">{{ t('将自动填写歌曲信息，上传为私密视频后打开 YouTube Studio 编辑页。') }}</p>
      <p v-if="desktopPending && !audience" role="status">{{ t('请先选择儿童受众设置，之后将继续上传。') }}</p>
      <p>{{ t('YouTube 频道') }} · <strong>{{ account.channelTitle }}</strong></p>
      <form v-if="!locked" class="youtube-fields" @submit.prevent="confirmUpload">
        <label>{{ t('视频标题') }} <input v-model="title" :disabled="busy || !!confirmed" required></label>
        <label>{{ t('视频简介') }} <textarea v-model="description" :disabled="busy || !!confirmed" rows="3"></textarea></label>
        <label v-if="!desktopFlow">{{ t('可见范围') }}
          <select v-model="privacy" :disabled="busy || !!confirmed">
            <option value="private">{{ t('私享') }}</option>
            <option value="unlisted">{{ t('不公开列出') }}</option>
            <option value="public">{{ t('公开') }}</option>
          </select>
        </label>
        <label>{{ t('此视频是否专为儿童制作？') }}
          <select v-model="audience" :disabled="busy || !!confirmed" required>
            <option value="" disabled>{{ t('请选择') }}</option>
            <option value="yes">{{ t('是') }}</option>
            <option value="no">{{ t('否') }}</option>
          </select>
        </label>
        <p v-if="privacy === 'private'">{{ t('上传为私享视频后，将打开 YouTube Studio，由你确认发布。') }}</p>
        <button type="submit" :disabled="!valid || busy || !!confirmed">
          {{ t(privacy === 'private' ? '上传至 YouTube 并打开 Studio' : '按所选可见范围上传至 YouTube') }}
        </button>
      </form>
      <template v-if="confirmed && !locked">
        <p role="status">{{ t('视频准备就绪后将自动上传到 YouTube。') }}</p>
        <button type="button" @click="cancelAutomaticUpload">{{ t('取消自动上传') }}</button>
      </template>
      <button v-if="desktopPending && !confirmed && !locked" type="button" @click="cancelAutomaticUpload">{{ t('取消自动上传') }}</button>
      <p v-if="renderFailed" role="status">{{ t('请先重试生成视频，再确认上传。') }}</p>
      <p v-if="upload?.state === 'PENDING'" role="status">{{ t('正在上传到 YouTube…') }}</p>
      <p v-if="upload?.state === 'FAILED'" role="status">{{ t('YouTube 未接受视频。稍后查看进度再重试。') }}</p>
      <p v-if="upload?.state === 'UNKNOWN'" role="status">{{ t('上传结果待确认，请到 YouTube Studio 核对。') }}</p>
      <p v-if="upload?.state === 'RECONNECT'" role="status">{{ t('YouTube 授权已失效，请重新连接频道。') }}</p>
      <a v-if="studio" :href="studio" target="_blank" rel="noopener noreferrer">{{ t('在 YouTube Studio 打开视频') }}</a>
      <a v-if="upload?.state === 'UNKNOWN'" href="https://studio.youtube.com/" target="_blank" rel="noopener noreferrer">{{ t('打开 YouTube Studio') }}</a>
      <button v-if="upload?.state === 'RECONNECT'" type="button" :disabled="busy || authorizing" @click="authorize">{{ t('重新连接 YouTube') }}</button>
      <button v-if="issue || upload?.state === 'PENDING' || upload?.state === 'FAILED'" type="button" :disabled="busy" @click="check(false)">{{ t('查看进度') }}</button>
      <button v-if="!locked" type="button" :disabled="busy || !!confirmed" @click="disconnect">{{ t('断开 YouTube 频道') }}</button>
    </template>
    <p v-if="issue" role="alert">{{ t(issue) }}</p>
  </section>
</template>

<style scoped>
.youtube-upload-controls { display: grid; gap: .5rem; margin-top: 1rem; }
.youtube-fields, .youtube-fields label { display: grid; gap: .4rem; }
.youtube-fields :is(input, textarea, select) { width: 100%; box-sizing: border-box; font: inherit; }
.youtube-policy { display: flex; flex-wrap: wrap; gap: .75rem; }
.youtube-upload-controls :is(button, a) { justify-self: start; }
</style>
