import { ApiError } from '../../shared/http/api-client'
import { locale } from '../../shared/i18n'
import type { Catalog, Draft, Order, Recording } from './api'
import { artistProfileLink } from './artist-profiles'
import { releaseAiUses } from './ai-contributions'
import { domesticPlatforms, overseasPlatforms } from './platforms'
import { serviceAgreementVersion, serviceAuthorizationVersion } from './service-agreement'

const catalog: Catalog = {
  currency: 'CNY',
  platforms: [...domesticPlatforms, ...overseasPlatforms].map(id => ({ id, priceMinor: 3355, usdPriceMinor: 500 })),
  paymentTermsVersion: 'preview-' + serviceAgreementVersion,
  authorizationVersion: 'preview-' + serviceAuthorizationVersion,
}

const recordings = [
  { workId: 'sample-garden', assetId: 'sample-garden-v1', title: '凌晨的花园', version: 1, coverId: 'garden',
    audio: '/media/sample-love-v2.mp3', cover: '/media/sample-love-cover-v2.webp' },
  { workId: 'sample-coast', assetId: 'sample-coast-v1', title: '沿海公路', version: 1, coverId: 'coast',
    audio: '/media/sample-ocean-travel-v2.mp3', cover: '/media/sample-travel-cover-v2.webp' },
]

type FileKind = 'COVER' | 'EVIDENCE'
interface Entry { requestKey: string; order: Order; files: Partial<Record<FileKind, File>> }
type ObjectUrls = Partial<Record<FileKind, string>>
const objectUrls = new Map<string, { revision: number; urls: ObjectUrls }>()
let database: Promise<IDBDatabase> | undefined

function error(zh: string, en: string, status = 400) {
  return new ApiError(locale.value === 'en' ? en : zh, status)
}

function openDatabase() {
  if (!database) {
    database = new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('qingfeng-distribution-browser-test', 1)
      request.onupgradeneeded = () => request.result.createObjectStore('drafts')
      request.onsuccess = () => resolve(request.result)
      request.onerror = () => reject(error('无法打开浏览器测试存储。', 'Browser test storage is unavailable.'))
    }).catch(cause => {
      database = undefined
      throw cause
    })
  }
  return database
}

/** Read and change a snapshot in one transaction so retries and tabs share the same order state. */
async function transaction<T>(mode: 'readonly' | 'readwrite', action: (entries: Entry[]) => T) {
  const db = await openDatabase()
  return new Promise<T>((resolve, reject) => {
    const tx = db.transaction('drafts', mode)
    const store = tx.objectStore('drafts')
    const read = store.get('orders')
    let result: T
    let failure: unknown
    read.onsuccess = () => {
      const entries = (read.result ?? []) as Entry[]
      try {
        result = action(entries)
        if (mode === 'readwrite') store.put(entries, 'orders')
      } catch (cause) {
        failure = cause
        tx.abort()
      }
    }
    tx.oncomplete = () => resolve(result)
    tx.onabort = () => reject(failure ?? error('无法保存本地测试数据。', 'Could not save local test data.'))
  })
}

function find(entries: Entry[], id: string) {
  const entry = entries.find(item => item.order.id === id)
  if (!entry) throw error('本地测试订单不存在。', 'This local test order was not found.', 404)
  return entry
}

function view(entry: Entry) {
  const { order, files } = entry
  const previous = objectUrls.get(order.id)
  if (previous?.revision === order.revision) return order
  if (previous) Object.values(previous.urls).forEach(url => URL.revokeObjectURL(url))
  const urls: ObjectUrls = {}
  if (files.COVER) urls.COVER = URL.createObjectURL(files.COVER)
  if (files.EVIDENCE) urls.EVIDENCE = URL.createObjectURL(files.EVIDENCE)
  if (Object.keys(urls).length) objectUrls.set(order.id, { revision: order.revision, urls })
  else objectUrls.delete(order.id)
  return order
}

function conflict(): never {
  throw error('发行状态已变化，请重新读取。', 'The release was updated. Reload it and try again.', 409)
}

function editable(order: Order, revision: number) {
  if (order.revision !== revision || order.payment !== 'SIMULATED_PAID' || order.review !== 'DRAFT') conflict()
}

function transition(id: string, payment: 'SIMULATED_PAID' | 'CANCELLED') {
  return edit(id, ({ order }) => {
    if (order.payment === payment) return
    if (order.payment !== 'PENDING') conflict()
    order.payment = payment
    order.revision++
    order.events.push({ type: payment, at: new Date().toISOString() })
  })
}

async function edit(id: string, action: (entry: Entry) => void) {
  return view(await transaction('readwrite', entries => {
    const entry = find(entries, id)
    action(entry)
    return entry
  }))
}

