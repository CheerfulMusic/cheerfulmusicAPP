import { apiUrl, ApiError, ensureCreator, requestJson, uploadForm } from '../../shared/http/api-client'
import { locale } from '../../shared/i18n'
import { platform } from '../../platform'
import { browserDistributionApi, browserDistributionFile, sampleMedia } from './browser-preview'
import { distributionPreviewApiBase } from './preview-endpoint'
import { platformInfo } from './platforms'
import { computed, ref } from 'vue'

export const distributionFormal = import.meta.env.VITE_DISTRIBUTION_ENABLED === 'true' && platform.kind === 'web'
const localWeb = import.meta.env.DEV && platform.kind === 'web' && typeof window !== 'undefined'
const localHost = localWeb && ['localhost', '127.0.0.1', '[::1]'].includes(window.location.hostname)
export const distributionLocalBackend = !distributionFormal && localHost && import.meta.env.VITE_DISTRIBUTION_LOCAL_BACKEND === 'true'
export const distributionServerPreview = distributionLocalBackend
  || (!distributionFormal && localWeb && import.meta.env.VITE_DISTRIBUTION_PREVIEW === 'true')
const browserPreviewAllowed = !distributionFormal && localHost && !distributionServerPreview
export const distributionLocalAcceptance = ref(false)
export const distributionBrowserPreview = computed(() => browserPreviewAllowed && !distributionLocalAcceptance.value)
export const distributionPreview = distributionServerPreview || browserPreviewAllowed
export const distributionAvailable = distributionFormal || distributionPreview
export const distributionPublicEntry = distributionAvailable && import.meta.env.VITE_DISTRIBUTION_PILOT !== 'true'
export const copy = (zh: string, en: string) => locale.value === 'en' ? en : zh

export interface Recording { workId: string; assetId: string; title: string; version: number | null; coverId: string | null }
export interface Offer { id: string; priceMinor: number; usdPriceMinor?: number | null }
export type Progress = 'WAITING_REVIEW' | 'CHECKING' | 'DELIVERED' | 'LIVE' | 'FAILED'
export interface Platform extends Offer { progress: Progress; note: string | null; url: string | null; refunded?: boolean }
export interface Catalog {
  currency: 'CNY' | 'USD'; platforms: Offer[]; paymentTermsVersion: string; authorizationVersion: string; revision?: number
  paymentTermsUrl?: string | null; authorizationUrl?: string | null
}
export type Payment = 'PENDING' | 'SIMULATED_PAID' | 'CANCELLED' | 'PAID' | 'FAILED' | 'EXPIRED' | 'PARTIALLY_REFUNDED' | 'REFUNDED' | 'PAYMENT_REVIEW' | 'FUNDS_LOST'
export interface Draft {
  title: string; artist: string; language: string; genre: string; lyricist: string; composer: string
  explicit: boolean | null; requestedDate: string; applicant: string; email: string; country: string
  applicantGender: string; hasArtistProfiles: boolean | null; artistProfileUrls: Record<string, string>
  rights: string; coverRights: string; recordingOwner: string; compositionOwner: string
  aiUses: string[]; authorizationVersion: string
}
export interface Order {
  id: string; revision: number; recording: Recording; platforms: Platform[]; currency: 'CNY' | 'USD'; totalMinor: number
  payment: Payment
  refundsAllocated?: boolean
  paymentTermsVersion?: string
  review: 'DRAFT' | 'SUBMITTED' | 'NEEDS_CHANGES' | 'APPROVED' | 'REJECTED'
  draft: Draft; cover: { name: string; width?: number | null; height?: number | null } | null; evidence: { name: string } | null
  reviewNote: string | null; events: { type: string; at: string }[]; createdAt: string
}

const root = 'app/distribution'
const acceptanceRoot = 'app/distribution-acceptance'
const acceptanceScope = { apiBase: '/api' }
const path = (id: string) => root + '/orders/' + encodeURIComponent(id)
let previewSession: Promise<{ apiBase: string; csrf: string }> | undefined

