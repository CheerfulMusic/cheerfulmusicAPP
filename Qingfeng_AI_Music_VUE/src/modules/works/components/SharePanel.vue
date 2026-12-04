<script lang="ts">
// The library unmounts the panel on close. A reopened panel must still wait for its writes.
const pendingChanges = new Map<string, Promise<unknown>>()
</script>

<script setup lang="ts">
import { t, formatDate, defaultCover, locale } from '../../../shared/i18n/index'
import { ref, watch, nextTick, onBeforeUnmount, computed } from 'vue'
import { createShare, getSongShareStatus, revokeSongShare, revokeShares, type Revision, type AudioAsset } from '../api/detail'
import { platform } from '../../../platform'
import { apiUrl } from '../../../shared/http/api-client'
import { isWechatBrowser, lyricQuotes, localShareAddress, posterFilename, songShareUrl, wechatShareEntry, type SongShareStatus, type WechatShareFeedback } from '../model/song-sharing'
import { internationalShareChannels, internationalAppShareRoute, internationalShareClient, type InternationalShareChannel, copyInternationalShareLink, shareInternationalPoster, availableSongCardShare, shareCardFilename, shareInternationalCard, shareInternationalSong, webmailShareLinks, youtubeUploadUrl } from '../model/international-song-sharing'
import { usePlayer } from '../../../shared/player/store'
import PublicSongStory from './PublicSongStory.vue'
import ShareVideoComposer from './ShareVideoComposer.vue'
import { youtubeAccount, type YoutubeAccount } from '../api/youtube'
import WechatSelfCard from './WechatSelfCard.vue'
import PlaybackIcon from '../../../shared/ui/PlaybackIcon.vue'

const props = defineProps<{ open: boolean; workId: string; revision: Revision | null; asset: AudioAsset | null; coverId?: string | null; workTitle?: string; loadError?: string; youtubeResume?: string }>()
const emit = defineEmits<{ created: []; revoked: []; close: []; retry: [] }>()
const dialog = ref<HTMLDialogElement>()
const fallbackOpen = ref(false)
let fallbackOpener: HTMLElement | undefined
const emailDialog = ref<HTMLDialogElement>()
const emailFallbackOpen = ref(false)
let emailOpener: HTMLElement | undefined
const english = computed(() => locale.value === 'en')
const brandMenu = ref<HTMLDetailsElement>(), manage = ref<HTMLDetailsElement>()
const posterSection = ref<HTMLElement>()
const shareCardSection = ref<HTMLElement>(), shareCardHeading = ref<HTMLElement>(), cardCopyInput = ref<HTMLInputElement>()
const summary = ref<SongShareStatus>()
const song = computed(() => summary.value?.status === 'SHAREABLE' ? summary.value.card : undefined)
const expires = computed(() => song.value?.expiresAt ?? '')
const listeningOrigin = platform.kind === 'web' ? location.origin : new URL(apiUrl('songs')).origin
const dailyShareOrigin = import.meta.env.VITE_SONG_SHARE_ORIGIN
const shareOrigin = platform.kind === 'web' && dailyShareOrigin === 'https://cheerfulmusic.com'
    && ['127.0.0.1', 'localhost', '[::1]'].includes(location.hostname)
  ? dailyShareOrigin : listeningOrigin