export const browserDistributionApi = {
  catalog: async () => catalog,
  samples: async () => ({ recordings, hasMore: false }),
  songs: async (page: number, workId?: string) => ({
    recordings: page > 0 ? [] : workId ? recordings.filter(song => song.workId === workId) : recordings,
    hasMore: false,
  }),
  async list(page: number) {
    const rows = await transaction('readonly', entries => entries.slice(page * 20, (page + 1) * 20))
    return rows.map(view)
  },
  async get(id: string) {
    return view(await transaction('readonly', entries => find(entries, id)))
  },
  async create(song: Recording, ids: string[], requestKey: string, termsVersion: string) {
    const selected = catalog.platforms.filter(item => ids.includes(item.id))
    const recording = recordings.find(item => item.assetId === song.assetId && item.workId === song.workId)
    if (!recording || !selected.length || selected.length !== ids.length || termsVersion !== catalog.paymentTermsVersion)
      throw error('请核对歌曲、发行平台和服务说明。', 'Check the recording, platforms and service terms.')
    return view(await transaction('readwrite', entries => {
      const previous = entries.find(entry => entry.requestKey === requestKey)
      if (previous) {
        if (previous.order.recording.assetId !== recording.assetId
            || previous.order.platforms.map(item => item.id).join(',') !== selected.map(item => item.id).join(',')) conflict()
        return previous
      }
      const createdAt = new Date().toISOString()
      const order: Order = {
        id: crypto.randomUUID(), revision: 0,
        recording: { workId: recording.workId, assetId: recording.assetId, title: recording.title, version: recording.version, coverId: recording.coverId },
        platforms: selected.map(offer => ({ ...offer, progress: 'WAITING_REVIEW', note: null, url: null })),
        currency: catalog.currency, totalMinor: selected.reduce((total, offer) => total + offer.priceMinor, 0),
        payment: 'PENDING', review: 'DRAFT',
        paymentTermsVersion: termsVersion,
        draft: { title: recording.title, artist: '', language: '', genre: '', lyricist: '', composer: '', explicit: null,
          requestedDate: '', applicant: '', email: '', country: '', rights: '', coverRights: '', recordingOwner: '',
          compositionOwner: '', aiUses: releaseAiUses([]), authorizationVersion: '', applicantGender: '',
          hasArtistProfiles: null, artistProfileUrls: {} },
        cover: { name: locale.value === 'en' ? 'Sample artwork' : '示例封面' }, evidence: null, reviewNote: null,
        events: [{ type: 'CREATED', at: createdAt }], createdAt,
      }
      const entry = { requestKey, order, files: {} }
      entries.unshift(entry)
      return entry
    }))
  },
  pay: (id: string) => transition(id, 'SIMULATED_PAID'),
  cancel: (id: string) => transition(id, 'CANCELLED'),
  save: (id: string, revision: number, draft: Draft) => edit(id, ({ order }) => {
    editable(order, revision)
    const artistProfileUrls = draft.hasArtistProfiles ? { ...draft.artistProfileUrls } : {}
    if (Object.entries(artistProfileUrls).some(([id, url]) =>
      !order.platforms.some(platform => platform.id === id) || (url.trim() && !artistProfileLink(url))))
      throw error('请核对所选发行平台和艺人主页链接。', 'Check the selected platforms and artist profile links.')
    order.draft = { ...draft, aiUses: releaseAiUses(draft.aiUses), artistProfileUrls }
    order.revision++
  }),
  submit: (id: string, revision: number) => edit(id, ({ order, files }) => {
    if (order.review === 'SUBMITTED' && order.revision === revision + 1) return
    editable(order, revision)
    const draft = order.draft
    if (draft.applicantGender !== 'male' && draft.applicantGender !== 'female')
      throw error('请选择申请人性别。', 'Select the applicant’s gender.')
    const required = [draft.title, draft.artist, draft.language, draft.genre, draft.applicant, draft.email, draft.country,
      draft.rights, draft.recordingOwner, draft.compositionOwner]
    if (required.some(value => !value.trim()) || draft.authorizationVersion !== catalog.authorizationVersion)
      throw error('请补全资料并确认发行授权。', 'Complete the details and confirm the authorization.')
    if (draft.hasArtistProfiles && !Object.values(draft.artistProfileUrls ?? {}).some(artistProfileLink))
      throw error('请至少填写一个艺人主页链接。', 'Enter at least one artist profile link.')
    const operator = !order.cover || !draft.coverRights || draft.coverRights === 'operator'
    if ((draft.rights !== 'owned' || (!operator && draft.coverRights === 'licensed')) && !order.evidence)
      throw error('请添加授权证明。', 'Add proof of rights.')
    if (operator) {
      order.cover = null
      delete files.COVER
    }
    order.draft = { ...draft, coverRights: operator ? 'operator' : draft.coverRights,
      aiUses: releaseAiUses(operator ? [] : draft.aiUses) }
    order.review = 'SUBMITTED'
    order.revision++
    order.events.push({ type: 'SUBMITTED', at: new Date().toISOString() })
  }),
  upload: (id: string, revision: number, kind: FileKind, file: File) => edit(id, ({ order, files }) => {
    editable(order, revision)
    const types = ['image/jpeg', 'image/png']
    if (kind === 'EVIDENCE') types.push('application/pdf')
    const maxMb = kind === 'COVER' ? 20 : 5
    if (!types.includes(file.type) || !file.size || file.size > maxMb * 1024 * 1024)
      throw error("请选择支持的文件格式，大小须在 " + maxMb + " MB 以内。", 'Choose a supported file up to ' + maxMb + ' MB.')
    files[kind] = file
    if (kind === 'COVER') order.cover = { name: file.name }
    else order.evidence = { name: file.name }
    order.revision++
  }),
}

export function sampleMedia(recording: Recording, kind: 'AUDIO' | 'COVER') {
  const sample = recordings.find(item => item.assetId === recording.assetId)
  return kind === 'AUDIO' ? sample?.audio : sample?.cover
}

export function browserDistributionFile(order: Order, kind: 'AUDIO' | FileKind) {
  if (kind === 'AUDIO') return sampleMedia(order.recording, kind) ?? ''
  return objectUrls.get(order.id)?.urls[kind] ?? (kind === 'COVER' ? sampleMedia(order.recording, kind) ?? '' : '')
}
