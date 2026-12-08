<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { apiUrl, ApiError } from '../../shared/http/api-client'
import { getImageReviews, imageReviewStatus, type ImageReviewStatus } from '../../shared/http/image-reviews'
import ImageReviewNotice from '../../shared/media/ImageReviewNotice.vue'
import { showLoginDialog } from '../../shared/identity/login-dialog'
import { formatDate, t } from '../../shared/i18n'
import DistributionDraft from './DistributionDraft.vue'
import DistributionAgreement from './DistributionAgreement.vue'
import DistributionWechatQr from './DistributionWechatQr.vue'
import { embedsServiceAgreement } from './service-agreement'
import NavIcon from '../../shared/ui/NavIcon.vue'
import { overseasPlatforms } from './platforms'
import PlatformMark from './PlatformMark.vue'
import { readAccountRecordings, readAccountWorkRecordings } from './account-recordings'
import {
  copy as c, distributionPageApi, distributionBrowserPreview, distributionCheckout, distributionFile, distributionFormal, distributionSampleMedia,
  createOwnedPreviewOrder, detectDistributionAcceptance, distributionLocalAcceptance, distributionLocalBackend, distributionMediaUrl,
  checkoutMethodLabel, checkoutMoney, distributionPayment, distributionPaymentOptions, distributionCapture, distributionCloseCheckout,
  applicantGenderLabel, paymentLabel, platformLabel, progressLabel, releaseLink, reviewLabel,
  type Catalog, type CheckoutAttempt, type CheckoutMethod, type CheckoutOption, type CheckoutView, type Draft, type Offer, type Order, type Recording,
} from './api'
import { trustedCheckoutUrl } from '../identity/model/order-history'
import { artistProfileLink } from './artist-profiles'
import { releaseCountryLabel, releaseGenreLabel } from './application-fields'
import { releaseAiUses } from './ai-contributions'
import './distribution.css'

const route = useRoute()
const router = useRouter()
const fallbackCover = '/brand/share-default-cover.png'
const screen = computed(() => route.name === 'distribution-list' ? 'list' : route.name === 'distribution-detail' ? 'detail' : 'apply')
const formalOrderRoute = computed(() => distributionFormal && route.name === 'distribution-apply' && !!route.params.id)
const accountSelection = computed(() => !distributionLocalAcceptance.value && distributionLocalBackend && screen.value === 'apply'
  && !route.params.id && route.query.source !== 'preview')
const paymentChannelsAvailable = computed(() => distributionFormal || distributionLocalAcceptance.value)
const stageLabels = computed(() => [
  c('选择歌曲', 'Choose song'), c('选择平台', 'Choose platforms'), c('确认支付', 'Payment'),
  c('填写资料', 'Release details'), c('提交审核', 'Submit for review'),
])
const step = ref(0)
const heading = ref<HTMLElement>()
const catalog = ref<Catalog>()
const order = ref<Order>()
const coverReview = ref<ImageReviewStatus>()
const coverReviewRefresh = ref(0)
let coverReviewRequest = 0
let coverReviewTimer: number | undefined
const uploadingCover = ref(false)
const uploadProgress = ref<number>()
const coverUploadMessage = computed(() => !uploadingCover.value ? '' : uploadProgress.value === 100
  ? c('图片已传输，正在保存封面…', 'Image transferred. Saving artwork…')
  : c('正在上传封面', 'Uploading artwork') + (uploadProgress.value == null ? '…' : ` ${uploadProgress.value}%`))
const coverReviewMessage = computed(() => {
  if (coverReview.value === 'PROCESSING') return c('封面已保存，正在后台审核。你可以继续填写并提交资料。', 'Artwork saved and being checked. You can continue and submit your application.')
  if (coverReview.value === 'PENDING') return c('封面已保存，将由工作人员复核。你可以继续填写并提交资料。', 'Artwork saved for our team to review. You can continue and submit your application.')
  if (coverReview.value === 'REJECTED') return c('封面未通过审核，请更换图片或选择由运营准备封面。', 'Artwork did not pass review. Replace it or let our team prepare artwork.')
  return ''
})
const usesEmbeddedAgreement = computed(() => embedsServiceAgreement(
  order.value ? order.value.paymentTermsVersion : catalog.value?.paymentTermsVersion,
))
const draft = ref<Draft>()
const songs = ref<Recording[]>([])
const selected = ref<Recording>()
const previewAudio = ref<HTMLAudioElement>()
const previewPlaying = ref(false)
const durations = ref<Record<string, number>>({})
const platforms = ref<string[]>([])
const orders = ref<Order[]>([])
const page = ref(0)
const more = ref(false)
const search = ref('')
const termsAccepted = ref(false)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const feedback = ref('')
const accountLoginRequired = ref(false)
let loadSequence = 0
let lastRequest = { signature: '', key: '' }
let autoPayId = ''
let autoPayChoice: CheckoutOption | undefined
let paymentTimer: number | undefined
let paymentReadSequence = 0
const multichannel = ref(false)
const paymentOptions = ref<CheckoutOption[]>([])
const paymentAttempt = ref<CheckoutAttempt>()
const selectedPaymentMethod = ref<CheckoutMethod>()
const wechatQr = ref<{ orderId: string; attemptId?: string; image: string }>()
const paymentQuote = computed(() => paymentAttempt.value
  && ['CREATING', 'OPEN', 'CAPTURING', 'PAID'].includes(paymentAttempt.value.status) ? paymentAttempt.value : undefined)
const activeAttempt = computed(() => paymentQuote.value?.status !== 'PAID' ? paymentQuote.value : undefined)
const paymentMethod = computed({
  get: () => paymentQuote.value?.method ?? selectedPaymentMethod.value,
  set: (method: CheckoutMethod | undefined) => { if (!activeAttempt.value) selectedPaymentMethod.value = method },
})
watch(paymentMethod, () => { wechatQr.value = undefined; clearPaymentTimer() }, { flush: 'sync' })
const checkoutChoice = computed(() => paymentQuote.value ?? paymentOptions.value.find(item => item.method === paymentMethod.value))
const displayedPaymentOptions = computed(() => {
  const active = paymentQuote.value
  if (!active) return paymentOptions.value
  return paymentOptions.value.some(option => option.method === active.method)
    ? paymentOptions.value.map(option => option.method === active.method ? active : option)
    : [active, ...paymentOptions.value]
})
const confirmAmount = computed(() => checkoutChoice.value
  ? checkoutMoney(checkoutChoice.value.amountMinor, checkoutChoice.value.currency) : checkoutMoney(total.value, quoteCurrency.value))
const requestStorageKey = computed(() => 'qingfeng.distribution.pending-checkout'
  + (distributionLocalAcceptance.value ? '.acceptance' : distributionLocalBackend ? '.local-backend' : ''))

const intake = computed(() => screen.value === 'apply' && step.value < 2 && !formalOrderRoute.value)
const availableOffers = computed(() => catalog.value?.platforms ?? [])

const currentSong = computed(() => order.value?.recording ?? selected.value)
const selectedOffers = computed(() => order.value?.platforms ?? catalog.value?.platforms.filter(row => platforms.value.includes(row.id)) ?? [])
const quoteCurrency = computed(() => order.value?.currency ?? catalog.value?.currency ?? 'CNY')
const total = computed(() => order.value?.totalMinor ?? selectedOffers.value.reduce((sum, row) => sum + row.priceMinor, 0))
const selectionEstimate = computed(() => {
  const byCurrency = new Map<string, number>()
  for (const offer of selectedOffers.value) {
    const [minor, currency] = listedPrice(offer)
    byCurrency.set(currency, (byCurrency.get(currency) ?? 0) + minor)
  }
  return byCurrency.size ? [...byCurrency].map(([minorCurrency, minor]) => checkoutMoney(minor, minorCurrency)).join(' + ')
    : checkoutMoney(0, catalog.value?.platforms.some(offer => offer.usdPriceMinor != null) ? 'USD' : quoteCurrency.value)
})
const availableSongs = computed(() => songs.value.filter(song => song.title.toLocaleLowerCase().includes(search.value.trim().toLocaleLowerCase())))
const allPlatforms = computed(() => !!catalog.value?.platforms.length && platforms.value.length === catalog.value.platforms.length)
const readyPlatforms = computed(() => order.value?.platforms.filter(p => order.value?.review === 'APPROVED' && p.progress === 'LIVE' && !p.refunded).length ?? 0)
const editable = computed(() => order.value && (['PAID', 'SIMULATED_PAID'].includes(order.value.payment)
  || (order.value.payment === 'PARTIALLY_REFUNDED' && order.value.refundsAllocated))
  && ['DRAFT', 'NEEDS_CHANGES'].includes(order.value.review))