export async function detectDistributionAcceptance() {
  if (!localHost || distributionFormal || distributionLocalAcceptance.value) return
  try {
    const result = await requestJson<{ localAcceptance: boolean }>(acceptanceRoot + '/status', 'GET', undefined, 5000, acceptanceScope)
    distributionLocalAcceptance.value = result.localAcceptance === true
  } catch (error) {
    if (!(error instanceof ApiError) || ![0, 401, 403, 404, 408].includes(error.status)) throw error
  }
}

async function acceptanceWriteScope() {
  const { token } = await requestJson<{ token: string }>('public/csrf', 'GET', undefined, 10000, acceptanceScope)
  return { ...acceptanceScope, csrf: token }
}

function acceptancePath(url: string) { return acceptanceRoot + url.slice(root.length) }

function resetDistributionPreviewSession() { previewSession = undefined }

if (distributionLocalBackend) {
  window.addEventListener('qingfeng:identity-changed', resetDistributionPreviewSession)
  import.meta.hot?.dispose(() => window.removeEventListener('qingfeng:identity-changed', resetDistributionPreviewSession))
}

function ensurePreviewSession() {
  if (!previewSession) {
    const pending = (async () => {
      const scope = { apiBase: distributionPreviewApiBase, csrf: '' }
      scope.csrf = (await requestJson<{ token: string }>('public/csrf', 'GET', undefined, 10000, scope)).token
      await requestJson('public/session', 'POST', {}, 10000, scope)
      return scope
    })()
    previewSession = pending
    void pending.catch(() => { if (previewSession === pending) resetDistributionPreviewSession() })
  }
  return previewSession
}

export function distributionMediaUrl(path: string) {
  if (distributionLocalAcceptance.value)
    return apiUrl(path.startsWith(root + '/') ? acceptancePath(path) : path, acceptanceScope.apiBase)
  return apiUrl(path, distributionLocalBackend ? distributionPreviewApiBase : undefined)
}

async function call<T>(url: string, method = 'GET', body?: unknown) {
  if (distributionLocalAcceptance.value) {
    const scope = method === 'GET' ? acceptanceScope : await acceptanceWriteScope()
    return requestJson<T>(acceptancePath(url), method, body, 65000, scope)
  }
  const scope = distributionLocalBackend ? await ensurePreviewSession() : await ensureCreator()
  return requestJson<T>(url, method, body, 30000, scope || undefined)
}

async function copyRecordingFile(workId: string, kind: 'audio' | 'covers', id: string) {
  const response = await fetch(`${distributionPreviewApiBase}/source/${encodeURIComponent(workId)}/${kind}/${encodeURIComponent(id)}`, {
    credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(65000),
  })
  if (response.status !== 200)
    throw new ApiError(copy('录音或封面暂时无法读取，请返回选曲确认该版本仍可试听。', 'Could not read the recording or cover. Check that the selected version is still available.'), response.status)
  return response.blob()
}

export async function createOwnedPreviewOrder(song: Recording, platforms: string[], requestKey: string,
                                              termsVersion: string, catalogRevision: number, current: () => boolean) {
  if (!distributionLocalBackend) return
  const [scope, audio, cover] = await Promise.all([
    ensurePreviewSession(),
    copyRecordingFile(song.workId, 'audio', song.assetId),
    song.coverId ? copyRecordingFile(song.workId, 'covers', song.coverId) : undefined,
  ])
  if (!current()) return
  const body = new FormData()
  body.set('order', new Blob([JSON.stringify({ ...song, platforms, requestKey, termsVersion, catalogRevision })], { type: 'application/json' }))
  body.set('audio', audio, 'recording')
  if (cover) body.set('cover', cover, 'cover')
  return uploadForm<Order>(root + '/preview-owned-orders', body, scope)
}

