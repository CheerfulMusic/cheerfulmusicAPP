import { publicSongMediaUrl } from './model'
import { sessionExpiredEvent } from './session-activity'
import { managedSongPath, managedRecordingPath } from './song-management'
import brandCover from '../../Qingfeng_AI_Music_VUE/public/media/brand-cover-light.svg?url'
import summitCover from '../../Qingfeng_AI_Music_VUE/public/brand/events/new-york-2026/skyline.webp?url'
import type { AccessEmployee, AccessRole, AccessSnapshot, AudienceReview, AuditPage } from './model'
import type { MembershipFinancePage, MembershipFinanceReview, MembershipRecoveryCase } from './model'
import type { ChannelSettings, Distribution, DistributionFinance, DistributionPage, DistributionTodos, Employee, FailedDeliveryPage, Layout, LibraryPage, LibrarySong, MailDraft, OperationsClient, Payment, PaymentTodos, PendingImageReview, PendingTextReview, Placement, PublicationReview, Ref, Release, SongMetric, SongMetricChange, SongMetricPage, SongStorage, SongUploadProgress, Track, Version } from './model'

export class RequestError extends Error {
  constructor(readonly status: number, message: string, readonly hasServerMessage = false) { super(message) }
}

export class UploadUnconfirmedError extends Error {}

function requestError(status: number, payload: { message?: unknown } | null) {
  const fallback = status === 401 ? '请重新登录' : status === 403 ? '当前账号没有操作权限'
    : status === 409 ? '栏目版本已更新，请重新加载'
    : status === 413 ? '上传文件太大' : '请求失败，请重试'
  const message = payload?.message
  return typeof message === 'string' && message ? new RequestError(status, message, true) : new RequestError(status, fallback)
}

function postSong(body: FormData, csrf: string, progress: (state: SongUploadProgress) => void): Promise<Track> {
  return new Promise((resolve, reject) => {
    const request = new XMLHttpRequest()
    request.upload.addEventListener('progress', event => {
      if (event.lengthComputable && event.total > 0) progress(Math.min(99, Math.floor(event.loaded / event.total * 100)))
    })
    request.upload.addEventListener('load', () => progress('processing'))
    request.addEventListener('load', () => {
      if (request.status < 200 || request.status >= 300) {
        reject(requestError(request.status, request.response))
      } else if (request.response?.ref?.source === 'UPLOADED' && request.response.ref.id === body.get('uploadId')) {
        resolve(request.response)
      } else {
        reject(new SyntaxError('上传响应缺少曲库记录'))
      }
    })
    const interrupted = () => reject(new TypeError('上传连接中断'))
    request.addEventListener('error', interrupted)
    request.addEventListener('abort', interrupted)
    request.open('POST', '/api/admin/catalog/uploads')
    request.responseType = 'json'
    request.setRequestHeader('Accept', 'application/json')
    request.setRequestHeader('X-CSRF-TOKEN', csrf)
    progress('sending')
    request.send(body)
  })
}

