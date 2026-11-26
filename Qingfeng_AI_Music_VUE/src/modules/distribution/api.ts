import { apiUrl, ApiError, ensureCreator, requestJson, uploadForm } from '../../shared/http/api-client'
import { locale } from '../../shared/i18n'
import { platform } from '../../platform'
import { browserDistributionApi, browserDistributionFile, sampleMedia } from './browser-preview'
import { distributionPreviewApiBase } from './preview-endpoint'

export const distributionFormal = import.meta.env.VITE_DISTRIBUTION_ENABLED === 'true' && platform.kind === 'web'
const localWeb = import.meta.env.DEV && platform.kind === 'web' && typeof window !== 'undefined'
const localHost = localWeb && ['localhost', '127.0.0.1', '[::1]'].includes(window.location.hostname)
export const distributionLocalBackend = !distributionFormal && localHost && import.meta.env.VITE_DISTRIBUTION_LOCAL_BACKEND === 'true'
export const distributionServerPreview = distributionLocalBackend
  || (!distributionFormal && localWeb && import.meta.env.VITE_DISTRIBUTION_PREVIEW === 'true')
export const distributionBrowserPreview = !distributionFormal && localHost && !distributionServerPreview
export const distributionPreview = distributionServerPreview || distributionBrowserPreview
export const distributionAvailable = distributionFormal || distributionPreview
export const copy = (zh: string, en: string) => locale.value === 'en' ? en : zh

export interface Recording { workId: string; assetId: string; title: string; version: number | null; coverId: string | null }
export interface Offer { id: string; priceMinor: number }
export type Progress = 'WAITING_REVIEW' | 'CHECKING' | 'DELIVERED' | 'LIVE' | 'FAILED'
export interface Platform extends Offer { progress: Progress; note: string | null; url: string | null }
export interface Catalog {
  currency: 'CNY'; platforms: Offer[]; paymentTermsVersion: string; authorizationVersion: string; revision?: number
  paymentTermsUrl?: string | null; authorizationUrl?: string | null
}
export type Payment = 'PENDING' | 'SIMULATED_PAID' | 'CANCELLED' | 'PAID' | 'FAILED' | 'EXPIRED' | 'PARTIALLY_REFUNDED' | 'REFUNDED'
export interface Draft {
  title: string; artist: string; language: string; genre: string; lyricist: string; composer: string
  explicit: boolean | null; requestedDate: string; applicant: string; email: string; country: string
  rights: string; coverRights: string; recordingOwner: string; compositionOwner: string
  aiUses: string[]; authorizationVersion: string
}
export interface Order {
  id: string; revision: number; recording: Recording; platforms: Platform[]; currency: 'CNY'; totalMinor: number
  payment: Payment
  review: 'DRAFT' | 'SUBMITTED' | 'NEEDS_CHANGES' | 'APPROVED' | 'REJECTED'
  draft: Draft; cover: { name: string } | null; evidence: { name: string } | null
  reviewNote: string | null; events: { type: string; at: string }[]; createdAt: string
}

const root = 'app/distribution'
const path = (id: string) => root + '/orders/' + encodeURIComponent(id)
let previewSession: Promise<{ apiBase: string; csrf: string }> | undefined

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

export const distributionMediaUrl = (path: string) => apiUrl(path, distributionLocalBackend ? distributionPreviewApiBase : undefined)

async function call<T>(url: string, method = 'GET', body?: unknown) {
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
  upload: async (id: string, revision: number, kind: 'COVER' | 'EVIDENCE', file: File) => {
    const body = new FormData()
    body.set('file', file)
    const scope = distributionLocalBackend ? await ensurePreviewSession() : undefined
    return uploadForm<Order>(path(id) + '/files/' + kind + '?revision=' + revision, body, scope)
  },
}

export const distributionApi: typeof serverDistributionApi = distributionBrowserPreview ? browserDistributionApi : serverDistributionApi

export const distributionCheckout = (id: string) => call<{ order: Order; checkoutUrl: string | null }>(path(id) + '/checkout', 'POST')

export const distributionFile = (order: Order, kind: 'AUDIO' | 'COVER' | 'EVIDENCE') =>
  distributionBrowserPreview ? browserDistributionFile(order, kind) : distributionMediaUrl(path(order.id) + '/files/' + kind + '?v=' + order.revision)

export const distributionSampleMedia = (recording: Recording, kind: 'AUDIO' | 'COVER') =>
  distributionBrowserPreview ? sampleMedia(recording, kind) : undefined

const platformDisplay: Record<string, [string, string, string, string]> = {
  spotify: ['Spotify', '≋', '#d9f8e3', '#15693a'],
  apple: ['Apple Music', '♫', '#ffe5e9', '#bd2247'],
  youtube: ['YouTube Music', '▶', '#ffe3e3', '#bf1717'],
  amazon: ['Amazon Music', 'am', '#e7edff', '#3249c0'],
  tiktok: ['TikTok', '♪', '#211d26', '#ffffff'],
  qq: ['QQ 音乐', 'QQ', '#fff1a6', '#3d5b03'],
  netease: ['网易云音乐', '云', '#ffe3e4', '#bc202d'],
}
export function platformLabel(id: string) {
  if (id === 'qq') return copy('QQ 音乐', 'QQ Music')
  if (id === 'netease') return copy('网易云音乐', 'NetEase Cloud Music')
  return platformDisplay[id]?.[0] ?? id
}
export function platformMark(id: string) {
  const [, glyph, background, color] = platformDisplay[id] ?? [id, '♪', '#f3eeee', '#453a3c']
  return { glyph, background, color }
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

export function releaseLink(url: string | null) {
  try {
    const link = new URL(url ?? '')
    return link.protocol === 'https:' || link.protocol === 'http:' ? link.href : ''
  } catch { return '' }
}