const serverDistributionApi = {
  catalog: () => call<Catalog>(root + '/catalog'),
  samples: () => call<{ recordings: Recording[]; hasMore: boolean }>(root + '/preview-songs', 'POST'),
  songs: (page: number, workId?: string) => {
    const params = new URLSearchParams({ page: String(page) })
    if (workId) params.set('workId', workId)
    return call<{ recordings: Recording[]; hasMore: boolean }>(root + '/songs?' + params)
  },
  list: (page: number) => call<Order[]>(root + '/orders?page=' + page),
  get: (id: string) => call<Order>(path(id)),
  create: (song: Recording, platforms: string[], requestKey: string, termsVersion: string, catalogRevision: number) =>
    call<Order>(root + '/orders', 'POST', { workId: song.workId, assetId: song.assetId, platforms, requestKey, termsVersion, catalogRevision }),
  pay: (id: string) => call<Order>(path(id) + '/simulate-payment', 'POST'),
  cancel: (id: string) => call<Order>(path(id) + '/cancel-payment', 'POST'),
  save: (id: string, revision: number, draft: Draft) => call<Order>(path(id) + '/draft', 'PUT', { revision, draft }),
  submit: (id: string, revision: number) => call<Order>(path(id) + '/submit', 'POST', { revision }),
  upload: async (id: string, revision: number, kind: 'COVER' | 'EVIDENCE', file: File, crop?: import('./cover-crop').CoverCrop,
    progress?: (percent: number | undefined) => void) => {
    const body = new FormData()
    body.set('file', file)
    if (kind === 'COVER' && crop) {
      body.set('cropX', String(crop.x)); body.set('cropY', String(crop.y)); body.set('cropSize', String(crop.size))
    }
    const url = path(id) + '/files/' + kind + '?revision=' + revision
    if (distributionLocalAcceptance.value) return uploadForm<Order>(acceptancePath(url), body, await acceptanceWriteScope(), progress)
    const scope = distributionLocalBackend ? await ensurePreviewSession() : undefined
    return uploadForm<Order>(url, body, scope, progress)
  },
}

export const distributionApi: typeof serverDistributionApi = browserPreviewAllowed ? browserDistributionApi : serverDistributionApi
export const distributionPageApi = computed<typeof serverDistributionApi>(
  () => distributionBrowserPreview.value ? browserDistributionApi : serverDistributionApi,
)

export type CheckoutMethod = 'WECHAT_PAY' | 'CARD' | 'APPLE_PAY' | 'PAYPAL'
export interface CheckoutOption {
  method: CheckoutMethod
  currency: 'CNY' | 'USD'
  amountMinor: number
  platformAmounts: Record<string, number>
}
export interface CheckoutAttempt extends CheckoutOption {
  id: string
  actualMethod: CheckoutMethod | null
  status: 'CREATING' | 'OPEN' | 'CAPTURING' | 'CLOSED' | 'EXPIRED' | 'FAILED' | 'PAID'
}
export interface CheckoutView {
  order: Order
  checkoutUrl: string | null
  wechatQrData?: string | null
  options?: CheckoutOption[]
  attempt?: CheckoutAttempt | null
  captureReady?: boolean
}
export const distributionPaymentOptions = (platforms: string[]) =>
  call<{ multichannel: boolean; options: CheckoutOption[] }>(root + '/payment-options?' + new URLSearchParams({ platforms: platforms.join(',') }))
export const distributionPayment = (id: string) => call<CheckoutView>(path(id) + '/payment')
export async function distributionCheckout(id: string, choice?: CheckoutOption) {
  if (distributionFormal && !choice)
    throw new ApiError(copy('请先确认付款方式和金额后重试。', 'Confirm the payment method and amount before trying again.'), 409, 'DISTRIBUTION_CHECKOUT_REQUIRED')
  const requestQr = distributionFormal && (!choice || choice.method === 'WECHAT_PAY')
  const url = path(id) + '/checkout' + (requestQr ? '?wechatQr=true' : '')
  return call<CheckoutView>(url, 'POST', choice ? { method: choice.method, amountMinor: choice.amountMinor } : undefined)
}
export const distributionCapture = (id: string, attemptId: string) =>
  call<CheckoutView>(path(id) + '/checkout/capture', 'POST', { attemptId })