export function serverClient(): OperationsClient {
  let csrf = ''
  async function call<T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal): Promise<T> {
    const response = await fetch('/api/admin' + path, {
      method, credentials: 'same-origin', cache: 'no-store', signal,
      headers: { Accept: 'application/json', ...(method === 'GET' ? {} : { 'X-CSRF-TOKEN': csrf }),
        ...(body === undefined || body instanceof FormData ? {} : { 'Content-Type': 'application/json' }) },
      body: body instanceof FormData ? body : body === undefined ? undefined : JSON.stringify(body),
    })
    if (!response.ok) {
      if (response.status === 401) window.dispatchEvent(new Event(sessionExpiredEvent))
      const error = await response.json().catch(() => null)
      throw requestError(response.status, error)
    }
    if (response.status === 204 || method === 'POST' && path === '/auth/logout') return undefined as T
    return response.json() as Promise<T>
  }

  const placement = (key: string) => '/placements/' + encodeURIComponent(key)
  const order = (id: string) => '/distribution/orders/' + encodeURIComponent(id)
  const delivery = (id: string, platform: string) => order(id) + '/platforms/' + encodeURIComponent(platform)
  const distributionPayment = (id: string) => '/distribution/payments/' + encodeURIComponent(id)
  const refundRequest = (id: string, refundId: string) => distributionPayment(id) + '/refunds/' + encodeURIComponent(refundId)
  const membershipReviews = '/membership-payment-reviews'
  const membershipReview = (invoice: string) => membershipReviews + '/' + encodeURIComponent(invoice)
  const metric = (source: string, id: string) => '/song-metrics/' + source + '/' + encodeURIComponent(id)
  const review = (id: string) => '/image-reviews/' + encodeURIComponent(id)
  const librarySong = (id: string) => '/catalog/library/' + encodeURIComponent(id)
  async function findUploadedTrack(id: string) {
    try {
      const { track } = await call<LibrarySong>(librarySong(id), 'GET', undefined, AbortSignal.timeout(4000))
      if (track?.ref.source === 'UPLOADED' && track.ref.id === id) return track
      throw new SyntaxError('曲库响应缺少上传记录')
    } catch (cause) {
      if (cause instanceof RequestError && cause.status === 404) return undefined
      throw cause
    }
  }
  const previewUrl = (path: string) => publicSongMediaUrl(path, window.location.hostname,
    import.meta.env.VITE_EDITORIAL_SOURCE_ORIGIN || undefined)
  function previewMedia<T extends { cover: string; audio: string }>(track: T): T {
    return { ...track, cover: track.cover === '/media/brand-cover-light.svg' ? brandCover
      : track.cover === '/brand/events/new-york-2026/skyline.webp' ? summitCover : previewUrl(track.cover),
      audio: previewUrl(track.audio) }
  }
  const previewAudience = (audience: AudienceReview | null) =>
    audience && { ...audience, entries: audience.entries.map(previewMedia) }
  async function readSession(active = false) {
    const session = await call<{ employee: Employee; csrfToken: string; distributionAcceptance?: boolean }>(
      active ? '/session/activity' : '/session', active ? 'POST' : 'GET')
    csrf = session.csrfToken
    return { ...session.employee, distributionAcceptance: session.distributionAcceptance }
  }
  return {
    session: () => readSession(),
    renewSession: () => readSession(true),
    logout: () => call<void>('/auth/logout', 'POST'),
    songManagement: {
      capabilities: () => call('/songs/capabilities'),
      list: (filters, page) => call('/songs?' + new URLSearchParams({ q: filters.q, user: filters.user || '', source: filters.source, status: filters.status, page: String(page), ...(filters.after ? { after: filters.after } : {}), ...(filters.before ? { before: filters.before } : {}) })),
      detail: song => call(managedSongPath(song)),
      tasks: song => call(managedSongPath(song) + '/tasks'),
      audit: song => call(managedSongPath(song) + '/audit'),
      lyrics: (song, recording, job) => call(managedRecordingPath(song, recording) + '/lyrics' + (job ? '?job=' + encodeURIComponent(job) : '')),
      storage: (song, recording) => call(managedRecordingPath(song, recording) + '/storage'),
      prepare: (song, recording, kind) => call(managedRecordingPath(song, recording) + '/tasks', 'POST', { kind, fingerprint: recording.fingerprint }),
      retry: (song, recording, job) => call(managedRecordingPath(song, recording) + '/tasks/' + encodeURIComponent(job) + '/retry', 'POST'),
      approve: (song, recording, job) => call(managedRecordingPath(song, recording) + '/tasks/' + encodeURIComponent(job) + '/approve', 'POST'),
      reconcile: (song, recording, job) => call(managedRecordingPath(song, recording) + '/tasks/' + encodeURIComponent(job) + '/reconcile', 'POST'),
    },
    userEntitlements: {
      search: (q, page) => call('/user-entitlements/users?' + new URLSearchParams({ q, page: String(page) })),
      detail: owner => call('/user-entitlements/users/' + encodeURIComponent(owner)),
      preview: (owner, input) => call('/user-entitlements/users/' + encodeURIComponent(owner) + '/preview', 'POST', input),
      grant: (owner, input) => call('/user-entitlements/users/' + encodeURIComponent(owner) + '/grant', 'POST',
        { requestId: input.requestId, input: input.input, stateKey: input.stateKey }),
      receipt: (owner, requestId) => call('/user-entitlements/users/' + encodeURIComponent(owner) + '/operations/' + encodeURIComponent(requestId)),
      history: (owner, page) => call('/user-entitlements/history?' + new URLSearchParams({ ...(owner ? { owner } : {}), page: String(page) })),
    },
    summitRewards: {
      overview: () => call<import('./model').SummitRewardOverview>('/summit-rewards'),
      lookup: code => call<import('./model').SummitReward>('/summit-rewards/lookup', 'POST', { code }),
      redeem: (rewardId, code, requestId) => call<import('./model').SummitReward>('/summit-rewards/redeem', 'POST',
        { rewardId, code, requestId }),
    },
    access: {
      list: () => call<AccessSnapshot>('/access'),
      saveEmployee: (value, login, newPassword) => {
        const employee = { name: value.name, roles: value.roles, direct: value.direct }
        if (value.id) return call<AccessEmployee>('/access/employees/' + encodeURIComponent(value.id), 'PUT',
          { ...employee, active: value.active, revision: value.revision, newPassword })
        const url = 'username' in login ? '/access/employees/password' : '/access/employees'
        return call<AccessEmployee>(url, 'POST', { ...employee, ...login })
      },
      saveRole: value => call<AccessRole>(value.id ? '/access/roles/' + encodeURIComponent(value.id) : '/access/roles',
        value.id ? 'PUT' : 'POST', { name: value.name, revision: value.revision, permissions: value.permissions }),
      audit: page => call<AuditPage>('/access/audit?page=' + page),
    },
    textReviews: () => call<PendingTextReview[]>('/text-reviews'),
    decideTextReview: (id, approve, note) => call<void>('/text-reviews/' + encodeURIComponent(id), 'PUT', { approve, note }),
    imageReviews: () => call<PendingImageReview[]>('/image-reviews'),
    imageReviewPreview: id => '/api/admin' + review(id) + '/preview',
    decideImageReview: (id, approve, note) => call<void>(review(id), 'PUT', { approve, note }),
    channelMonitoring: () => call<import('./model').ChannelSnapshot>('/channel-monitoring'),
    songMetrics: (source, q, owner, page) => call<SongMetricPage>('/song-metrics?' + new URLSearchParams({ source, q, owner, page: String(page) })),
    editSongMetric: (source, id, edit) => call<SongMetric>(metric(source, id), 'PUT', edit),
    songMetricHistory: (source, id, page) => call<SongMetricChange[]>(metric(source, id) + '/history?page=' + page),
    songLibrary: {
      search: (q, page) => call<LibraryPage>('/catalog/library?' + new URLSearchParams({ q, page: String(page) })),
      detail: id => call<LibrarySong>(librarySong(id)),
      storage: id => call<SongStorage>(librarySong(id) + '/storage'),
      save: (id, revision, lyrics, cover) => {
        const body = new FormData()
        body.set('revision', String(revision))
        body.set('lyrics', lyrics)
        if (cover) body.set('cover', cover)
        return call<LibrarySong>(librarySong(id) + '/metadata', 'POST', body)
      },
    },
    placements: () => call<Placement[]>('/placements'),
    search: async (q, placement = '') => (await call<Track[]>('/catalog/tracks?' + new URLSearchParams({ q, placement }))).map(previewMedia),
    resolve: async (refs: Ref[]) => (await call<Track[]>('/catalog/resolve', 'POST', refs)).map(previewMedia),
    async uploadSong(song, progress, retry) {
      if (retry) {
        progress('confirming')
        try {
          const existing = await findUploadedTrack(song.uploadId)
          if (existing) return existing
        } catch (cause) {
          if (cause instanceof RequestError && (cause.status === 401 || cause.status === 403)) throw cause
          throw new UploadUnconfirmedError('暂时无法查询曲库。请稍后再确认上传结果。')
        }
      }
      const body = new FormData()
      for (const [key, value] of Object.entries(song)) body.set(key, value)
      try {
        return await postSong(body, csrf, progress)
      } catch (cause) {
        const uncertain = cause instanceof TypeError || cause instanceof SyntaxError
          || cause instanceof RequestError && ([408, 502, 504].includes(cause.status)
            || cause.status >= 500 && !cause.hasServerMessage)
        if (!uncertain) throw cause

        // The proxy or browser can lose the response after the server saves the upload.
        progress('confirming')
        const started = performance.now()
        for (const offset of [0, 1500, 4000, 8000, 14000, 22000, 32000, 44000, 55000]) {
          const delay = offset - (performance.now() - started)
          if (delay > 0) await new Promise(resolve => setTimeout(resolve, delay))
          if (performance.now() - started >= 60000) break
          try {
            const track = await findUploadedTrack(song.uploadId)
            if (track) return track
          } catch (checkError) {
            if (checkError instanceof RequestError && (checkError.status === 401 || checkError.status === 403)) throw checkError
          }
        }
        const timeout = cause instanceof RequestError && cause.status === 504
        throw new UploadUnconfirmedError((timeout ? '上传网关超时。' : '上传连接异常。')
          + '暂未确认歌曲是否入库。再次提交会先查询本次上传记录。')
      }
    },
    async uploadCarouselImage(file, purpose) {
      const body = new FormData()
      body.set('file', file)
      const path = '/carousel/banner-images' + (purpose === 'track-cover' ? '?trackCover=true' : '')
      return (await call<{ id: string }>(path, 'POST', body)).id
    },
    carouselImageUrl: (id) => '/api/admin/carousel/banner-images/' + encodeURIComponent(id),
    save: (key: string, version: Version, layout: Layout) => call<Placement>(placement(key) + '/draft', 'PUT', { ...version, layout }),
    importBaseline: (key, revision, layout) => call<Placement>(placement(key) + '/import', 'POST', { expectedDraftRevision: revision, layout }),
    async publicationCheck(key, version, targetVersion) {
      const params = new URLSearchParams({
        expectedDraftRevision: String(version.expectedDraftRevision),
        expectedPublishedVersion: String(version.expectedPublishedVersion),
        ...(targetVersion == null ? {} : { targetVersion: String(targetVersion) }),
      })
      const review = await call<PublicationReview>(placement(key) + '/publication-check?' + params)
      return { ...review, invited: previewAudience(review.invited), guest: previewAudience(review.guest) }
    },
    publish: (key, version, requestId, targetVersion, confirmEmpty) => call<Release>(
      placement(key) + (targetVersion == null ? '/publish' : '/restore'), 'POST', { ...version, requestId, targetVersion, confirmEmpty }),
    history: (key, page = 0) => call<Release[]>(placement(key) + '/releases?page=' + page),
    payments: (q, status, page, purpose = 'credits', refund = '', issue = '') => {
      const query = new URLSearchParams({ q, status, page: String(page) })
      if (purpose === 'distribution') {
        query.set('refund', refund)
        if (issue) query.set('issue', issue)
      }
      return call<Payment[]>((purpose === 'distribution' ? '/distribution/payments?' : '/payments?') + query)
    },
    distributionTodos: () => call<DistributionTodos>('/distribution/todos'),
    distributionFinance: {
      detail: id => call<DistributionFinance>(distributionPayment(id)),
      request: (id, platform, reason, claimOnly) => call<DistributionFinance>(distributionPayment(id) + '/refunds', 'POST', { platform, reason, claimOnly }),
      review: (id, refundId, approve, note, receiptId) => call<DistributionFinance>(refundRequest(id, refundId) + '/review', 'PUT', { approve, note, receiptId }),
      confirm: (id, refundId, receiptId, simulate) => call<DistributionFinance>(refundRequest(id, refundId) + '/receipt', 'PUT', { receiptId, simulate }),
    },
    membershipFinance: {
      recovery: (kind, page) => call<{items: MembershipRecoveryCase[]; hasMore: boolean}>(membershipReviews + '/recovery?' + new URLSearchParams({kind,page:String(page)})),
      recover: body => call<void>(membershipReviews + '/recovery', 'PUT', body),
      list: (page, reviewed) => call<MembershipFinancePage>(membershipReviews + '?' + new URLSearchParams({
        page: String(page), reviewed: String(reviewed),
      })),
      history: invoice => call<MembershipFinanceReview[]>(membershipReview(invoice) + '/history'),
      review: (invoice, revision, note) => call<void>(membershipReview(invoice), 'PUT', { revision, note }),
    },
    failedDeliveries: page => call<FailedDeliveryPage>('/distribution/failed-deliveries?page=' + page),
    paymentTodos: () => call<PaymentTodos>('/distribution/payment-todos'),
    channels: () => call<ChannelSettings>('/distribution/channels'),
    saveChannels: (expectedRevision, channels) =>
      call<ChannelSettings>('/distribution/channels', 'PUT', { expectedRevision, channels }),
    distribution: (filters, page) => {
      const query = new URLSearchParams({ q: filters.q, platform: filters.platform, page: String(page) })
      if (filters.stage) query.set('stage', filters.stage)
      return call<DistributionPage>('/distribution/queue?' + query)
    },
    distributionOrder: (id) => call<Distribution>(order(id)),
    confirmDistributionArtwork: (id, body) => call<Distribution>(order(id) + '/artwork', 'POST', body),
    distributionLyrics: (id, submission) => call<import('./model').DistributionLyrics>(
      order(id) + '/lyrics?submission=' + submission),
    prepareDistributionLyrics: (id, submission) => call<import('./model').DistributionLyrics>(
      order(id) + '/lyrics/prepare?submission=' + submission, 'POST'),
    reviewDistribution: (id, revision, decision) => call<Distribution>(order(id) + '/review', 'PUT', { revision, ...decision }),
    updateDelivery: (id, revision, platform, update) => call<Distribution>(
      delivery(id, platform), 'PUT', { revision, ...update }),
    recordDeliveryReceipt: (id, revision, platform, receipt, internalNote) => call<Distribution>(
      delivery(id, platform) + '/receipt', 'PUT', { revision, receipt, internalNote }),
    deliveryMail: (id, platform, submission) => call<MailDraft>(
      delivery(id, platform) + '/mail-draft?' + new URLSearchParams({ submission: String(submission) })),
    deliveryPackageUrl: (id, platform, submission, includeEvidence) => '/api/admin' + delivery(id, platform) + '/package?'
      + new URLSearchParams({ submission: String(submission), includeEvidence: String(includeEvidence) }),
  }
}