const link = computed(() => song.value ? songShareUrl(song.value.songId, shareOrigin, song.value.shortCode) : '')
const sharePath = computed(() => link.value ? new URL(link.value).pathname : '')
const shareLink = computed(() => localizedSongLink(link.value))
const listeningLink = computed(() => song.value ? localizedSongLink(songShareUrl(song.value.songId, listeningOrigin, song.value.shortCode)) : '')
const xPlayerLink = computed(() => {
  if (!song.value) return ''
  const address = new URL(songShareUrl(song.value.songId, listeningOrigin))
  address.pathname += '/x-player'
  return localizedSongLink(address.href)
})
function localizedSongLink(address: string) {
  return english.value && address ? address + '?lang=en' : address
}
const youtubeConnection = ref<YoutubeAccount>()
const youtubeLoading = ref(false), youtubeError = ref(false)
const youtubeDirectUpload = ref(false)
let youtubeRequest = 0
const youtubeOpen = ref(false), youtubeInput = ref<HTMLInputElement>()
const youtubeCopyStatus = ref<'copied' | 'manual'>()
const brandLogo = '/brand/logo-symbol.svg'
const invitation = computed(() => t('来听听我创作的歌曲'))
const sharePayload = computed(() => ({
  title: [song.value?.title, song.value?.creator].filter(Boolean).join(' · '),
  text: invitation.value,
  url: shareLink.value,
}))
const stateLabel = { PRIVATE: '未启用歌曲分享页', SHAREABLE: '公开试听已开启', REVOKED: '已撤销公开试听', EXPIRED: '分享链接已过期' }
const busy = ref(false), error = ref(''), notice = ref(''), sharing = ref(false)
const posterOpen = ref(false), posterBusy = ref(false), posterUrl = ref(''), posterBlob = ref<Blob>(), posterError = ref('')
const shareCard = ref<{ image: Blob; url: string }>()
const cardBusy = ref(false), cardFailed = ref(false), cardHandoffUnavailable = ref(false)
const cardMode = ref<'share' | 'instagram'>('share')
const videoMode = ref(false), videoTarget = ref<InternationalShareChannel>()
const fallbackChannel = ref<InternationalShareChannel>()
const videoComposer = ref<InstanceType<typeof ShareVideoComposer>>()
const cardCopyStatus = ref<'instagram' | 'manual'>()
let cardGeneration = 0
type PosterPurpose = 'download' | 'customize'
const posterPurpose = ref<PosterPurpose>('download')
const signature = ref(''), quote = ref(''), artworkFailed = ref(false), player = usePlayer()
let generation = 0, posterGeneration = 0
let openingVersion: string | undefined
const insideWechat = isWechatBrowser(navigator.userAgent)
const shareClient = platform.kind === 'web'
  ? internationalShareClient(navigator.userAgent, navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  : platform.kind
const mobileYoutube = platform.kind === 'web' && shareClient !== 'desktop'
const desktopWeb = platform.kind === 'web' && !mobileYoutube
const fullYoutubeVideo = computed(() => desktopWeb && videoTarget.value === 'youtube'
  && youtubeDirectUpload.value && !!youtubeConnection.value?.enabled)
const videoVisible = computed(() => videoMode.value || videoTarget.value === 'instagram'
  || (videoTarget.value === 'youtube' && (mobileYoutube || desktopWeb)))
const androidIntent = platform.kind === 'web' && shareClient === 'android'
  && /Chrome\//i.test(navigator.userAgent) && !insideWechat
const webmailLinks = computed(() => webmailShareLinks(sharePayload.value, shareClient,
  androidIntent || (platform.kind === 'web' && shareClient === 'ios' && !insideWechat)))
const channelRoutes = computed(() => internationalShareChannels.map(channel => ({
  ...channel, ...internationalAppShareRoute(channel.id, sharePayload.value, shareClient, androidIntent),
})))
const webFallback = computed(() => channelRoutes.value.find(channel => channel.id === fallbackChannel.value))
const instagramHref = computed(() => channelRoutes.value.find(channel => channel.id === 'instagram')?.href)
const desktopUploadHref = computed(() => {
  if (!desktopWeb) return
  if (videoTarget.value === 'youtube' && !fullYoutubeVideo.value) return youtubeUploadUrl
  if (videoTarget.value === 'instagram') return instagramHref.value
})
const client = platform.kind === 'web' && window.cheerfulWechat?.mode('friend') === 'client'
  ? window.cheerfulWechat : undefined
const desktopWechatQr = platform.kind === 'web' && shareClient === 'desktop' && !insideWechat
function channelHref(channel: (typeof channelRoutes.value)[number]) {
  if (mobileYoutube && channel.id === 'youtube') return '#share-video-composer'
  if (channel.id !== 'wechat') return channel.href
  if (insideWechat) return wechatShareEntry(shareLink.value, 'friend')
  return '#wechat-friend-guide'
}
const hasSystemShare = !insideWechat && typeof navigator.share === 'function'
const canUseMobileShareSheet = platform.kind === 'web' && shareClient !== 'desktop' && hasSystemShare
const prepareMobileVideo = mobileYoutube && hasSystemShare && typeof navigator.canShare === 'function'
const mobileShareVideoPreparing = computed(() => prepareMobileVideo && !cardFailed.value && (videoComposer.value?.preparingShare ?? true))
const cardShareData = computed(() => {
  if (!hasSystemShare || !shareCard.value || !song.value || cardHandoffUnavailable.value) return
  const payload = cardMode.value === 'instagram' ? undefined : sharePayload.value
  return availableSongCardShare(shareCard.value.image, song.value.title, payload)
})
const wechatGuideOpen = ref(false), qr = ref(''), qrError = ref(false)
const wechatDialog = ref<HTMLDialogElement>()
const wechatQrDetails = ref<HTMLDetailsElement>()
let wechatTrigger: HTMLElement | undefined
const shareData = computed(() => ({
  title: [song.value?.title, song.value?.creator].filter(Boolean).join(' · '),
  text: t('听听我创作的这首歌 · Cheerful Music'), url: shareLink.value,
}))
const handoffMessage = ref(''), manualLink = ref<HTMLTextAreaElement>()
const manualAddressVisible = ref(false)
let qrRequest = 0
const importedRevisionId = computed(() => props.asset?.origin === 'IMPORTED' && props.revision?.confirmed ? props.revision.id : undefined)
const canCreate = computed(() => !!props.asset && (props.asset.origin === 'GENERATED' || !!importedRevisionId.value))
const context = () => JSON.stringify([props.workId, importedRevisionId.value, props.asset?.id, props.coverId, props.workTitle])
const quotes = computed(() => lyricQuotes(song.value?.lyrics || ''))
const publicCover = computed(() => song.value?.hasCover
  ? apiUrl(`songs/${song.value.songId}/cover`) : defaultCover())
const cover = computed(() => artworkFailed.value ? defaultCover() : publicCover.value)
const track = computed(() => song.value ? {
  id: `song:${song.value.songId}`, title: song.value.title, cover: cover.value,
  audio: apiUrl(`songs/${song.value.songId}/audio`), provenance: props.asset?.origin, lyrics: song.value.lyrics,
} : undefined)
const currentPlaying = computed(() => player.current?.id === track.value?.id && (player.playing || player.starting))
const previewStarting = computed(() => player.current?.id === track.value?.id && player.starting)
const valid = () => props.open && !busy.value && !!link.value && Date.parse(expires.value) > Date.now()

function retireExpiredShare() {
  if (!summary.value || !song.value) return
  if (player.current?.id === track.value?.id) player.reset()
  summary.value = { ...summary.value, status: 'EXPIRED', card: null }
  clearDestination()
  clearPoster()
  clearShareCard()
  posterOpen.value = false
}

// Retire an open card when its public grant expires while the dialog is on screen.
watch([expires, () => props.open], ([until, open], _, onCleanup) => {
  if (!until || !open) return
  let timer: ReturnType<typeof setTimeout> | undefined
  const expire = () => {
    const remaining = Date.parse(until) - Date.now()
    if (remaining > 0) {
      timer = setTimeout(expire, Math.min(remaining, 2_147_483_647))
      return
    }
    retireExpiredShare()
  }
  expire()
  onCleanup(() => clearTimeout(timer))
})
function clearShareCard() {
  cardGeneration++
  if (shareCard.value) URL.revokeObjectURL(shareCard.value.url)
  shareCard.value = undefined
  cardBusy.value = false
  cardFailed.value = false
  cardHandoffUnavailable.value = false
  cardCopyStatus.value = undefined
}
watch([() => props.open, busy, shareLink, publicCover], () => {
  clearShareCard()
  if (valid()) void makeShareCard()
})
function clearPoster() {
  posterGeneration++; posterBusy.value = false; posterBlob.value = undefined
  if (posterUrl.value) URL.revokeObjectURL(posterUrl.value)
  posterUrl.value = ''; posterError.value = ''
}
function clearDestination() {
  if (!videoMode.value) videoTarget.value = undefined
  closeEmailDialog(false)
  qrRequest++
  if (wechatDialog.value?.open) {
    if (wechatDialog.value.close) wechatDialog.value.close()
    else wechatDialog.value.removeAttribute('open')
  }
  wechatGuideOpen.value = false
  qr.value = ''
  qrError.value = false
  handoffMessage.value = ''
  manualAddressVisible.value = false
  youtubeOpen.value = false
  youtubeDirectUpload.value = false
  youtubeCopyStatus.value = undefined
  fallbackChannel.value = undefined
}
function reset() {
  generation++; busy.value = false; sharing.value = false; summary.value = undefined
  clearDestination()
  wechatTrigger = undefined
  notice.value = ''; error.value = ''; posterOpen.value = false
  cardMode.value = 'share'
  videoMode.value = false
  videoTarget.value = undefined
  clearShareCard()
  if (brandMenu.value) brandMenu.value.open = false
  if (manage.value) manage.value.open = false
  quote.value = ''; signature.value = ''; artworkFailed.value = false; clearPoster()
}
watch([quote, signature, locale, publicCover], clearPoster, { flush: 'sync' })
watch(locale, () => {
  notice.value = ''
  youtubeCopyStatus.value = undefined
  if (posterOpen.value && posterPurpose.value !== 'customize' && valid()) void makePoster()
})

async function refresh({ change, afterChange, prepare = false }: {
  change?: () => Promise<unknown>; afterChange?: () => void; prepare?: boolean
} = {}) {
  const asset = props.asset, work = props.workId
  if (busy.value || !props.open || !asset) return
  const revision = importedRevisionId.value, title = props.workTitle
  const turn = ++generation
  clearDestination()
  busy.value = true; sharing.value = false; error.value = ''; notice.value = ''; clearPoster()
  const request = async () => {
    if (turn !== generation) return
    let result = change ? undefined : await getSongShareStatus(work, asset.id)
    if (turn !== generation) return
    const firstShare = prepare && result?.status === 'PRIVATE'
    if (change || firstShare) {
      await (change ? change() : createShare(work, asset.id, revision, title))
      if (turn !== generation) return
      if (firstShare) emit('created')
      else afterChange?.()
      result = await getSongShareStatus(work, asset.id)
    }
    return result
  }
  // Serialize the first status check with creation so a reopened panel can reuse its result.
  const pending = pendingChanges.get(work)
  const operation = pending ? pending.catch(() => undefined).then(request) : request()
  if (change || prepare) pendingChanges.set(work, operation)
  try {
    const result = await operation
    if (turn !== generation) return
    summary.value = result
    quote.value = ''
    if (change && result?.card) {
      busy.value = false
      await nextTick()
      if (turn === generation) dialog.value?.querySelector<HTMLAnchorElement>('.international-wechat')?.focus({ preventScroll: true })
    }
  } catch (cause) {
    if (turn !== generation) return
    summary.value = undefined
    error.value = cause instanceof Error ? cause.message : '分享状态暂时无法读取'
  } finally {
    if (pendingChanges.get(work) === operation) pendingChanges.delete(work)
    if (turn === generation) busy.value = false
  }
}

function prepareOpenedShare() {
  const version = props.asset && JSON.stringify([props.workId, props.asset.id])
  if (openingVersion === undefined && version) openingVersion = version
  return refresh({ prepare: version === openingVersion && canCreate.value })
}

function create() {
  const asset = props.asset
  if (!asset || !canCreate.value || !summary.value) return
  const work = props.workId, revision = importedRevisionId.value, title = props.workTitle
  return refresh({ change: () => createShare(work, asset.id, revision, title), afterChange: () => emit('created') })
}

watch([() => props.open, context], async ([open]) => {
  if (!open) openingVersion = undefined
  reset()
  const turn = generation
  await nextTick()
  if (turn !== generation) return
  if (!open) { closeDialog(); return }
  const element = dialog.value
  if (element && !element.hasAttribute('open')) {
    if (typeof element.showModal === 'function') element.showModal()
    else {
      fallbackOpener = document.activeElement instanceof HTMLElement ? document.activeElement : undefined
      fallbackOpen.value = true
      element.setAttribute('open', '')
      element.querySelector<HTMLElement>('#song-share-title')?.focus()
    }
  }
  await prepareOpenedShare()
}, { immediate: true, flush: 'sync' })
async function loadYoutubeAccount() {
  if (!props.open || !desktopWeb || insideWechat || youtubeLoading.value) return
  const request = ++youtubeRequest
  youtubeLoading.value = true
  youtubeError.value = false
  try {
    const account = await youtubeAccount()
    if (request === youtubeRequest && props.open) youtubeConnection.value = account
  } catch (error) {
    if (request !== youtubeRequest) return
    if (typeof error === 'object' && error !== null && 'status' in error && error.status === 404)
      youtubeConnection.value = { enabled: false, channelId: null, channelTitle: null }
    else youtubeError.value = true
  } finally {
    if (request === youtubeRequest) youtubeLoading.value = false
  }
}
watch(() => props.open, (open, _, onCleanup) => {
  ++youtubeRequest
  youtubeConnection.value = undefined
  youtubeLoading.value = false
  youtubeError.value = false
  onCleanup(() => { ++youtubeRequest })
  if (open) void loadYoutubeAccount()
}, { immediate: true })
watch([() => props.open, () => props.youtubeResume, youtubeConnection, song], ([open, resume, account, card]) => {
  if (!open || !resume || !account?.enabled || !card || videoMode.value) return
  openVideoMode()
  videoTarget.value = 'youtube'
  youtubeDirectUpload.value = true
})
function clearYoutubeConnection() {
  youtubeConnection.value = { enabled: true, channelId: null, channelTitle: null }
}
function closeDialog() {
  const element = dialog.value
  if (!element?.hasAttribute('open')) return
  if (fallbackOpen.value) {
    element.removeAttribute('open')
    fallbackOpen.value = false
    if (fallbackOpener?.isConnected) fallbackOpener.focus()
    fallbackOpener = undefined
  } else element.close()
}
function fallbackKeydown(event: KeyboardEvent) {
  if (!fallbackOpen.value || !dialog.value) return
  if (event.key === 'Escape') {
    event.preventDefault()
    emit('close')
    return
  }
  trapDialogTab(event, dialog.value)
}
function trapDialogTab(event: KeyboardEvent, element: HTMLDialogElement) {
  if (event.key !== 'Tab') return
  const focusable = [...element.querySelectorAll<HTMLElement>(
    'a[href], button:enabled, input:enabled, select:enabled, textarea:enabled, summary',
  )].filter(element => element.getClientRects().length > 0)
  const activeElement = document.activeElement
  const first = focusable[0], last = focusable[focusable.length - 1]
  if (!first || (event.shiftKey ? activeElement === first : activeElement === last)) {
    event.preventDefault()
    const nextFocus = event.shiftKey ? last : first
    nextFocus?.focus()
  }
}
function openEmailDialog(opener: EventTarget | null) {
  const element = emailDialog.value
  if (!element || element.open) return
  emailOpener = opener instanceof HTMLElement ? opener : undefined
  if (typeof element.showModal === 'function') element.showModal()
  else {
    emailFallbackOpen.value = true
    element.open = true
  }
  element.querySelector<HTMLElement>('a[href]')?.focus({ preventScroll: true })
}
function closeEmailDialog(restoreFocus = true) {
  const element = emailDialog.value
  if (!element?.open) return
  if (emailFallbackOpen.value) {
    element.open = false
    emailFallbackOpen.value = false
  } else element.close()
  const opener = emailOpener
  emailOpener = undefined
  if (restoreFocus) void nextTick(() => {
    if (!element.open && opener?.isConnected) opener.focus({ preventScroll: true })
  })
}
function emailFallbackKeydown(event: KeyboardEvent) {
  if (!emailFallbackOpen.value || !emailDialog.value) return
  if (event.key === 'Escape') {
    event.preventDefault()
    closeEmailDialog()
  } else trapDialogTab(event, emailDialog.value)
}
function checkLink() {
  if (valid()) return true
  if (song.value && !(Date.parse(expires.value) > Date.now())) retireExpiredShare()
  if (props.open && !busy.value) error.value = '分享链接已过期，请重新创建分享。'
  return false
}
function previewSong() {
  if (track.value && checkLink()) void player.toggle(track.value)
}
const linkInput = ref<HTMLInputElement>()
async function copy() {
  if (!checkLink()) return
  const turn = generation, address = shareLink.value
  const current = () => turn === generation && shareLink.value === address && valid()
  const copied = await copyInternationalShareLink(address, linkInput.value, current)
  if (current()) notice.value = copied ? '复制成功' : '请选中链接手动复制。'
}
async function makeShareCard() {
  if (!song.value || !valid() || cardBusy.value || shareCard.value) return
  const selected = song.value, card = ++cardGeneration, turn = generation, address = shareLink.value
  const current = () => card === cardGeneration && turn === generation && shareLink.value === address && valid()
  cardBusy.value = true
  cardFailed.value = false
  try {
    const renderer = await import('../model/song-poster')
    if (!current()) return
    const image = await renderer.renderSongShareCard({
      title: selected.title, artist: selected.creator, cover: publicCover.value, link: address, scanLabel: t('扫码试听'),
    })
    if (!current()) return
    if (image.type !== 'image/png' || !image.size) {
      cardFailed.value = true
      return
    }
    shareCard.value = { image, url: URL.createObjectURL(image) }
  } catch {
    if (current()) cardFailed.value = true
  } finally {
    if (card === cardGeneration) cardBusy.value = false
  }
}
function changeCardMode(mode: 'share' | 'instagram') {
  if (!checkLink()) return
  cardMode.value = mode
  cardHandoffUnavailable.value = false
  cardCopyStatus.value = undefined
}
function focusCardControls() {
  const turn = generation, mode = cardMode.value
  void nextTick(() => {
    if (turn !== generation || !valid() || cardMode.value !== mode) return
    shareCardSection.value?.scrollIntoView?.({ block: 'nearest' })
    shareCardHeading.value?.focus({ preventScroll: true })
  })
}
async function copyForInstagram() {
  if (!checkLink()) return
  const address = shareLink.value, card = cardGeneration, mode = cardMode.value
  const current = () => card === cardGeneration && cardMode.value === mode && shareLink.value === address && valid()
  const copied = await copyInternationalShareLink(address, cardCopyInput.value ?? linkInput.value, current)
  if (!current()) return
  cardCopyStatus.value = copied ? 'instagram' : 'manual'
  if (!copied) {
    await nextTick()
    if (current()) { cardCopyInput.value?.focus(); cardCopyInput.value?.select() }
  }
}
async function sendShareCard() {
  const data = cardShareData.value
  if (!data || sharing.value || !checkLink()) return
  const turn = generation, card = cardGeneration, mode = cardMode.value
  sharing.value = true
  try {
    const result = await shareInternationalCard(data)
    if (result === 'unavailable' && turn === generation && card === cardGeneration && mode === cardMode.value && valid()) {
      cardHandoffUnavailable.value = true
      if (mode === 'instagram') focusCardControls()
    }
  } finally {
    if (turn === generation) sharing.value = false
  }
}
async function copyForYoutube() {
  if (!checkLink()) return
  const request = qrRequest, address = shareLink.value
  const current = () => request === qrRequest && youtubeOpen.value && shareLink.value === address && valid()
  const copied = await copyInternationalShareLink(address, youtubeInput.value ?? linkInput.value, current)
  if (!current()) return
  youtubeCopyStatus.value = copied ? 'copied' : 'manual'
  if (!copied) {
    await nextTick()
    if (current()) { youtubeInput.value?.focus(); youtubeInput.value?.select() }
  }
}
function showManagement() {
  if (brandMenu.value) brandMenu.value.open = false
  if (!manage.value) return
  manage.value.open = true
  const heading = manage.value.querySelector('summary')
  heading?.focus()
  heading?.scrollIntoView?.({ block: 'nearest' })
}
function openVideoMode() {
  clearDestination()
  posterOpen.value = false
  cardMode.value = 'share'
  videoTarget.value = undefined
  videoMode.value = true
  void nextTick(() => videoComposer.value?.focusControls())
}
function toggleVideoMode() {
  if (!checkLink()) return
  if (videoVisible.value) {
    videoMode.value = false
    videoTarget.value = undefined
    youtubeDirectUpload.value = false
  } else openVideoMode()
}
function openInstagramStoryImage() {
  videoMode.value = false
  videoTarget.value = undefined
  changeCardMode('instagram')
  if (cardShareData.value) void sendShareCard()
  else focusCardControls()
}
function chooseShareChannel(event: MouseEvent, channel: (typeof channelRoutes.value)[number]) {
  if (!checkLink()) { event.preventDefault(); return }
  if (channel.id === 'wechat') {
    void chooseWechat(event)
    return
  }
  if (desktopWeb && (channel.id === 'youtube' || channel.id === 'instagram')) {
    event.preventDefault()
    clearDestination()
    posterOpen.value = false
    cardMode.value = 'share'
    videoMode.value = false
    videoTarget.value = channel.id
    void nextTick(() => videoComposer.value?.focusControls())
    return
  }
  if (channel.id === 'instagram' || (channel.id === 'youtube' && mobileYoutube)) {
    event.preventDefault()
    clearDestination()
    posterOpen.value = false
    cardMode.value = 'share'
    videoTarget.value = channel.id
    // Use the original tap when the preloaded file is ready.
    if (!videoComposer.value?.send(channel.id)) void nextTick(() => videoComposer.value?.focusControls())
    return
  }
  if (channel.id === 'youtube' && youtubeConnection.value?.enabled) {
    event.preventDefault()
    if (!videoMode.value) openVideoMode()
    else clearDestination()
    videoTarget.value = 'youtube'
    void nextTick(() => videoComposer.value?.focusControls())
    return
  }
  clearDestination()
  posterOpen.value = false
  notice.value = ''
  if (videoMode.value) videoTarget.value = channel.id
  else if (cardMode.value === 'instagram') changeCardMode('share')
  youtubeOpen.value = channel.id === 'youtube'
  if (channel.id === 'email') openEmailDialog(event.currentTarget)
  else if (channel.fallback && !youtubeOpen.value) {
    fallbackChannel.value = channel.id
  }
}
function openCardOptions() {
  if (brandMenu.value?.open) {
    brandMenu.value.open = false
    brandMenu.value.querySelector('summary')?.focus({ preventScroll: true })
  }
  if (sharing.value || !checkLink()) return
  changeCardMode('share')
  if (cardShareData.value) void sendShareCard()
  else focusCardControls()
}
async function showFeedback(result: WechatShareFeedback | undefined, request: number) {
  if (!result || request !== qrRequest || !props.open || !valid()) return
  handoffMessage.value = result.message
  if (client?.isWindows && result.clipboard) manualAddressVisible.value = result.clipboard === 'manual'
  if (result.clipboard === 'manual') {
    await nextTick()
    if (request === qrRequest && props.open) { manualLink.value?.focus(); manualLink.value?.select() }
  }
}
async function copyShareDraft() {
  if (!client || !wechatGuideOpen.value || !checkLink()) return
  const request = qrRequest
  try {
    await showFeedback(await client.copyDraft(shareData.value, 'friend'), request)
  } catch {
    await showFeedback({ message: '请手动复制歌曲页地址。', clipboard: 'manual' }, request)
  }
}
async function chooseWechat(event: MouseEvent) {
  if (!checkLink()) { event.preventDefault(); return }
  // The public listening page registers its title, link and thumbnail with the WeChat JS-SDK.
  if (platform.kind === 'web' && insideWechat) return
  if (sharing.value || !song.value) { event.preventDefault(); return }
  event.preventDefault()
  if (desktopWechatQr) {
    wechatTrigger = event.currentTarget instanceof HTMLElement ? event.currentTarget : undefined
    return showWechatGuide()
  }
  const turn = generation, id = song.value.songId
  const current = () => turn === generation && valid() && id === song.value?.songId
  if (platform.kind !== 'web') {
    sharing.value = true; error.value = ''; notice.value = ''
    try {
      const { shareNativeMusic } = await import('../../../platform/native/wechat-music')
      if (current() && await shareNativeMusic(id, 'friend', current) && current()) notice.value = '已交给微信，请在微信中完成分享。'
    } catch (cause) {
      if (current()) error.value = cause instanceof Error ? cause.message : '暂时无法打开微信。'
    } finally { if (turn === generation) sharing.value = false }
    return
  }
  if (canUseMobileShareSheet) {
    sharing.value = true
    const request = qrRequest
    try {
      // Some share targets discard the listening URL when a file is attached.
      const result = await shareInternationalSong(sharePayload.value)
      if (result !== 'unavailable' || !current() || request !== qrRequest) return
    } finally { if (turn === generation) sharing.value = false }
  }
  await showWechatGuide()
}
function closeWechatGuide() {
  clearDestination()
  wechatTrigger?.focus({ preventScroll: true })
  wechatTrigger = undefined
}
async function showWechatGuide(expandQr = false) {
  if (!checkLink()) return
  const firstOpen = !wechatGuideOpen.value
  clearDestination()
  wechatGuideOpen.value = true
  posterOpen.value = false
  videoMode.value = false
  videoTarget.value = undefined
  notice.value = ''
  const request = qrRequest
  void nextTick(() => {
    if (request !== qrRequest) return
    if (wechatDialog.value) {
      if (wechatDialog.value.showModal) wechatDialog.value.showModal()
      else wechatDialog.value.setAttribute('open', '')
      wechatDialog.value.querySelector<HTMLElement>('h2')?.focus()
    } else {
      if (expandQr && wechatQrDetails.value) wechatQrDetails.value.open = true
      if (firstOpen) dialog.value?.querySelector<HTMLElement>('#wechat-friend-guide')?.focus()
    }
  })
  try {
    const address = shareLink.value
    const renderer = await import('../model/song-poster')
    if (request !== qrRequest || !valid()) return
    const image = await renderer.wechatShareQr(address, desktopWechatQr ? undefined : 'friend')
    if (request === qrRequest && valid()) qr.value = image
  } catch { if (request === qrRequest) qrError.value = true }
}
async function makePoster() {
  if (!song.value || posterBusy.value || !checkLink()) return
  if (posterBlob.value) return
  const turn = ++posterGeneration, before = generation
  posterBusy.value = true; posterError.value = ''
  try {
    const renderer = await import('../model/song-poster')
    if (turn !== posterGeneration || before !== generation || !props.open || !song.value || !valid()) return
    const blob = await renderer.renderInternationalSongPoster({
      title: song.value.title, artist: song.value.creator || '', cover: publicCover.value, link: shareLink.value,
      tagline: invitation.value, quote: quote.value, signature: signature.value.trim(), scanLabel: t('扫码试听'),
    })
    if (turn !== posterGeneration || before !== generation || !props.open || !valid()) return
    posterUrl.value = URL.createObjectURL(blob)
    posterBlob.value = blob
  } catch {
    if (turn === posterGeneration) posterError.value = '海报生成失败，请重试或复制链接。'
  }
  finally { if (turn === posterGeneration) posterBusy.value = false }
}
async function openPoster(purpose: PosterPurpose) {
  if (!checkLink()) return
  const turn = generation
  clearDestination()
  posterPurpose.value = purpose
  posterOpen.value = true
  notice.value = ''
  void nextTick(() => {
    if (turn === generation && posterOpen.value) posterSection.value?.scrollIntoView?.({ block: 'nearest' })
  })
  await makePoster()
  if (turn !== generation || !posterOpen.value || posterPurpose.value !== purpose || !posterUrl.value || !valid()) return
  if (purpose === 'download' && song.value) {
    const download = document.createElement('a')
    if ('download' in download && !insideWechat) {
      download.href = posterUrl.value
      download.download = posterFilename(song.value.title)
      download.click()
    }
  }
}
async function sharePoster() {
  if (!posterBlob.value || !song.value || sharing.value || !checkLink()) return
  const turn = generation, poster = posterGeneration, purpose = posterPurpose.value
  sharing.value = true
  notice.value = ''
  try {
    const result = insideWechat ? 'unavailable' : await shareInternationalPoster(posterBlob.value, song.value.title)
    if (result === 'unavailable' && turn === generation && poster === posterGeneration
      && purpose === posterPurpose.value && posterOpen.value && valid()) {
      notice.value = '当前应用无法直接分享，请复制链接或保存海报。'
    }
  } finally {
    if (turn === generation) sharing.value = false
  }
}
function revoke(all: boolean) {
  const asset = props.asset, work = props.workId, oldTrack = track.value?.id
  const prompt = all ? '将关闭这个作品创建过的所有礼物链接，是否继续？' : '撤销这个歌曲版本的公开试听？'
  if (!asset || busy.value || !window.confirm(t(prompt))) return
  return refresh({
    change: () => all ? revokeShares(work) : revokeSongShare(work, asset.id),
    afterChange: () => {
      posterOpen.value = false
      if (oldTrack && player.current?.id === oldTrack) player.reset()
      notice.value = all ? '此作品的全部分享已撤销，已购买者仍可下载已购音频。' : '此版本的公开试听已撤销。'
      emit('revoked')
    },
  })
}
onBeforeUnmount(() => { ++youtubeRequest; generation++; clearDestination(); clearPoster(); clearShareCard(); closeDialog() })
</script>

<template>
  <div v-if="fallbackOpen && open" class="song-share-fallback-backdrop" aria-hidden="true" @wheel.prevent @touchmove.prevent></div>
  <dialog ref="dialog" class="song-share-dialog international-share-dialog" :class="{ 'dialog-fallback': fallbackOpen }"
    aria-labelledby="song-share-title" aria-modal="true" role="dialog" :inert="emailFallbackOpen || undefined"
    :aria-hidden="emailFallbackOpen || undefined" @cancel.prevent="emit('close')"
    @close="open && !dialog?.hasAttribute('open') && emit('close')" @keydown="fallbackKeydown">
    <header class="international-share-header">
      <button class="international-round-control" type="button" :aria-label="t('关闭分享')" @click="emit('close')">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="m5 5 14 14M19 5 5 19"/></svg>
      </button>
      <div class="international-brand">
        <img :src="brandLogo" alt="">
        <div><strong>{{ t('青风音乐') }}</strong><span>cheerfulmusic.com</span></div>
      </div>
      <details ref="brandMenu" class="international-brand-menu">
        <summary class="international-round-control" :aria-label="t('分享菜单')">
          <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="4" cy="12" r="1.9"/><circle cx="12" cy="12" r="1.9"/><circle cx="20" cy="12" r="1.9"/></svg>
        </summary>
        <div class="international-brand-menu-items">
          <template v-if="song && link && !busy">
            <button type="button" :disabled="sharing" @click="openCardOptions">{{ t('更多选项') }}</button>
            <a :href="listeningLink" target="_blank" rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">{{ t('打开收听页') }}</a>
            <a :href="xPlayerLink" target="_blank" rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">{{ t('预览 X 播放器') }}</a>
          </template>
          <button type="button" @click="showManagement">{{ t('管理分享') }}</button>
        </div>
      </details>
    </header>
    <section class="song-share-content" :aria-busy="busy">
      <h2 id="song-share-title" tabindex="-1">{{ t('分享歌曲') }}</h2>
      <p v-if="summary" class="save-info" role="status">
        {{ t(stateLabel[summary.status]) }}
        <template v-if="summary.status !== 'PRIVATE'"> · {{ t('{count} 次访问', { count: summary.views }) }} · {{ t('{count} 次播放', { count: summary.plays }) }}</template>
      </p>
      <div v-if="loadError && !song && !busy" class="notice error" role="alert">
        <p>{{ t(loadError) }}</p>
        <button type="button" class="international-secondary" @click="emit('retry')">{{ t('重试') }}</button>
      </div>
      <p v-else-if="busy" role="status">{{ t('正在准备歌曲卡片…') }}</p>
      <p v-else-if="!canCreate" role="status">{{ t('正在读取歌曲对应的歌词，请稍候…') }}</p>
      <p v-if="error" class="notice error" role="alert">{{ t(error) }}</p>
      <template v-if="song && link && !busy">
        <section ref="shareCardSection" class="international-rich-share" aria-labelledby="rich-share-heading">
          <article class="share-song-card international-song-card">
            <div class="international-song-details">
              <h3>{{ song.title }}</h3>
              <span v-if="song.creator" class="international-song-artist">{{ song.creator }}</span>
              <p>{{ invitation }}</p>
            </div>
            <div class="international-song-cover">
              <img v-if="shareCard" class="international-share-card-image" :src="shareCard.url" :alt="t('歌曲分享图卡预览')">
              <img v-else-if="song.hasCover && !artworkFailed" :src="cover" :alt="t('歌曲封面')" @error="artworkFailed = true">
              <span v-else class="international-cover-placeholder" role="img" :aria-label="t('封面暂无')">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M9 17V7l11-3v10M9 10l11-3"/><ellipse cx="6" cy="17" rx="3" ry="2"/><ellipse cx="17" cy="14" rx="3" ry="2"/>
                </svg>
              </span>
            </div>
          </article>
          <div class="international-card-controls">
            <div v-if="cardMode === 'instagram'" class="international-story-heading">
              <h3 id="rich-share-heading" ref="shareCardHeading" tabindex="-1">{{ t('Instagram 快拍') }}</h3>
              <button type="button" class="international-back-to-card" @click="changeCardMode('share'); focusCardControls()">{{ t('返回分享图卡') }}</button>
            </div>
            <h3 v-else id="rich-share-heading" ref="shareCardHeading" tabindex="-1">{{ t('分享图卡预览') }}</h3>
            <p v-if="cardMode === 'instagram'" class="international-story-guide">{{ t(cardShareData
              ? '在系统分享菜单选择 Instagram 快拍。进入编辑界面后，可以用链接贴纸添加歌曲链接。'
              : '保存图片后上传到 Instagram 快拍，再用链接贴纸添加歌曲链接。') }}</p>
            <p v-if="cardBusy" role="status">{{ t('正在准备分享图卡…') }}</p>
            <p v-if="cardFailed" class="notice error" role="alert">{{ t('分享图卡生成失败。') }}</p>
            <p v-if="cardHandoffUnavailable" role="status">{{ t('系统分享未能接收图片。请下载图片并复制链接。') }}</p>
            <div class="international-card-share-actions">
              <button v-if="cardShareData" type="button" class="international-card-primary" :disabled="sharing"
                @click="sendShareCard">{{ t(cardMode === 'instagram' ? '分享快拍图片' : '分享图卡') }}</button>
              <button v-else-if="cardFailed" type="button" class="international-card-primary" @click="makeShareCard">{{ t('重试') }}</button>
              <a v-if="shareCard" class="international-secondary" :class="{ 'international-card-primary': !cardShareData }"
                :href="shareCard.url" :download="shareCardFilename(song.title)"
                @click="!checkLink() && $event.preventDefault()">{{ t('下载图片') }}</a>
              <a class="international-secondary" href="https://www.instagram.com/direct/new/"
                target="_blank" rel="noopener noreferrer"
                @click="checkLink() ? copyForInstagram() : $event.preventDefault()">{{ t('复制链接并打开 IG 私信') }}</a>
            </div>
            <p v-if="shareCard && (cardMode === 'instagram' || insideWechat)" class="international-story-guide">{{ t('也可以长按图片保存。') }}</p>
            <p v-if="cardMode === 'instagram' && shareCard && !cardShareData && instagramHref" class="international-story-guide">
              <a :href="instagramHref" :target="shareClient === 'desktop' ? '_blank' : undefined"
                rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">{{ t('打开 Instagram') }}</a>
            </p>
            <p v-if="cardCopyStatus === 'instagram'" role="status">{{ t('歌曲链接已复制。选择 IG 好友后，粘贴链接并发送。') }}</p>
            <template v-else-if="cardCopyStatus === 'manual'">
              <p role="status">{{ t('请选中链接手动复制。') }}</p>
              <input ref="cardCopyInput" :value="shareLink" :aria-label="t('歌曲分享链接')"
                readonly spellcheck="false" @focus="($event.target as HTMLInputElement).select()">
            </template>
          </div>
        </section>
        <button class="international-preview" type="button" :aria-busy="previewStarting"
          :aria-label="previewStarting ? t('取消试听') : undefined" @click="previewSong">
          <span class="international-play-icon" aria-hidden="true"><PlaybackIcon :playing="currentPlaying"/></span>
          {{ t(previewStarting ? '正在加载试听…' : currentPlaying ? '暂停试听' : '播放试听') }}
          <svg class="international-preview-arrow" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </button>
        <p v-if="player.current?.id === track?.id && player.error" class="notice error" role="alert">{{ t(player.error) }}</p>
        <div class="share-video-mode">
          <h3 id="international-channel-heading" class="international-channel-heading">{{ t('分享到') }}</h3>
          <button type="button" :aria-pressed="videoVisible" aria-controls="share-video-composer" @click="toggleVideoMode">
            {{ t('有声封面') }}
          </button>
        </div>
        <div class="international-share-channels" role="group" aria-labelledby="international-channel-heading">
          <template v-for="channel in channelRoutes" :key="channel.id">
            <button v-if="channel.id === 'email' || channel.id === 'instagram' || (channel.id === 'youtube' && platform.kind === 'web')" type="button"
              :disabled="mobileShareVideoPreparing && (channel.id === 'instagram' || channel.id === 'youtube')"
              :aria-haspopup="channel.id === 'email' ? 'dialog' : undefined"
              :class="{ 'share-channel-selected': videoVisible && videoTarget === channel.id }"
              :aria-current="(videoVisible && videoTarget === channel.id) || undefined" @click="chooseShareChannel($event, channel)">
              <span class="international-channel-icon"><img :src="channel.icon" alt=""></span>
              {{ english ? channel.label : channel.chineseLabel }}
            </button>
            <a v-else :href="channelHref(channel)"
              :class="{ 'international-wechat': channel.id === 'wechat', 'share-channel-selected': videoVisible && videoTarget === channel.id }"
              :aria-current="(videoVisible ? videoTarget === channel.id : channel.id === 'wechat' && wechatGuideOpen) || undefined"
              :target="shareClient === 'desktop' && /^https?:/.test(channelHref(channel)) && channel.id !== 'wechat' ? '_blank' : undefined"
              rel="noopener noreferrer" @click="chooseShareChannel($event, channel)">
              <span class="international-channel-icon"><img :src="channel.icon" alt=""></span>
              {{ english ? channel.label : channel.chineseLabel }}
            </a>
          </template>
        </div>
        <p v-if="mobileShareVideoPreparing" class="international-story-guide" role="status">
          {{ t('正在准备分享用的视频文件…') }}
        </p>
        <p v-if="webFallback?.fallback" class="international-story-guide">
          <a :href="webFallback.fallback" target="_blank" rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">
            {{ t('应用未打开？在网页继续使用{platform}', { platform: english ? webFallback.label : webFallback.chineseLabel }) }}
          </a>
        </p>
        <ShareVideoComposer v-if="open && (videoVisible || prepareMobileVideo) && asset && track && (shareCard || fullYoutubeVideo)" id="share-video-composer"
          :hidden="!videoVisible" :mobile-youtube="mobileYoutube" :card="shareCard?.image"
          :key="JSON.stringify([workId, asset.id, shareLink, fullYoutubeVideo, !!desktopUploadHref])"
          ref="videoComposer" :work="workId" :asset="asset.id" :track="track"
          :lyrics="song.lyrics" :artist="song.creator || ''" :link="shareLink" :target="videoTarget" :inside-wechat="insideWechat"
          :youtube-account="fullYoutubeVideo ? youtubeConnection : undefined" :youtube-resume="youtubeResume"
          :desktop-upload-href="desktopUploadHref"
          :instagram-href="instagramHref" @youtube-disconnected="clearYoutubeConnection" />
        <div v-else-if="videoVisible" class="destination-guide" role="status">
          <template v-if="cardFailed">
            <p>{{ t('暂时无法生成分享图卡，请重试。') }}</p>
            <button type="button" class="international-secondary" @click="makeShareCard">{{ t('重试') }}</button>
          </template>
          <p v-else>{{ t('正在准备分享用的视频文件…') }}</p>
        </div>
        <div v-if="videoVisible && videoTarget === 'instagram'" class="destination-guide">
          <button type="button" class="international-secondary" @click="openInstagramStoryImage">
            {{ t('分享快拍图片') }}
          </button>
        </div>
        <button v-if="canUseMobileShareSheet && !wechatGuideOpen" class="wechat-qr-entry"
          type="button" :disabled="sharing" @click="showWechatGuide(true)">{{ t('微信扫码发送歌曲卡片') }}</button>
        <div v-if="desktopWeb && videoTarget === 'youtube' && !fullYoutubeVideo && (youtubeConnection?.enabled || youtubeError)"
          class="destination-guide youtube-share-guide" aria-live="polite">
          <button v-if="youtubeConnection?.enabled" type="button" class="international-secondary"
            @click="youtubeDirectUpload = true">{{ t('站内上传完整歌曲视频') }}</button>
          <template v-else-if="youtubeError">
            <p role="status">{{ t('暂时无法读取 YouTube 频道，请重试。') }}</p>
            <button type="button" class="international-secondary" @click="loadYoutubeAccount">{{ t('重试') }}</button>
          </template>
        </div>
        <div v-if="youtubeOpen && !desktopWeb"
          class="destination-guide youtube-upload-fallback">
          <div>
            <p>{{ t('选择要上传的视频，再把歌曲链接粘贴到视频简介里。') }}</p>
            <div class="youtube-share-actions">
              <button type="button" class="international-secondary" @click="copyForYoutube">
                {{ t('复制歌曲链接') }}
              </button>
              <a class="international-secondary" :href="youtubeUploadUrl" target="_blank" rel="noopener noreferrer"
                @click="!checkLink() && $event.preventDefault()">{{ t('打开 YouTube 上传页面') }}</a>
            </div>
            <p v-if="youtubeCopyStatus === 'copied'" role="status">{{ t('复制成功') }}</p>
            <template v-if="youtubeCopyStatus === 'manual'">
              <p role="status">{{ t('请选中链接手动复制。') }}</p>
              <input ref="youtubeInput" :value="shareLink" :aria-label="t('歌曲分享链接')"
                readonly spellcheck="false" @focus="($event.target as HTMLInputElement).select()">
            </template>
          </div>
        </div>
        <dialog v-if="desktopWechatQr && wechatGuideOpen" id="wechat-friend-guide" ref="wechatDialog"
          class="wechat-qr-dialog" aria-labelledby="wechat-qr-title" aria-modal="true" role="dialog"
          @cancel.stop.prevent="closeWechatGuide" @keydown.esc.stop="!wechatDialog?.showModal && closeWechatGuide()">
          <header>
            <h2 id="wechat-qr-title" tabindex="-1">{{ t('分享到微信') }}</h2>
            <button type="button" :aria-label="t('关闭')" @click="closeWechatGuide">×</button>
          </header>
          <div class="wechat-scan-guide">
            <img v-if="qr" :src="qr" width="220" height="220" :alt="t('微信分享二维码')">
            <p v-else-if="!qrError" role="status">{{ t('正在生成二维码…') }}</p>
            <p v-else role="status">{{ t('二维码暂时无法生成，请重试。') }}</p>
            <p>{{ t('用手机微信扫描二维码，再点右上角「…」，选择「发送给朋友」或「分享到朋友圈」。') }}</p>
            <button v-if="qrError" type="button" class="international-secondary" @click="showWechatGuide()">{{ t('重试') }}</button>
          </div>
        </dialog>
        <div v-else-if="wechatGuideOpen" id="wechat-friend-guide" class="destination-guide" tabindex="-1"
          role="region" :aria-label="t('微信扫码发送歌曲卡片')">
          <div>
            <template v-if="client">
              <template v-if="!client.isWindows || manualAddressVisible">
                <label for="creator-share-draft">{{ t(client.isWindows ? '歌曲页地址' : '待发送内容') }}</label>
                <textarea id="creator-share-draft" ref="manualLink" readonly rows="3" :value="client.draft(shareData, 'friend')" @focus="manualLink?.select()"></textarea>
              </template>
              <button type="button" class="wechat-open" @click="copyShareDraft">{{ t(client.isWindows ? '复制到电脑微信打开' : '复制发送内容') }}</button>
              <a class="wechat-open" :href="client.clientUrl">{{ t(client.isWindows ? '打开电脑微信' : '打开微信') }}</a>
            </template>
            <p v-if="handoffMessage" role="status">{{ t(handoffMessage) }}</p>
            <details ref="wechatQrDetails" class="wechat-qr-details">
              <summary>{{ t('备用方式：微信扫码') }}</summary>
              <img v-if="qr" :src="qr" width="144" height="144" :alt="t('在微信中打开歌曲的二维码')">
              <p v-if="qrError" role="status">{{ t('二维码暂时无法生成，可重新点选分享方式。') }}</p>
              <p v-else-if="!qr" role="status">{{ t('正在生成二维码…') }}</p>
              <template v-else>
                <p>{{ t('用微信扫一扫打开歌曲，再点右上角「…」选择「发送给朋友」。') }}</p>
                <p>{{ t('同一部手机上可截图，再从微信扫一扫的相册打开。') }}</p>
              </template>
            </details>
          </div>
        </div>
      </template>
      <template v-if="song && link && !busy">
        <div class="international-share-actions" role="group" :aria-label="t('分享操作')">
          <button type="button" :disabled="posterBusy" @click="openPoster('download')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v12m-5-5 5 5 5-5M4 16v5h16v-5"/></svg>
            {{ t('下载海报') }}
          </button>
          <button type="button" :disabled="sharing" @click="openCardOptions">
            <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="4" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="20" cy="12" r="2"/></svg>
            {{ t('更多选项') }}
          </button>
        </div>
        <div class="international-share-link">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m10 13 4-4m-5 6-2 2a3.5 3.5 0 0 1-5-5l4-4a3.5 3.5 0 0 1 5 0m4 1 2-2a3.5 3.5 0 0 1 5 5l-4 4a3.5 3.5 0 0 1-5 0" transform="rotate(-3 12 12)"/></svg>
          <input id="song-share-link" ref="linkInput" :value="shareLink" :title="shareLink" :aria-label="t('歌曲分享链接')"
            readonly spellcheck="false" @focus="($event.target as HTMLInputElement).select()">
          <button type="button" :aria-label="t('复制本曲链接')" @click="copy">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3.5" y="7.5" width="13" height="13" rx="2"/><path d="M8 7.5V5a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-2.5"/></svg>
          </button>
        </div>
        <p v-if="summary?.status === 'SHAREABLE'" class="international-public-note">
          <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2 3 6v5c0 5 3.9 9.4 9 11 5.1-1.6 9-6 9-11V6l-9-4Z"/><path d="m8 12 2.6 2.6 5.4-5.4" stroke="#fff" stroke-width="1.8" fill="none" stroke-linecap="round" stroke-linejoin="round"/></svg>
          {{ t('有链接的人都可以公开试听。') }}
        </p>
        <p v-if="localShareAddress(link)" class="notice">{{ t('当前链接是本机或内网地址，朋友的设备需要能访问此地址才能收听。') }}</p>
        <section v-if="posterOpen" ref="posterSection" class="international-poster-workspace" aria-labelledby="international-poster-heading">
          <div>
            <h3 id="international-poster-heading">{{ t('歌曲海报') }}</h3>
            <div v-if="posterPurpose === 'customize'" class="poster-customization">
              <label>{{ t('海报歌词') }}
                <select v-model="quote">
                  <option value="">{{ t('不展示歌词') }}</option>
                  <option v-for="line in quotes" :key="line" :value="line">{{ line }}</option>
                </select>
              </label>
              <label>{{ t('作者署名（选填）') }}
                <input v-model="signature" maxlength="24" :placeholder="song.creator || t('写下你想展示的名字')">
              </label>
              <button class="international-secondary" type="button" :disabled="posterBusy" @click="makePoster">{{ t('生成海报预览') }}</button>
            </div>
            <p v-else-if="posterUrl && posterPurpose === 'download'">{{ t('也可以长按图片保存。') }}</p>
            <p v-if="posterBusy" role="status">{{ t('正在制作海报…') }}</p>
            <p v-if="posterError" class="notice error" role="alert">{{ t(posterError) }}</p>
            <div class="international-poster-actions">
              <a v-if="posterUrl" class="international-secondary" :href="posterUrl" :download="posterFilename(song.title)"
                @click="!checkLink() && $event.preventDefault()">{{ t('保存海报') }}</a>
              <button v-if="posterUrl && posterPurpose !== 'download' && hasSystemShare" type="button"
                class="international-secondary" :disabled="sharing" @click="sharePoster">{{ t('分享海报图片') }}</button>
              <button v-if="posterError && posterPurpose !== 'customize'" type="button" class="international-secondary" @click="makePoster">{{ t('重试') }}</button>
            </div>
          </div>
          <img v-if="posterUrl" :src="posterUrl" :alt="t('带试听二维码的歌曲海报')">
        </section>
      </template>
      <button v-if="!busy && !summary && error" class="button" type="button" @click="prepareOpenedShare">{{ t('重新读取分享状态') }}</button>
      <p v-if="notice" class="notice" :class="{ success: notice === '复制成功' }" role="status">{{ t(notice) }}</p>
      <details ref="manage" class="song-share-manage">
        <summary>{{ t('管理分享') }}</summary>
        <template v-if="song && link && !busy">
          <p>{{ t('公开试听有效期至') }} {{ formatDate(expires) }}</p>
          <button class="international-secondary" type="button" @click="openPoster('customize')">{{ t('自定义海报') }}</button>
          <WechatSelfCard :key="sharePath" :path="sharePath" />
          <PublicSongStory :key="'story-' + song.songId" :song-id="song.songId" />
        </template>
        <p>{{ t('撤销后未购买者无法继续访问；已付费解锁者仍可下载已购买音频。') }}</p>
        <button v-if="!busy && canCreate && summary && !song" class="text-button" type="button" @click="create">{{ t('启用公开试听') }}</button>
        <button v-if="song" class="text-button" type="button" :disabled="busy || !canCreate" @click="create">{{ t('更新分享卡片') }}</button>
        <button v-if="song" class="text-button" type="button" :disabled="busy" @click="revoke(false)">{{ t('撤销此版本分享') }}</button>
        <button class="text-button" type="button" :disabled="busy" @click="revoke(true)">{{ t('撤销本作品全部分享') }}</button>
      </details>
    </section>
  </dialog>
  <div v-if="emailFallbackOpen" class="share-email-backdrop" aria-hidden="true" @wheel.prevent @touchmove.prevent></div>
  <dialog ref="emailDialog" class="share-email-dialog" :class="{ 'share-email-fallback': emailFallbackOpen }"
    aria-labelledby="share-email-title" aria-modal="true" role="dialog" @cancel.prevent="closeEmailDialog()" @keydown="emailFallbackKeydown">
    <h2 id="share-email-title">{{ t('选择邮箱') }}</h2>
    <div class="share-email-providers">
      <template v-for="mail in webmailLinks" :key="mail.label">
        <a :href="mail.href" class="international-secondary" :target="mail.app ? undefined : '_blank'"
          rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">{{ mail.label }}</a>
        <a v-if="mail.fallback" :href="mail.fallback" class="text-button" target="_blank"
          rel="noopener noreferrer" @click="!checkLink() && $event.preventDefault()">{{ t('Gmail 网页版') }}</a>
      </template>
    </div>
    <button class="text-button share-email-back" type="button" @click="closeEmailDialog()">{{ t('返回分享') }}</button>
  </dialog>
</template>

<style src="../../../../public/brand/share-destinations.css"></style>
<style scoped src="./share-panel-international.css"></style>
<style scoped>
.song-share-dialog { max-width: none; }
.song-share-dialog:not([open]) { display: none; }
.song-share-fallback-backdrop { position: fixed; top: 0; right: 0; bottom: 0; left: 0; z-index: 999; background: #38272b77; }
.song-share-dialog.dialog-fallback[open] { display: block; position: fixed; top: 0; right: 0; bottom: 0; left: 0; z-index: 1000; margin: auto; }
.song-share-dialog::backdrop { background: #38272b66; backdrop-filter: blur(7px); }
.song-share-content { position: relative; }
.song-share-content p { font-size: 13px; line-height: 1.7; color: #78645d; }
.song-share-content .button { display: inline-flex; align-items: center; justify-content: center; min-height: 50px; padding: 12px 20px; border: 1px solid #f93822; border-radius: 999px; background: #f93822; color: white; font-weight: 600; white-space: normal; text-align: center; }
.song-share-manage { font-size: 12px; color: #8c7268; }
.song-share-manage summary { cursor: pointer; min-height: 44px; align-content: center; }
.song-share-manage .text-button { min-height: 44px; }
.destination-guide .wechat-open { display: inline-flex; align-items: center; min-height: 44px; }
.wechat-qr-dialog { position: fixed; inset: 0; width: min(24rem, calc(100% - 2rem)); max-height: calc(100% - 2rem); margin: auto; padding: 1.25rem; border: 1px solid #d9e8df; border-radius: 1rem; background: #fff; color: #192820; }
.wechat-qr-dialog::backdrop { background: #182c24aa; }
.wechat-qr-dialog header { display: flex; align-items: center; justify-content: space-between; gap: .75rem; }
.wechat-qr-dialog header h2 { margin: 0; font-size: 1.2rem; }
.wechat-qr-dialog header button { min-width: 2.75rem; min-height: 2.75rem; border: 0; border-radius: 50%; background: #ecf5ef; color: inherit; font-size: 1.35rem; cursor: pointer; }
.wechat-qr-entry { min-height: 44px; color: var(--accent-text); text-decoration: underline; }
.wechat-qr-details summary { min-height: 44px; padding-block: 10px; box-sizing: border-box; cursor: pointer; }
.wechat-qr-details img { display: block; max-width: 100%; height: auto; margin: 0 0 10px; }
.youtube-share-actions { display: flex; flex-wrap: wrap; gap: .5rem; margin: .5rem 0; }
.share-email-dialog {
  box-sizing: border-box;
  width: min(400px, calc(100% - 32px));
  margin: auto;
  padding: 20px;
  border: 1px solid #e4d5ca;
  border-radius: 16px;
  background: #fffaf4;
  color: #30221a;
  box-shadow: 0 16px 50px #38272b3d;
}
.share-email-dialog:not([open]) { display: none; }
.share-email-dialog::backdrop { background: #38272b66; }
.share-email-backdrop { position: fixed; inset: 0; z-index: 1001; background: #38272b66; }
.share-email-dialog.share-email-fallback { position: fixed; inset: 0; height: fit-content; z-index: 1002; }
.share-email-dialog h2 { margin: 0 0 14px; font-size: 20px; }
.share-email-providers { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.share-email-back { min-height: 44px; margin-top: 8px; }
.youtube-share-guide input, .poster-customization input, .poster-customization select {
  box-sizing: border-box;
  display: block;
  width: 100%;
  min-width: 0;
  min-height: 44px;
  margin-top: .5rem;
  padding: .5rem;
  border: 1px solid #d6cdc6;
  border-radius: .5rem;
  font: inherit;
}
.poster-customization label { display: block; margin: .75rem 0; font-size: 13px; }
.poster-customization { margin-bottom: .75rem; }
@media (max-width: 560px) {
  .song-share-dialog, .song-share-dialog.dialog-fallback[open] { top: auto; right: 0; bottom: 0; left: 0; margin: 0 auto; }
  .youtube-share-guide input, .poster-customization input, .poster-customization select { font-size: 16px; }
}
</style>

<style scoped>
.share-video-mode { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.share-video-mode button { border: 1px solid #cbd9ca; border-radius: 999px; padding: 6px 12px; background: #e8f1e5; color: #164b33; font: inherit; font-weight: 650; }
.share-video-mode button[aria-pressed="true"] { border-color: #117342; background: #117342; color: white; }
.international-share-channels .share-channel-selected .international-channel-icon { outline: 2px solid #117342; outline-offset: 3px; }
.international-share-channels > button:disabled { opacity: .55; cursor: wait; }
</style>