const title = computed(() => {
  if (screen.value === 'list') return c('我的发行', 'My releases')
  if (screen.value === 'detail') return c('发行详情', 'Release details')
  if (formalOrderRoute.value && !order.value) return c('发行订单', 'Release order')
  return [c('全球发行', 'Worldwide distribution'), c('全球发行', 'Worldwide distribution'),
    c('确认订单', 'Confirm order'), c('填写发行资料', 'Release application'), c('核对资料', 'Review application')][step.value]
})

function routeValue(value: unknown) { return typeof value === 'string' ? value : undefined }
function versionText(recording: Recording) {
  return recording.version == null ? c('录音版本', 'Recording version') : c('版本 ', 'Version ') + recording.version
}
function recordingMediaUrl(path: string) {
  return accountSelection.value ? apiUrl(path) : distributionMediaUrl(path)
}
function cover(recording: Recording, snapshot?: Order) {
  if (snapshot) return snapshot.cover ? distributionFile(snapshot, 'COVER') : fallbackCover
  const sample = distributionSampleMedia(recording, 'COVER')
  if (sample) return sample
  return recording.coverId
    ? recordingMediaUrl('app/works/' + encodeURIComponent(recording.workId) + '/covers/' + encodeURIComponent(recording.coverId))
    : fallbackCover
}
function recordingAudio(recording: Recording) {
  return distributionSampleMedia(recording, 'AUDIO')
    ?? recordingMediaUrl('app/works/' + encodeURIComponent(recording.workId) + '/audio/' + encodeURIComponent(recording.assetId))
}
function coverFallback(event: Event) {
  const image = event.target as HTMLImageElement
  if (!image.src.endsWith(fallbackCover)) image.src = fallbackCover
}
function applyRoute(id: string) { return { name: 'distribution-apply', params: { id } } }
function detailRoute(id: string) { return { name: 'distribution-detail', params: { id } } }
function message(cause: unknown) {
  return cause instanceof ApiError ? t(cause.message) : c('操作失败，请稍后重试。', 'Something went wrong. Try again.')
}
function assignOrder(value: Order) {
  if (value.payment !== 'PENDING' || wechatQr.value?.orderId !== value.id) wechatQr.value = undefined
  order.value = value
  draft.value = {
    ...value.draft, aiUses: releaseAiUses(value.draft.aiUses), applicantGender: value.draft.applicantGender ?? '',
    hasArtistProfiles: value.draft.hasArtistProfiles ?? null, artistProfileUrls: { ...value.draft.artistProfileUrls },
  }
}
function choosePaymentOptions(options: CheckoutOption[]) {
  paymentOptions.value = options
  if (!options.some(item => item.method === paymentMethod.value)) {
    const onlyOverseas = selectedOffers.value.length > 0 && selectedOffers.value.every(offer => overseasPlatforms.includes(offer.id))
    paymentMethod.value = (onlyOverseas ? options.find(item => item.currency === 'USD') : undefined)?.method ?? options[0]?.method
  }
}
function assignPayment(value: CheckoutView) {
  if (wechatQr.value && (wechatQr.value.attemptId !== value.attempt?.id ||
    (value.attempt && (value.attempt.method !== 'WECHAT_PAY' || value.attempt.status !== 'OPEN'))))
    wechatQr.value = undefined
  assignOrder(value.order)
  paymentAttempt.value = value.attempt ?? undefined
  choosePaymentOptions(value.options ?? [])
}
function paymentUnavailable() {
  return new ApiError(c('暂时无法读取付款信息，请刷新支付状态后重试。',
    'Payment information is unavailable. Refresh the payment status and try again.'), 503, 'DISTRIBUTION_PAYMENT_UNAVAILABLE')
}
function clearCheckoutChoice() {
  clearPaymentTimer()
  wechatQr.value = undefined
  paymentAttempt.value = undefined
  paymentOptions.value = []
  selectedPaymentMethod.value = undefined
  multichannel.value = distributionFormal
}
function assignPaymentRead(payment: CheckoutView | undefined, value: Order) {
  if (payment) { assignPayment(payment); return }
  assignOrder(value)
  if (distributionFormal && value.payment === 'PENDING') {
    clearCheckoutChoice()
    throw paymentUnavailable()
  }
}
function sameCheckoutChoice(actual: CheckoutOption, expected: CheckoutOption) {
  return actual.method === expected.method && actual.currency === expected.currency && actual.amountMinor === expected.amountMinor
    && !!actual.platformAmounts && !!expected.platformAmounts
    && Object.keys(actual.platformAmounts).length === Object.keys(expected.platformAmounts).length
    && Object.entries(expected.platformAmounts).every(([id, amount]) => actual.platformAmounts[id] === amount)
}
function validateCheckout(id: string, value: CheckoutView, expected?: CheckoutOption) {
  const legacyWechat = !value.attempt && expected?.method === 'WECHAT_PAY' && expected.currency === 'CNY'
    && value.order.currency === 'CNY' && expected.amountMinor === value.order.totalMinor
  if (value.order.id === id && (value.order.payment !== 'PENDING' || !distributionFormal
      || (expected && (value.attempt ? sameCheckoutChoice(value.attempt, expected) : legacyWechat)
        && (!value.wechatQrData || expected.method === 'WECHAT_PAY')))) return
  clearCheckoutChoice()
  throw new ApiError(c('返回的付款方式或金额与选择不一致，已停止付款跳转。请刷新支付状态核对。',
    'The checkout method or amount differs from your selection. Checkout stopped. Refresh the payment status to check it.'),
  409, 'DISTRIBUTION_CHECKOUT_MISMATCH')
}
async function readOrderPayment(id: string) {
  if (!paymentChannelsAvailable.value) return
  try { return await distributionPayment(id) }
  catch (cause) { if (!(cause instanceof ApiError) || cause.status !== 404) throw cause }
}
function confirmPlatforms() {
  return run(async current => {
    if (paymentChannelsAvailable.value) {
      const result = await distributionPaymentOptions(platforms.value)
      if (!current()) return
      multichannel.value = result.multichannel
      if (distributionFormal && !result.multichannel) { clearCheckoutChoice(); throw paymentUnavailable() }
      choosePaymentOptions(result.options)
    }
    advance(2)
  })
}
function listedPrice(offer: Offer): [number, 'CNY' | 'USD'] {
  if (quoteCurrency.value === 'CNY' && offer.usdPriceMinor != null)
    return [offer.usdPriceMinor, 'USD']
  return [offer.priceMinor, quoteCurrency.value]
}

function platformPrice(offer: Offer) {
  const option = checkoutChoice.value
  return option && option.platformAmounts[offer.id] != null
    ? checkoutMoney(option.platformAmounts[offer.id], option.currency) : checkoutMoney(offer.priceMinor, quoteCurrency.value)
}
async function focusHeading() { await nextTick(); heading.value?.focus() }
function advance(value: number) {
  clearPaymentTimer()
  previewAudio.value?.pause()
  step.value = value
  error.value = ''
  feedback.value = ''
  void focusHeading()
}
watch(selected, () => { previewAudio.value?.pause(); previewPlaying.value = false }, { flush: 'sync' })
function reloadDistributionIdentity() {
  if (!distributionLocalBackend && !formalOrderRoute.value && !(distributionFormal && screen.value === 'apply' && step.value === 2)) return
  void load()
}
onMounted(() => window.addEventListener('qingfeng:identity-changed', reloadDistributionIdentity))
onBeforeUnmount(() => {
  window.removeEventListener('qingfeng:identity-changed', reloadDistributionIdentity)
  clearPaymentTimer()
  clearCoverReviewTimer()
  ++loadSequence
  previewAudio.value?.pause()
})

function durationText(value?: number) {
  if (!value || !Number.isFinite(value)) return ''
  const seconds = Math.floor(value)
  return Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0')
}
async function preview(song: Recording) {
  if (selected.value?.assetId === song.assetId && previewPlaying.value) { previewAudio.value?.pause(); return }
  selected.value = song
  await nextTick()
  try { await previewAudio.value?.play() }
  catch {
    if (step.value === 0 && selected.value?.assetId === song.assetId)
      error.value = c('暂时无法试听这首歌。', 'This recording cannot be played right now.')
  }
}

