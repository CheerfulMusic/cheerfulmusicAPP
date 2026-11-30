import { publicSongMediaUrl } from './model'
import brandCover from '../../Qingfeng_AI_Music_VUE/public/media/brand-cover-light.svg?url'
import type { AccessEmployee, AccessRole, AccessSnapshot, AudienceReview, AuditPage } from './model'
import type { ChannelSettings, Distribution, DistributionFinance, DistributionPage, DistributionTodos, Employee, FailedDeliveryPage, Layout, LibraryPage, LibrarySong, MailDraft, OperationsClient, Payment, PaymentTodos, PendingImageReview, Placement, PublicationReview, Ref, Release, SongMetric, SongMetricChange, SongMetricPage, SongStorage, Track, Version } from './model'

export class RequestError extends Error {
  constructor(readonly status: number, message: string) { super(message) }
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
      const error = await response.json().catch(() => null)
      const fallback = response.status === 401 ? '请重新登录' : response.status === 403 ? '当前账号没有操作权限'
        : response.status === 409 ? '栏目版本已更新，请重新加载'
        : response.status === 413 ? '上传文件太大' : '请求失败，请重试'
      throw new RequestError(response.status, error?.message || fallback)
    }
    if (response.status === 204 || method === 'POST' && path === '/auth/logout') return undefined as T
    return response.json() as Promise<T>
  }

  const placement = (key: string) => '/placements/' + encodeURIComponent(key)
  const order = (id: string) => '/distribution/orders/' + encodeURIComponent(id)
  const delivery = (id: string, platform: string) => order(id) + '/platforms/' + encodeURIComponent(platform)
  const distributionPayment = (id: string) => '/distribution/payments/' + encodeURIComponent(id)
  const refundRequest = (id: string, refundId: string) => distributionPayment(id) + '/refunds/' + encodeURIComponent(refundId)
  const metric = (source: string, id: string) => '/song-metrics/' + source + '/' + encodeURIComponent(id)
  const review = (id: string) => '/image-reviews/' + encodeURIComponent(id)
  const librarySong = (id: string) => '/catalog/library/' + encodeURIComponent(id)
  const previewUrl = (path: string) => publicSongMediaUrl(path, window.location.hostname,
    import.meta.env.VITE_EDITORIAL_SOURCE_ORIGIN || undefined)
  function previewMedia<T extends { cover: string; audio: string }>(track: T): T {
    return { ...track, cover: track.cover === '/media/brand-cover-light.svg' ? brandCover : previewUrl(track.cover),
      audio: previewUrl(track.audio) }
  }
  const previewAudience = (audience: AudienceReview | null) =>
    audience && { ...audience, entries: audience.entries.map(previewMedia) }
  return {
    async session() {
      const session = await call<{ employee: Employee; csrfToken: string; distributionAcceptance?: boolean }>('/session')
      csrf = session.csrfToken
      return { ...session.employee, distributionAcceptance: session.distributionAcceptance }
    },
    logout: () => call<void>('/auth/logout', 'POST'),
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
    imageReviews: () => call<PendingImageReview[]>('/image-reviews'),
    imageReviewPreview: id => '/api/admin' + review(id) + '/preview',
    decideImageReview: (id, approve, note) => call<void>(review(id), 'PUT', { approve, note }),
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
    async uploadSong(song) {
      const body = new FormData()
      for (const [key, value] of Object.entries(song)) body.set(key, value)
      try {
        return await call<Track>('/catalog/uploads', 'POST', body)
      } catch (cause) {
        const uncertain = cause instanceof TypeError || cause instanceof SyntaxError
          || cause instanceof RequestError && (cause.status === 408 || cause.status >= 500)
        if (!uncertain) throw cause

        // The proxy or browser can lose the response after the server saves the upload.
        const signal = AbortSignal.timeout(5000)
        for (const delay of [0, 500, 1200]) {
          if (delay) await new Promise(resolve => setTimeout(resolve, delay))
          if (signal.aborted) break
          try {
            const { track } = await call<LibrarySong>(librarySong(song.uploadId), 'GET', undefined, signal)
            if (track?.ref.source === 'UPLOADED' && track.ref.id === song.uploadId) return track
          } catch (checkError) {
            if (checkError instanceof RequestError && checkError.status === 401) throw checkError
          }
        }
        throw cause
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
      request: (id, platform, reason) => call<DistributionFinance>(distributionPayment(id) + '/refunds', 'POST', { platform, reason }),
      review: (id, refundId, approve, note) => call<DistributionFinance>(refundRequest(id, refundId) + '/review', 'PUT', { approve, note }),
      confirm: (id, refundId, receiptId, simulate) => call<DistributionFinance>(refundRequest(id, refundId) + '/receipt', 'PUT', { receiptId, simulate }),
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