export const distributionCloseCheckout = (id: string, attemptId: string) =>
  call<CheckoutView>(path(id) + '/checkout/close', 'POST', { attemptId })

export const checkoutMethodLabel = (method: CheckoutMethod) => ({
  WECHAT_PAY: copy('微信支付', 'WeChat Pay'), CARD: copy('银行卡', 'Card'),
  APPLE_PAY: 'Apple Pay', PAYPAL: 'PayPal',
})[method]
export const checkoutMoney = (minor: number, currency: string) =>
  currency === 'CNY' ? yuan(minor) : 'US$' + (minor / 100).toLocaleString(locale.value, { minimumFractionDigits: 2, maximumFractionDigits: 2 })

export const distributionFile = (order: Order, kind: 'AUDIO' | 'COVER' | 'EVIDENCE') =>
  distributionBrowserPreview.value ? browserDistributionFile(order, kind) : distributionMediaUrl(path(order.id) + '/files/' + kind + '?v=' + order.revision)

export const distributionSampleMedia = (recording: Recording, kind: 'AUDIO' | 'COVER') =>
  distributionBrowserPreview.value ? sampleMedia(recording, kind) : undefined

export function platformLabel(id: string) {
  const platform = platformInfo[id]
  return platform ? copy(platform.name, platform.english) : id
}
export const yuan = (minor: number) => '¥' + (minor / 100).toLocaleString(locale.value, { maximumFractionDigits: 2 })

export function paymentLabel(payment: Payment) {
  switch (payment) {
    case 'PENDING': return copy('待支付', 'Awaiting payment')
    case 'CANCELLED': return copy('支付已取消', 'Payment canceled')
    case 'PAID': return copy('支付成功', 'Payment confirmed')
    case 'SIMULATED_PAID': return copy('模拟已支付', 'Simulated payment confirmed')
    case 'FAILED': return copy('支付失败', 'Payment failed')
    case 'EXPIRED': return copy('支付已过期', 'Payment expired')
    case 'PARTIALLY_REFUNDED': return copy('已部分退款', 'Partially refunded')
    case 'REFUNDED': return copy('已退款', 'Refunded')
    case 'PAYMENT_REVIEW': return copy('付款待核对', 'Payment under review')
    case 'FUNDS_LOST': return copy('款项已撤回，发行已暂停', 'Payment reversed, release paused')
  }
}

export function reviewLabel(order: Order) {
  if (order.payment !== 'PAID' && order.payment !== 'SIMULATED_PAID') return paymentLabel(order.payment)
  switch (order.review) {
    case 'DRAFT': return copy('待填写资料', 'Details incomplete')
    case 'SUBMITTED': return copy('待人工审核', 'Awaiting review')
    case 'NEEDS_CHANGES': return copy('待补资料', 'Changes requested')
    case 'APPROVED': return copy('审核通过', 'Review approved')
    case 'REJECTED': return copy('审核未通过', 'Review declined')
  }
}

export function progressLabel(order: Order, row: Platform) {
  if (order.review !== 'APPROVED') return reviewLabel(order)
  switch (row.progress) {
    case 'WAITING_REVIEW': return copy('待送平台', 'Awaiting delivery')
    case 'CHECKING': return copy('专员核对中', 'Specialist checking')
    case 'DELIVERED': return copy('已送平台', 'Delivered')
    case 'LIVE': return copy('已上架', 'Live')
    case 'FAILED': return copy('处理遇到问题', 'Needs attention')
  }
}

export function applicantGenders() {
  return {
    male: copy('男', 'Male'), female: copy('女', 'Female'),
  }
}

export function applicantGenderLabel(value?: string | null) {
  const choices: Record<string, string> = {
    ...applicantGenders(), other: copy('其他', 'Other'), undisclosed: copy('不便透露', 'Prefer not to say'),
  }
  return value && Object.hasOwn(choices, value) ? choices[value] : ''
}

export function releaseLink(url: string | null) {
  try {
    const link = new URL(url ?? '')
    return link.protocol === 'https:' || link.protocol === 'http:' ? link.href : ''
  } catch { return '' }
}