async function load() {
  wechatQr.value = undefined
  clearPaymentTimer()
  clearCoverReviewTimer()
  uploadingCover.value = false
  const turn = ++loadSequence
  const mode = screen.value
  const id = routeValue(route.params.id)
  const work = routeValue(route.query.work)
  const asset = routeValue(route.query.asset)
  loading.value = true
  busy.value = false
  error.value = ''
  feedback.value = ''
  accountLoginRequired.value = false
  catalog.value = undefined
  page.value = 0
  more.value = false
  order.value = undefined
  if (mode === 'apply' && !id) step.value = 0
  draft.value = undefined
  selected.value = undefined
  platforms.value = []
  termsAccepted.value = false
  multichannel.value = false
  paymentOptions.value = []
  paymentAttempt.value = undefined
  paymentMethod.value = undefined
  songs.value = []
  orders.value = []
  search.value = ''
  try {
    await detectDistributionAcceptance()
    if (turn !== loadSequence) return
    if (mode === 'list') {
      const result = await distributionPageApi.value.list(0)
      if (turn !== loadSequence) return
      orders.value = result
      more.value = result.length === 20
      return
    }
    if (mode === 'detail' && id) {
      const payment = await readOrderPayment(id)
      const result = payment?.order ?? await distributionPageApi.value.get(id)
      if (turn === loadSequence) {
        assignPaymentRead(payment, result)
      }
      return
    }
    if (accountSelection.value) {
      step.value = 0
      const [result, pinned, available] = await Promise.all([
        readAccountRecordings(0),
        work ? readAccountWorkRecordings(work) : [],
        distributionPageApi.value.catalog().catch(() => undefined),
      ])
      if (turn !== loadSequence) return
      catalog.value = available
      songs.value = [
        ...pinned.map(song => result.recordings.find(item => item.assetId === song.assetId) ?? song),
        ...result.recordings.filter(song => !pinned.some(item => item.assetId === song.assetId)),
      ]
      more.value = result.hasMore
      selected.value = songs.value.find(song => song.workId === work && song.assetId === asset)
      if (work && asset && !selected.value)
        feedback.value = c('该录音版本不可用于发行，请选择其他版本。', 'That version is unavailable for distribution. Choose another recording.')
      return
    }
    const available = await distributionPageApi.value.catalog()
    if (turn !== loadSequence) return
    catalog.value = available
    if (id) {
      const autoCheckout = autoPayId === id
      const requestedChoice = autoCheckout ? autoPayChoice : undefined
      if (autoCheckout) { autoPayId = ''; autoPayChoice = undefined }
      const payment = await readOrderPayment(id)
      const result = payment?.order ?? await distributionPageApi.value.get(id)
      if (turn !== loadSequence) return
      multichannel.value = payment != null || distributionFormal
      if (result.payment === 'PENDING') step.value = 2
      assignPaymentRead(payment, result)
      if (result.payment === 'PENDING') {
        step.value = 2
        const current = () => turn === loadSequence
        if (autoCheckout) {
          await startPayment(id, current, requestedChoice)
        } else if (distributionFormal && route.query.checkout === 'paypal-return' && payment?.attempt?.method === 'PAYPAL'
          && payment.attempt.id === route.query.attempt && activeAttempt.value) {
          await finishCheckout(id, await distributionCapture(id, payment.attempt.id), current, payment.attempt)
        } else if (distributionFormal && route.query.checkout) {
          feedback.value = c('支付结果仍在核对，请刷新支付状态。', 'Payment is still being verified. Refresh the payment status.')
          if (route.query.checkout !== 'cancel') pollPayment(id, turn)
        }
      }
      else if (editable.value) step.value = 3
      else await router.replace(detailRoute(id))
      return
    }
    step.value = 0
    const [result, pinned] = await Promise.all([
      distributionPageApi.value.songs(0), work ? distributionPageApi.value.songs(0, work).catch(() => undefined) : undefined,
    ])
    if (turn !== loadSequence) return
    songs.value = [...(pinned?.recordings ?? []), ...result.recordings.filter(song => song.workId !== work || !pinned)]
    more.value = result.hasMore
    selected.value = songs.value.find(song => song.workId === work && song.assetId === asset)
    if (work && asset && !selected.value)
      feedback.value = c('该录音版本不可用于发行，请选择其他版本。', 'That version is unavailable for distribution. Choose another recording.')
  } catch (cause) {
    if (turn === loadSequence) {
      if (formalOrderRoute.value && cause instanceof ApiError && (cause.status === 401 || (catalog.value && cause.status === 404))) {
        error.value = c('无法打开此订单。请核对链接，并登录下单时使用的账号。', 'Unable to open this order. Check the link and sign in with the account that placed it.')
        accountLoginRequired.value = true
      } else if ((accountSelection.value || distributionLocalAcceptance.value) && mode === 'apply'
          && cause instanceof ApiError && cause.status === 401) accountLoginRequired.value = true
      else error.value = message(cause)
    }
  } finally {
    if (turn === loadSequence) loading.value = false
  }
}

watch(() => [route.name, route.params.id, route.query.work, route.query.asset, route.query.source], () => { void load() }, { immediate: true })
watch(() => order.value?.id, id => {
  clearCoverReviewTimer()
  coverReview.value = undefined
  if (id) void refreshCoverReview(id)
})

function clearCoverReviewTimer() {
  if (coverReviewTimer != null) window.clearTimeout(coverReviewTimer)
  coverReviewTimer = undefined
  ++coverReviewRequest
}
async function refreshCoverReview(id: string, remaining = 60) {
  if (distributionLocalAcceptance.value || distributionBrowserPreview.value) return
  clearCoverReviewTimer()
  coverReviewRefresh.value++
  const request = ++coverReviewRequest
  const reviews = await getImageReviews(id)
  if (request !== coverReviewRequest || order.value?.id !== id) return
  if (reviews) coverReview.value = reviews.find(item => item.kind === 'DISTRIBUTION_COVER')?.status
  if (remaining > 0 && coverReview.value === 'PROCESSING')
    coverReviewTimer = window.setTimeout(() => { void refreshCoverReview(id, remaining - 1) }, 2500)
}

async function run(action: (current: () => boolean) => Promise<void>) {
  if (busy.value || loading.value) return
  const turn = loadSequence
  const current = () => turn === loadSequence
  busy.value = true
  error.value = ''
  feedback.value = ''
  try { await action(current) }
  catch (cause) { if (current()) error.value = message(cause) }
  finally { if (current()) busy.value = false }
}

async function refreshPlatforms(current: () => boolean) {
  const available = await distributionPageApi.value.catalog()
  if (!current()) return
  catalog.value = available
  platforms.value = platforms.value.filter(id => available.platforms.some(offer => offer.id === id))
  termsAccepted.value = false
  advance(1)
}

function choosePlatforms() {
  if (!selected.value || busy.value) return
  return run(refreshPlatforms)
}

function loadMore() {
  return run(async current => {
    const next = page.value + 1
    if (screen.value === 'list') {
      const result = await distributionPageApi.value.list(next)
      if (!current()) return
      orders.value.push(...result.filter(item => !orders.value.some(order => order.id === item.id)))
      more.value = result.length === 20
    } else {
      const result = await (accountSelection.value ? readAccountRecordings(next) : distributionPageApi.value.songs(next))
      if (!current()) return
      songs.value.push(...result.recordings.filter(song => !songs.value.some(item => item.assetId === song.assetId)))
      more.value = result.hasMore
    }
    page.value = next
  })
}
function loadSamples() {
  return run(async current => {
    const result = await distributionPageApi.value.samples()
    if (!current()) return
    songs.value = result.recordings
    more.value = result.hasMore
  })
}
function createAndPay() {
  return run(async current => {
    if (!catalog.value || !selected.value || !platforms.value.length || !termsAccepted.value) return
    const choice = checkoutChoice.value
    if (multichannel.value && !choice) return
    const owned = accountSelection.value
    const song = selected.value
    const destinations = [...platforms.value]
    const terms = catalog.value.paymentTermsVersion
    const revision = catalog.value.revision ?? 0
    const signature = JSON.stringify([owned, song.workId, song.assetId, [...destinations].sort(), terms, revision])
    if (lastRequest.signature !== signature) {
      let key: string | undefined
      try {
        const stored = JSON.parse(sessionStorage.getItem(requestStorageKey.value) ?? 'null')
        if (stored?.signature === signature && /^[0-9a-f-]{36}$/.test(stored.key)) key = stored.key
      } catch { /* Checkout still works when browser storage is unavailable. */ }
      lastRequest = { signature, key: key ?? crypto.randomUUID() }
      try { sessionStorage.setItem(requestStorageKey.value, JSON.stringify(lastRequest)) } catch { /* Keep the in-page retry key. */ }
    }
    let result: Order | undefined
    try {
      result = owned
        ? await createOwnedPreviewOrder(song, destinations, lastRequest.key, terms, revision, current)
        : await distributionPageApi.value.create(song, destinations, lastRequest.key, terms, revision)
    } catch (cause) {
      if (!(cause instanceof ApiError) || cause.code !== 'DISTRIBUTION_CHANNEL_CONFLICT') throw cause
      if (!current()) return
      await refreshPlatforms(current)
      if (current()) feedback.value = c('发行渠道或价格已更新，请重新核对后确认。', 'Platforms or pricing have changed. Review the updated quote before continuing.')
      return
    }
    if (!result || !current()) return
    autoPayId = result.payment === 'PENDING' ? result.id : ''
    autoPayChoice = choice
    await router.replace(applyRoute(result.id))
    if (route.params.id === result.id) {
      lastRequest = { signature: '', key: '' }
      try { sessionStorage.removeItem(requestStorageKey.value) } catch { /* The order is now addressable directly. */ }
    }
  })
}
async function startPayment(id: string, current: () => boolean, choice = checkoutChoice.value) {
  clearPaymentTimer()
  if (paymentQuote.value?.status === 'PAID') throw paymentUnavailable()
  if (distributionFormal && (!multichannel.value || !choice)) throw paymentUnavailable()
  if (multichannel.value && !choice) return
  if (choice) {
    selectedPaymentMethod.value = choice.method
    const quoted = activeAttempt.value ?? paymentOptions.value.find(option => option.method === choice.method)
    if (!quoted || !sameCheckoutChoice(quoted, choice)) {
      throw new ApiError(c('付款方式或报价已变化，请核对当前付款信息后重新确认。',
        'The payment method or quote has changed. Check the current payment information and confirm again.'),
      409, 'DISTRIBUTION_CHECKOUT_CHANGED')
    }
  }
  let checkout: CheckoutView
  if (distributionFormal && activeAttempt.value?.status === 'CAPTURING' && activeAttempt.value.method === 'PAYPAL') {
    checkout = await distributionCapture(id, activeAttempt.value.id)
  } else {
    checkout = paymentChannelsAvailable.value
      ? await distributionCheckout(id, multichannel.value ? choice : undefined)
      : { order: await distributionPageApi.value.pay(id), checkoutUrl: null }
  }
  if (!current()) return
  validateCheckout(id, checkout, choice)
  if (distributionFormal && checkout.order.payment === 'PENDING' && checkout.captureReady && checkout.attempt?.method === 'PAYPAL')
    checkout = await distributionCapture(id, checkout.attempt.id)
  await finishCheckout(id, checkout, current, choice)
  if (current() && distributionLocalAcceptance.value && checkout.order.payment === 'PAID')
    feedback.value = c('模拟支付回调已验证。请继续填写发行资料。', 'The simulated payment callback was verified. Continue with your release details.')
}

async function finishCheckout(id: string, checkout: CheckoutView, current: () => boolean, choice?: CheckoutOption) {
  if (!current()) return
  validateCheckout(id, checkout, choice)
  const method = choice?.method
  wechatQr.value = undefined
  if (multichannel.value) assignPayment(checkout)
  else assignOrder(checkout.order)
  if (distributionFormal && checkout.order.payment === 'PENDING' && (!method || method === 'WECHAT_PAY')
      && (!checkout.attempt || (checkout.attempt.method === 'WECHAT_PAY' && checkout.attempt.status === 'OPEN'))
      && typeof checkout.wechatQrData === 'string' && checkout.wechatQrData.trim() && checkout.wechatQrData.length <= 2048) {
    const { default: QRCode } = await import('qrcode')
    const image = await QRCode.toDataURL(checkout.wechatQrData, { width: 288, margin: 4, errorCorrectionLevel: 'M' })
    if (!current()) return
    wechatQr.value = { orderId: id, attemptId: checkout.attempt?.id, image }
    feedback.value = ''
    pollPayment(id, loadSequence)
  } else if (distributionFormal && checkout.order.payment === 'PENDING' && checkout.checkoutUrl
      && (!checkout.attempt || checkout.attempt.status === 'OPEN')) {
    window.location.assign(trustedCheckoutUrl(checkout.checkoutUrl, method === 'PAYPAL' ? 'paypal' : 'stripe'))
  } else if (editable.value) {
    advance(3)
  } else if (checkout.order.payment === 'PENDING') {
    feedback.value = c('支付结果仍在核对，请刷新支付状态。', 'Payment is still being verified. Refresh the payment status.')
    if (distributionFormal) pollPayment(id, loadSequence)
  } else {
    await router.replace(detailRoute(id))
  }
}

function clearPaymentTimer() {
  ++paymentReadSequence
  if (paymentTimer != null) window.clearTimeout(paymentTimer)
  paymentTimer = undefined
}

function pollPayment(id: string, turn: number, remaining = 6) {
  clearPaymentTimer()
  const request = paymentReadSequence
  if (remaining <= 0) return
  paymentTimer = window.setTimeout(async () => {
    if (turn !== loadSequence || step.value !== 2 || request !== paymentReadSequence) return
    if (!busy.value) {
      try {
        const payment = await readOrderPayment(id)
        const updated = payment?.order ?? await distributionPageApi.value.get(id)
        if (turn !== loadSequence || step.value !== 2 || busy.value || request !== paymentReadSequence) return
        assignPaymentRead(payment, updated)
        if (editable.value) { advance(3); return }
        if (updated.payment !== 'PENDING') { await router.replace(detailRoute(id)); return }
      } catch (cause) {
        const unavailable = cause instanceof ApiError && cause.code === 'DISTRIBUTION_PAYMENT_UNAVAILABLE'
        if (turn === loadSequence && step.value === 2 && (request === paymentReadSequence || unavailable)) {
          clearCheckoutChoice()
          error.value = message(cause)
        }
      }
    }
    if (turn === loadSequence && step.value === 2 && request === paymentReadSequence) pollPayment(id, turn, remaining - 1)
  }, 5000)
}

function payOrder() {
  return run(current => order.value ? startPayment(order.value.id, current) : Promise.resolve())
}

function refreshPayment() {
  return run(async current => {
    if (!order.value) return
    clearPaymentTimer()
    try {
      const payment = await readOrderPayment(order.value.id)
      const result = payment?.order ?? await distributionPageApi.value.get(order.value.id)
      if (!current()) return
      assignPaymentRead(payment, result)
      if (editable.value) advance(3)
      else if (result.payment !== 'PENDING') await router.replace(detailRoute(result.id))
      else {
        feedback.value = c('暂未收到支付确认。', 'Payment confirmation has not arrived yet.')
        if (distributionFormal && paymentQuote.value) pollPayment(result.id, loadSequence)
      }
    } catch (cause) {
      if (current()) clearCheckoutChoice()
      throw cause
    }
  })
}
function closeCheckout() {
  return run(async current => {
    if (!order.value || !activeAttempt.value) return
    clearPaymentTimer()
    const result = await distributionCloseCheckout(order.value.id, activeAttempt.value.id)
    if (!current()) return
    assignPayment(result)
    if (editable.value) advance(3)
    else if (activeAttempt.value) {
      feedback.value = c('上一笔付款仍在核对。', 'The previous payment is still being verified.')
      if (distributionFormal) pollPayment(result.order.id, loadSequence)
    }
  })
}
function cancel() {
  return run(async current => {
    if (!order.value) { await router.push({ name: 'distribution-list' }); return }
    if (paymentChannelsAvailable.value) { await router.push(detailRoute(order.value.id)); return }
    const result = await distributionPageApi.value.cancel(order.value.id)
    if (current()) await router.replace(detailRoute(result.id))
  })
}
function cancelRelease(item: Order) {
  if (busy.value || item.payment !== 'PENDING' || !window.confirm(c(
    '确定取消这笔发行申请吗？取消后需要重新创建订单。',
    'Cancel this release application? You will need to create a new order.',
  ))) return
  return run(async current => {
    const result = await distributionPageApi.value.cancel(item.id)
    if (!current()) return
    orders.value = orders.value.map(row => row.id === result.id ? result : row)
    feedback.value = result.payment === 'CANCELLED'
      ? c('发行申请已取消。', 'Release application canceled.')
      : c('付款状态已变化，列表已更新。', 'The payment status changed. The list has been updated.')
  })
}
function save(next: boolean) {
  return run(async current => {
    if (!order.value || !draft.value) return
    const saved = await distributionPageApi.value.save(order.value.id, order.value.revision, draft.value)
    if (!current()) return
    assignOrder(saved)
    if (next) advance(4)
    else feedback.value = c('草稿已保存，可从「我的发行」继续。', 'Draft saved. Continue from My releases.')
  })
}
function upload(kind: 'COVER' | 'EVIDENCE', file: File, crop?: import('./cover-crop').CoverCrop) {
  return run(async current => {
    if (!order.value) return
    if (kind === 'COVER') { clearCoverReviewTimer(); uploadingCover.value = true; uploadProgress.value = 0 }
    try {
      const updated = await distributionPageApi.value.upload(order.value.id, order.value.revision, kind, file, crop,
        kind === 'COVER' ? percent => { if (current()) uploadProgress.value = percent } : undefined)
      if (!current()) return
      order.value = updated
      if (kind === 'COVER') {
        coverReview.value = distributionLocalAcceptance.value || distributionBrowserPreview.value ? undefined : 'PROCESSING'
        void refreshCoverReview(updated.id)
      }
      feedback.value = c('文件已上传。', 'File uploaded.')
    } catch (cause) {
      if (kind === 'COVER' && current() && cause instanceof ApiError
          && ([0, 408].includes(cause.status) || cause.code === 'DISTRIBUTION_CONFLICT')) {
        // The upload may have committed even when its response was lost. Keep unsaved form fields while refreshing the revision.
        const id = order.value.id
        const reconciled = await distributionPageApi.value.get(id).catch(() => undefined)
        if (current() && reconciled) { order.value = reconciled; void refreshCoverReview(id) }
      }
      const status = kind === 'COVER' ? imageReviewStatus(cause) : undefined
      if (!status) throw cause
      if (current()) coverReview.value = status
    } finally {
      if (current()) uploadingCover.value = false
    }
  })
}
function refreshArtwork() {
  return run(async current => {
    if (!order.value) return
    const id = order.value.id
    await refreshCoverReview(id)
    const updated = await distributionPageApi.value.get(id)
    if (current()) order.value = updated
  })
}
function submit() {
  return run(async current => {
    if (!order.value) return
    try {
      const result = await distributionPageApi.value.submit(order.value.id, order.value.revision)
      if (current()) await router.replace(detailRoute(result.id))
    } catch (cause) {
      const status = imageReviewStatus(cause)
      if (!status) throw cause
      if (current()) { coverReview.value = status; error.value = message(cause) }
    }
  })
}
const reviewArtistProfiles = computed(() => {
  const application = order.value
  if (!application?.draft.hasArtistProfiles) return []
  return application.platforms.flatMap(({ id }) => {
    const link = artistProfileLink(application.draft.artistProfileUrls?.[id])
    return link ? [{ id, link }] : []
  })
})
const reviewFields = computed(() => {
  const d = order.value?.draft
  if (!d) return []
  const option = (key: string, values: Record<string, string>) => values[key] ?? key
  return [
    [c('发行歌名', 'Release title'), d.title],
    [c('个人艺人名称', 'Artist name'), d.artist],
    [c('歌词语言', 'Lyrics language'), option(d.language, { zh: c('中文', 'Chinese'), en: c('英文', 'English'), instrumental: c('纯音乐', 'Instrumental'), other: c('其他 / 多语言', 'Other / multilingual') })],
    [c('曲风', 'Genre'), releaseGenreLabel(d.genre)],
    [c('作词署名', 'Lyricist'), d.lyricist], [c('作曲署名', 'Composer'), d.composer],
    [c('是否已有平台艺人主页', 'Existing artist profiles'), d.hasArtistProfiles === true ? c('是', 'Yes')
      : d.hasArtistProfiles === false ? c('否', 'No') : ''],
    [c('申请人真实姓名', 'Applicant’s legal name'), d.applicant], [c('性别', 'Gender'), applicantGenderLabel(d.applicantGender)],
    [c('联系邮箱', 'Contact email'), d.email], [c('国家或地区', 'Country or region'), releaseCountryLabel(d.country)],
    [c('录音权利人', 'Recording rights holder'), d.recordingOwner], [c('词曲权利人', 'Composition rights holder'), d.compositionOwner],
    [c('权利来源', 'Rights source'), option(d.rights, { owned: c('自有 / 满足发行授权', 'Owned or cleared'), licensed: c('第三方授权', 'Third-party license'), cover: c('翻唱或改编', 'Cover or adaptation') })],
    [c('封面权利来源', 'Artwork rights'), option(d.coverRights, { owned: c('自有或无需单独授权', 'Owned or separately cleared'),
      licensed: c('第三方授权', 'Third-party license'), operator: c('由运营准备封面', 'Artwork prepared by our team') })],
    [c('AI 参与', 'AI contributions'), d.aiUses.map(key => option(key, { writing: c('词曲', 'Writing'), voice: c('人声', 'Vocals'), production: c('制作', 'Production'), artwork: c('封面', 'Artwork') })).join(' / ')],
  ]
})
function eventName(type: string) {
  if (type === 'CREATED') return c('订单已创建', 'Order created')
  if (type === 'SIMULATED_PAID') return c('模拟支付已确认', 'Simulated payment confirmed')
  if (type === 'REFUND_ALLOCATION_UPDATED') return c('渠道退款已核对', 'Channel refund verified')
  if (['PAID', 'FAILED', 'EXPIRED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'CANCELLED', 'PAYMENT_REVIEW', 'FUNDS_LOST'].includes(type)) return paymentLabel(type as Order['payment'])
  if (type === 'COVER_CONFIRMED') return c('发行封面已确认', 'Release artwork confirmed')
  if (type === 'SUBMITTED') return c('已提交发行申请', 'Application submitted')
  return c('进度已更新', 'Progress updated')
}
</script>

<template>
  <div class="distribution-page" :class="{ 'distribution-intake': intake, 'distribution-platform-step': intake && step === 1 }">
    <nav v-if="!intake" class="distribution-nav" :aria-label="c('发行导航', 'Distribution navigation')">
      <RouterLink :to="{ name: 'distribution' }" :aria-current="screen === 'apply' ? 'page' : undefined">{{ c('全球发行', 'Worldwide distribution') }}</RouterLink>
      <RouterLink :to="{ name: 'distribution-list' }" :aria-current="screen !== 'apply' ? 'page' : undefined">{{ c('我的发行', 'My releases') }}</RouterLink>
    </nav>
    <RouterLink v-if="screen === 'detail'" class="distribution-back" :to="{ name: 'distribution-list' }">‹ {{ c('我的发行', 'My releases') }}</RouterLink>
    <header class="distribution-heading">
      <div>
        <h1 ref="heading" tabindex="-1">{{ title }}</h1>
        <p v-if="intake">{{ c('让世界听见你的音乐', 'Let the world hear your music') }}</p>
      </div>
      <RouterLink v-if="intake" class="distribution-button distribution-my-releases" :to="{ name: 'distribution-list' }">
        {{ c('我的发行', 'My releases') }} <span aria-hidden="true">↗</span>
      </RouterLink>
    </header>
    <p v-if="distributionLocalAcceptance" class="distribution-subtitle">
      {{ c('本机发行验收。付款是模拟的，订单和审核申请会在后端重启后清空。', 'Local release acceptance. Payments are simulated. Orders and applications are cleared when the backend restarts.') }}
    </p>
    <p v-else-if="!intake && distributionBrowserPreview" class="distribution-subtitle">
      {{ c('本地模拟。请使用示例歌曲和资料，测试订单仅保存在当前浏览器。', 'Local simulation. Use sample recordings and details. Test orders stay in this browser.') }}
    </p>
    <p v-else-if="!intake && distributionLocalBackend" class="distribution-subtitle">
      {{ c('本地联调。支付为模拟，申请保存在隔离库，可在运营后台审核。', 'Local testing uses simulated payment. Applications are stored separately for operations review.') }}
    </p>
    <p v-if="screen === 'apply' && step === 3" class="distribution-subtitle">{{ c('所选平台共用这份发行资料。', 'The selected platforms share this application.') }}</p>
    <p v-if="loading" role="status">{{ c('正在读取发行信息…', 'Loading release information…') }}</p>
    <div v-if="error" class="distribution-error" role="alert">
      {{ error }}
      <button v-if="formalOrderRoute && accountLoginRequired" class="distribution-button" type="button" @click="showLoginDialog()">{{ c('登录', 'Sign in') }}</button>
      <button v-if="!loading && (!currentSong || order)" class="distribution-button" type="button" @click="load">{{ c('重新读取', 'Reload') }}</button>
    </div>
    <p v-if="feedback" class="distribution-feedback" role="status">{{ feedback }}</p>

    <template v-if="!loading && screen === 'apply' && (!formalOrderRoute || order) && (catalog || accountSelection || accountLoginRequired)">
      <ol class="distribution-steps" :aria-label="c('申请进度', 'Application steps')">
        <li v-for="(label, index) in stageLabels" :key="index" :aria-current="step === index ? 'step' : undefined" :class="{ done: step > index }">
          <span aria-hidden="true">{{ step > index ? '✓' : index + 1 }}</span>{{ label }}
        </li>
      </ol>
      <div class="distribution-grid">
        <section v-if="step === 0" class="distribution-panel distribution-song-panel">
          <h2>{{ c('选择发行歌曲', 'Choose a recording') }}</h2>
          <nav v-if="distributionLocalBackend" class="distribution-nav" :aria-label="c('录音来源', 'Recording source')">
            <RouterLink :to="{ name: 'distribution' }" :aria-current="accountSelection ? 'page' : undefined">{{ c('我的作品', 'My recordings') }}</RouterLink>
            <RouterLink :to="{ name: 'distribution', query: { source: 'preview' } }" :aria-current="!accountSelection ? 'page' : undefined">{{ c('联调歌曲', 'Test recordings') }}</RouterLink>
          </nav>
          <div class="distribution-search">
            <input v-model="search" class="distribution-input" type="search"
              :placeholder="c('搜索歌曲名称', 'Search song titles')" :aria-label="c('搜索歌曲名称', 'Search song titles')">
            <NavIcon name="search"/>
          </div>
          <div v-if="availableSongs.length" class="distribution-tracks" role="group" :aria-label="c('录音版本', 'Recording versions')">
            <div class="distribution-track-columns" aria-hidden="true">
              <span>{{ c('作品', 'Recording') }}</span><span>{{ c('版本', 'Version') }}</span><span>{{ c('时长', 'Length') }}</span>
            </div>
            <div v-for="song in availableSongs" :key="song.assetId" class="distribution-track">
              <label>
                <input v-model="selected" type="radio" name="distribution-recording" :value="song">
                <img :src="cover(song)" alt="" @error="coverFallback">
                <strong>{{ song.title }}</strong>
                <small>{{ versionText(song) }}</small>
              </label>
              <span class="distribution-duration">{{ durationText(durations[song.assetId]) || '—' }}</span>
              <button type="button" class="distribution-play"
                :aria-label="(selected?.assetId === song.assetId && previewPlaying ? c('暂停 ', 'Pause ') : c('试听 ', 'Preview ')) + song.title"
                @click="preview(song)">{{ selected?.assetId === song.assetId && previewPlaying ? 'Ⅱ' : '▶' }}</button>
            </div>
          </div>
          <p v-else-if="accountLoginRequired" class="distribution-subtitle">{{ c('请先登录，再查看你的录音。', 'Sign in to view your recordings.') }}</p>
          <p v-else-if="!error" class="distribution-subtitle">{{ (accountSelection || distributionLocalAcceptance) && !songs.length && !more
            ? c('暂无已生成、可用于发行的录音。', 'You have no generated recordings eligible for distribution.')
            : c('当前没有匹配的录音版本。', 'No recordings match this view.') }}</p>
          <button v-if="more" type="button" class="distribution-button" :disabled="busy" @click="loadMore">{{ c('加载更多歌曲', 'Load more songs') }}</button>
          <div v-if="!songs.length && !more" class="distribution-actions">
            <RouterLink class="distribution-button" :to="{ name: 'works' }">{{ c('返回我的音乐', 'Back to My music') }}</RouterLink>
            <button v-if="accountLoginRequired" type="button" class="distribution-button" @click="showLoginDialog()">{{ c('登录', 'Sign in') }}</button>
            <button v-else-if="!distributionFormal && !accountSelection && !distributionLocalAcceptance" type="button" class="distribution-button" :disabled="busy" @click="loadSamples">{{ c('载入预览歌曲', 'Load preview songs') }}</button>
          </div>
        </section>
        <section v-else-if="step === 1 && catalog" class="distribution-panel distribution-platform-panel">
          <div class="distribution-row">
            <h2>{{ c('选择发行平台', 'Choose distribution platforms') }}</h2>
            <label v-if="catalog.platforms.length" class="distribution-check"><input type="checkbox" :checked="allPlatforms"
              :indeterminate="platforms.length > 0 && !allPlatforms"
              @change="platforms = allPlatforms ? [] : catalog.platforms.map(row => row.id)">{{ c('全选', 'Select all') }}</label>
          </div>
          <p v-if="catalog.currency === 'USD' && !distributionFormal" class="distribution-subtitle">
            {{ c('隔离测试。这里的订单使用美元模拟支付。', 'Isolated test. Orders here use simulated USD payments.') }}
          </p>
          <p v-if="!catalog.platforms.length" class="distribution-subtitle" role="status">
            {{ c('目前没有开放的发行渠道。已有订单仍可在「我的发行」查看。', 'No distribution platforms are currently available. Existing orders are still in My releases.') }}
          </p>
          <div class="distribution-platforms">
            <label v-for="row in availableOffers" :key="row.id" class="distribution-platform">
              <PlatformMark :id="row.id"/>
              <span><strong>{{ platformLabel(row.id) }}</strong><small>{{ checkoutMoney(...listedPrice(row)) }}</small></span>
              <input v-model="platforms" type="checkbox" :value="row.id">
            </label>
          </div>
          <button type="button" class="distribution-back-to-songs" @click="advance(0)">
            <NavIcon name="arrow"/> {{ c('返回选曲', 'Back to songs') }}
          </button>
        </section>
        <section v-else-if="step === 2 && currentSong" class="distribution-panel">
          <div class="distribution-recording">
            <img :src="cover(currentSong, order)" alt="" @error="coverFallback">
            <div><h2>{{ currentSong.title }}</h2><p class="distribution-subtitle">{{ versionText(currentSong) }}</p></div>
          </div>
          <div class="distribution-row distribution-divider">
            <h2>{{ c('发行明细', 'Distribution summary') }}</h2>
            <button v-if="!order" class="distribution-link" type="button" @click="choosePlatforms">{{ c('修改平台', 'Edit platforms') }}</button>
          </div>
          <ul class="distribution-lines">
            <li v-for="row in selectedOffers" :key="row.id"><PlatformMark :id="row.id"/><strong>{{ platformLabel(row.id) }}</strong><span>{{ platformPrice(row) }}</span></li>
          </ul>
        </section>
        <DistributionDraft v-else-if="step === 3 && order && draft && catalog" v-model="draft" :order="order" :authorization-version="catalog.authorizationVersion"
          :authorization-url="catalog.authorizationUrl" :busy="busy" :cover-review-message="coverReviewMessage" :cover-upload-message="coverUploadMessage" :upload-progress="uploadProgress"
          :cover-pending="coverReview === 'PENDING' || coverReview === 'PROCESSING'" @refresh-cover="refreshArtwork" @save="save(false)" @review="save(true)" @upload="upload"/>
        <section v-else-if="step === 4 && order" class="distribution-panel">
          <h2>{{ c('提交前核对', 'Check before submitting') }}</h2>
          <dl class="distribution-review">
            <div v-for="[label, value] in reviewFields" :key="label"><dt>{{ label }}</dt><dd>{{ value || '—' }}</dd></div>
            <div v-for="profile in reviewArtistProfiles" :key="profile.id">
              <dt>{{ platformLabel(profile.id) }} {{ c('艺人主页', 'artist profile') }}</dt>
              <dd><a :href="profile.link" target="_blank" rel="noopener noreferrer">{{ profile.link }}</a></dd>
            </div>
            <div><dt>{{ c('授权证明', 'Proof of rights') }}</dt><dd><a v-if="order.evidence" :href="distributionFile(order, 'EVIDENCE')">{{ order.evidence.name }}</a><template v-else>—</template></dd></div>
            <div><dt>{{ c('发行授权声明', 'Authorization statement') }}</dt><dd>{{ c('已确认', 'Accepted') }}</dd></div>
          </dl>
          <div class="distribution-actions">
            <button type="button" class="distribution-button" :disabled="busy" @click="advance(3)">{{ c('返回修改', 'Edit details') }}</button>
            <button v-if="(coverReview === 'PENDING' || coverReview === 'PROCESSING') && order.draft.coverRights !== 'operator'" type="button" class="distribution-button" :disabled="busy" @click="refreshArtwork">{{ c('刷新审核状态', 'Refresh review status') }}</button>
            <button type="button" class="distribution-button primary" :disabled="busy || (coverReview === 'REJECTED' && order.draft.coverRights !== 'operator')" @click="submit">{{ c('提交人工审核', 'Submit for review') }}</button>
          </div>
        </section>

        <ImageReviewNotice v-if="order && (step === 3 || step === 4) && order.draft.coverRights !== 'operator' && !distributionLocalAcceptance && !distributionBrowserPreview"
          kind="DISTRIBUTION_COVER" :target="order.id" :refresh-key="coverReviewRefresh" :fallback-status="coverReview" @changed="coverReview = $event.status" />

        <aside v-if="step === 2 && currentSong" class="distribution-panel distribution-summary">
          <h2>{{ c('支付确认', 'Payment confirmation') }}</h2>
          <p class="distribution-subtitle">{{ c('共 {n} 个平台', '{n} platforms').replace('{n}', String(selectedOffers.length)) }}</p>
          <fieldset v-if="multichannel && displayedPaymentOptions.length" class="distribution-payment-options" :disabled="busy || !!paymentQuote">
            <legend>{{ c('付款方式', 'Payment method') }}</legend>
            <label v-for="option in displayedPaymentOptions" :key="option.method">
              <input v-model="paymentMethod" type="radio" name="distribution-pay-method" :value="option.method">
              <span>{{ checkoutMethodLabel(option.method) }}</span>
              <strong>{{ checkoutMoney(option.amountMinor, option.currency) }}</strong>
            </label>
          </fieldset>
          <p v-if="multichannel && !paymentOptions.length && !activeAttempt" class="distribution-subtitle" role="status">
            {{ c('所选平台暂无可用支付方式。', 'Payment is unavailable for the selected platforms.') }}
          </p>
          <p v-if="activeAttempt" class="distribution-subtitle">
            {{ checkoutMethodLabel(activeAttempt.method) }} · {{ c('当前付款方式', 'Current payment method') }}
          </p>
          <p v-if="distributionFormal && checkoutChoice?.method === 'APPLE_PAY'" class="distribution-subtitle">
            {{ c('Apple Pay 在兼容设备显示，也可在收银台使用银行卡。', 'Apple Pay appears on supported devices. You can also pay by card.') }}
          </p>
          <div class="distribution-row distribution-price"><span>{{ c('应付金额', 'Amount due') }}</span>
            <strong>{{ multichannel && !checkoutChoice ? '—' : confirmAmount }}</strong></div>
          <label v-if="!order" class="distribution-check"><input v-model="termsAccepted" type="checkbox">{{ usesEmbeddedAgreement
            ? c('我已阅读并同意《音乐作品发行服务协议》', 'I have read and agree to the Music Distribution Service Agreement')
            : c('我已阅读发行服务及退款说明', 'I have read the service and refund information') }}</label>
          <DistributionAgreement v-if="usesEmbeddedAgreement" :order="order" />
          <a v-else-if="catalog?.paymentTermsUrl" class="distribution-link" :href="catalog.paymentTermsUrl" target="_blank" rel="noopener noreferrer">
            {{ c('查看发行服务及退款说明', 'Read the service and refund information') }}
          </a>
          <details v-else><summary>{{ c('发行服务及退款说明（测试）', 'Service and refund information (preview)') }}</summary>
            <p>{{ c('模拟支付不会扣款或产生退款。此申请仅用于测试。', 'Simulated payment does not charge you or issue refunds. This application is for testing only.') }}</p>
          </details>
          <DistributionWechatQr v-if="wechatQr" :key="wechatQr.attemptId ?? wechatQr.orderId" :order-id="wechatQr.orderId" :image="wechatQr.image" />
          <button v-else type="button" class="distribution-button primary full" :disabled="busy || paymentQuote?.status === 'PAID' || (!order && !termsAccepted) || (multichannel && !checkoutChoice)"
            @click="order ? payOrder() : createAndPay()">
            <template v-if="busy">{{ c('正在处理订单…', 'Processing order…') }}</template>
            <template v-else-if="paymentQuote?.status === 'PAID'">{{ c('正在核对已收到的付款…', 'Verifying the payment received…') }}</template>
            <template v-else-if="multichannel && !checkoutChoice">{{ c('支付暂不可用', 'Payment unavailable') }}</template>
            <template v-else>
              {{ distributionFormal
                ? checkoutChoice ? checkoutMethodLabel(checkoutChoice.method) : c('微信支付', 'WeChat Pay')
                : distributionLocalAcceptance ? c('模拟支付并验证回调', 'Simulate payment and verify callback')
                : c('模拟支付', 'Simulate payment') }} {{ confirmAmount }}
            </template>
          </button>
          <button v-if="activeAttempt?.status === 'OPEN'" type="button" class="distribution-button full" :disabled="busy"
            @click="closeCheckout">{{ c('关闭当前付款并更换方式', 'Close current checkout to change method') }}</button>
          <button v-if="distributionFormal && order" type="button" class="distribution-button full" :disabled="busy" @click="refreshPayment">{{ c('刷新支付状态', 'Refresh payment status') }}</button>
          <button type="button" class="distribution-button full" :disabled="busy" @click="cancel">{{ paymentChannelsAvailable ? c('返回订单', 'Back to order') : c('取消支付', 'Cancel payment') }}</button>
        </aside>
        <aside v-else class="distribution-panel distribution-summary" :class="{ 'distribution-intake-summary': intake }">
          <template v-if="step === 0">
            <h2>{{ c('已选作品', 'Selected recording') }}</h2>
            <template v-if="currentSong">
              <div class="distribution-recording">
                <img :src="cover(currentSong)" alt="" @error="coverFallback">
                <div><h3>{{ currentSong.title }}</h3><p>{{ versionText(currentSong) }}</p></div>
              </div>
              <audio ref="previewAudio" :key="currentSong.assetId" :src="recordingAudio(currentSong)" controls controlslist="nodownload" preload="metadata"
                :aria-label="c('试听所选录音', 'Preview selected recording')"
                @loadedmetadata="durations[currentSong.assetId] = ($event.target as HTMLAudioElement).duration"
                @play="previewPlaying = true" @pause="previewPlaying = false" @ended="previewPlaying = false"></audio>
            </template>
            <p v-else class="distribution-subtitle">{{ c('选择录音后可在这里试听。', 'Select a recording to preview it here.') }}</p>
            <button type="button" class="distribution-button primary full" :disabled="!selected || busy" @click="choosePlatforms">
              {{ busy ? c('正在读取…', 'Loading…') : c('下一步：选择平台', 'Continue to platforms') }} <NavIcon name="arrow"/>
            </button>
          </template>
          <template v-else-if="step === 1 && currentSong">
            <h2>{{ c('订单摘要', 'Order summary') }}</h2>
            <img class="distribution-artwork" :src="cover(currentSong)" alt="" @error="coverFallback">
            <h3>{{ currentSong.title }}</h3>
            <p>{{ versionText(currentSong) }}</p>
            <div class="distribution-divider">
              <strong>{{ c('已选 {n} 个平台', '{n} platforms selected').replace('{n}', String(selectedOffers.length)) }}</strong>
              <p class="distribution-selected-platforms">{{ selectedOffers.map(row => platformLabel(row.id)).join(' · ') || '—' }}</p>
            </div>
            <div class="distribution-row distribution-divider">
              <span>{{ c('预计合计', 'Estimated total') }}</span><strong class="distribution-total">{{ selectionEstimate }}</strong>
            </div>
            <button type="button" class="distribution-button primary full" :disabled="!platforms.length || busy" @click="confirmPlatforms">
              {{ c('确认订单', 'Confirm order') }} <NavIcon name="arrow"/>
            </button>
          </template>
          <template v-else-if="currentSong">
            <img class="distribution-artwork" :src="cover(currentSong, order)" alt="" @error="coverFallback">
            <p class="distribution-subtitle">{{ c('已选歌曲', 'Selected recording') }}</p>
            <h2>{{ currentSong.title }}</h2>
            <p class="distribution-subtitle">{{ versionText(currentSong) }}</p>

            <div class="distribution-divider">
              <div class="distribution-row"><strong>{{ c('发行平台', 'Platforms') }}</strong><strong>{{ selectedOffers.length }}</strong></div>
              <p class="distribution-subtitle">{{ selectedOffers.map(row => platformLabel(row.id)).join(' · ') || '—' }}</p>
            </div>
            <div class="distribution-row distribution-divider">
              <span>{{ order ? paymentLabel(order.payment) : c('预计合计', 'Estimated total') }}</span><strong class="distribution-total">{{ confirmAmount }}</strong>
            </div>
          </template>
        </aside>
      </div>
      <div v-if="step === 0 && availableOffers.length" class="distribution-supported">
        <strong>{{ c('支持平台', 'Supported platforms') }}</strong>
        <ul>
          <li v-for="offer in availableOffers" :key="offer.id">
            <PlatformMark :id="offer.id"/> {{ platformLabel(offer.id) }}
          </li>
        </ul>
      </div>
      <section v-if="step === 1" class="distribution-benefits" :aria-label="c('发行后你将获得', 'What you get with distribution')">
        <div>
          <NavIcon name="layers"/>
          <div><strong>{{ c('多平台上架', 'Release on multiple platforms') }}</strong>
            <p>{{ c('发行到你选择的音乐平台', 'Release to the platforms you choose') }}</p></div>
        </div>
        <div>
          <NavIcon name="calendar"/>
          <div><strong>{{ c('预计 10–15 天上线', 'Estimated 10–15 days to go live') }}</strong>
            <p>{{ c('完成提交后，预计 10–15 天在各平台上线', 'Allow about 10–15 days after submitting your release') }}</p></div>
        </div>
        <div>
          <NavIcon name="checklist"/>
          <div><strong>{{ c('发行进度可查', 'Track your release') }}</strong>
            <p>{{ c('在我的发行中查看平台审核与上线状态', 'Check platform review and release status in My releases') }}</p></div>
        </div>
      </section>
    </template>

    <section v-else-if="!loading && screen === 'list'" class="distribution-panel">
      <div class="distribution-row"><h2>{{ c('发行申请', 'Release applications') }}</h2>
        <RouterLink class="distribution-button primary" :to="{ name: 'distribution' }">{{ c('创建发行申请', 'Start a release') }}</RouterLink></div>
      <p v-if="!orders.length && !error" class="distribution-subtitle">{{ c('暂无发行申请。', 'You have no release applications yet.') }}</p>
      <ul class="distribution-list">
        <li v-for="item in orders" :key="item.id">
          <RouterLink class="distribution-list-entry" :to="detailRoute(item.id)">
            <img :src="cover(item.recording, item)" alt="" @error="coverFallback">
            <span><strong>{{ item.draft.title || item.recording.title }}</strong><small>{{ formatDate(item.createdAt) }} · {{ item.platforms.length }} {{ c('个平台', 'platforms') }}</small></span>
            <span class="distribution-status">{{ item.payment === 'CANCELLED' ? c('发行已取消', 'Release canceled') : reviewLabel(item) }}</span>
            <strong>{{ distributionFormal ? c('发行报价 ', 'Release quote ') : '' }}{{ checkoutMoney(item.totalMinor, item.currency) }}</strong>
          </RouterLink>
          <button v-if="item.payment === 'PENDING'" type="button" class="distribution-button distribution-list-cancel"
            :disabled="busy" @click="cancelRelease(item)">{{ c('取消发行', 'Cancel release') }}</button>
        </li>
      </ul>
      <button v-if="more" type="button" class="distribution-button" :disabled="busy" @click="loadMore">{{ c('加载更多', 'Load more') }}</button>
    </section>

    <template v-else-if="!loading && screen === 'detail' && order">
      <section class="distribution-panel distribution-detail-hero">
        <div class="distribution-recording">
          <img :src="cover(order.recording, order)" alt="" @error="coverFallback">
          <div><h2>{{ order.draft.title || order.recording.title }}</h2><p class="distribution-subtitle">{{ versionText(order.recording) }} · {{ order.id }}</p>
            <audio :src="distributionFile(order, 'AUDIO')" controls preload="none" :aria-label="c('试听申请录音', 'Preview submitted recording')"></audio></div>
        </div>
        <div class="distribution-progress">
          <strong>{{ readyPlatforms }} / {{ order.platforms.length }}</strong>
          <span>{{ c('平台已上架', 'Platforms live') }}</span>
          <progress :value="readyPlatforms" :max="order.platforms.length" :aria-label="c('平台上架进度', 'Platform availability')"></progress>
        </div>
      </section>
      <div class="distribution-grid">
        <section class="distribution-panel">
          <h2>{{ c('平台进度', 'Platform progress') }}</h2>
          <ul class="distribution-lines distribution-progress-list">
            <li v-for="row in order.platforms" :key="row.id">
              <PlatformMark :id="row.id"/><strong>{{ platformLabel(row.id) }}</strong>
              <span class="distribution-status" :class="{ success: order.review === 'APPROVED' && row.progress === 'LIVE' && !row.refunded }">
                {{ row.refunded ? c('已退款', 'Refunded') : progressLabel(order, row) }}</span>
              <a v-if="order.review === 'APPROVED' && row.progress === 'LIVE' && !row.refunded && releaseLink(row.url)" :href="releaseLink(row.url)" target="_blank" rel="noopener noreferrer">{{ c('查看作品', 'Open release') }} ↗</a>
              <p v-if="order.review === 'APPROVED' && row.note && !row.refunded" class="distribution-subtitle">{{ row.note }}</p>
            </li>
          </ul>
          <details class="distribution-divider">
            <summary>{{ c('处理记录', 'Activity') }}</summary>
            <ol class="distribution-history"><li v-for="(event, index) in order.events.filter(event => event.type !== 'COVER_REVIEW_REQUIRED')" :key="index">{{ eventName(event.type) }} · {{ formatDate(event.at) }}</li></ol>
          </details>
        </section>
        <aside class="distribution-panel distribution-summary">
          <h2>{{ c('订单信息', 'Order information') }}</h2>
          <div class="distribution-row distribution-divider"><span>{{ c('申请状态', 'Application') }}</span><strong>{{ reviewLabel(order) }}</strong></div>
          <div class="distribution-row"><span>{{ paymentAttempt?.status === 'PAID' ? c('实付金额', 'Amount paid') : c('发行报价', 'Release quote') }}</span>
            <strong>{{ paymentAttempt?.status === 'PAID' ? checkoutMoney(paymentAttempt.amountMinor, paymentAttempt.currency) : checkoutMoney(order.totalMinor, order.currency) }}</strong></div>
          <div v-if="paymentAttempt?.actualMethod" class="distribution-row"><span>{{ c('付款方式', 'Payment method') }}</span>
            <strong>{{ checkoutMethodLabel(paymentAttempt.actualMethod) }}</strong></div>
          <div class="distribution-row"><span>{{ c('支付状态', 'Payment') }}</span><strong>{{ paymentLabel(order.payment) }}</strong></div>
          <DistributionAgreement v-if="usesEmbeddedAgreement" :order="order" />
          <p v-if="order.reviewNote" class="distribution-subtitle">{{ order.reviewNote }}</p>
          <RouterLink v-if="editable || order.payment === 'PENDING'" class="distribution-button primary full" :to="applyRoute(order.id)">
            {{ order.payment === 'PENDING' ? c('继续支付', 'Continue to payment') : order.review === 'NEEDS_CHANGES' ? c('补充资料', 'Update details') : c('继续填写资料', 'Continue application') }}
          </RouterLink>
        </aside>
      </div>
    </template>
  </div>
</template>
