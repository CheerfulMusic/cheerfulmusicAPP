import type { SongManagementClient } from './song-management'
export type CarouselBanner = {
  desktopImage?: string | null; mobileImage?: string | null; jump?: 'SONG' | 'URL' | null
  url?: string | null; startsAt?: string | null; endsAt?: string | null
}
export type Ref = { source: 'SAMPLE' | 'PUBLIC_RELEASE' | 'UPLOADED' | 'EVENT'; id: string; version: number; group?: 'square' | 'wide' | null; artwork?: string | null; banner?: CarouselBanner | null; displayTitle?: string | null; coverImage?: string | null }
export type Track = { ref: Ref; title: string; artist: string; audio: string; cover: string; lyrics?: string | null; coverVersion?: string | null }
export type LibraryPage = { tracks: Track[]; hasMore: boolean; editable: boolean }
export type LibrarySong = {
  track: Track; revision: number; uploadedAt: string
  usage: { key: string; draft: boolean; published: boolean; publishedVersion: number }[]
}
export type AssetStatus = {
  oss: 'AVAILABLE' | 'MISSING' | 'NOT_CONFIGURED' | 'UNAVAILABLE'
  cdn: 'SIGNABLE' | 'NOT_CONFIGURED' | 'INVALID_PATH'
}
export type SongStorage = { audio: AssetStatus; cover: AssetStatus | null; checkedAt: string }
export type SongUpload = { uploadId: string; file: File; title: string; artist: string; lyrics: string }
export type SongUploadProgress = number | 'sending' | 'processing' | 'confirming'
export const trackSources: Record<Ref['source'], string> = { SAMPLE: '站内样曲', PUBLIC_RELEASE: '公开作品', UPLOADED: '运营上传', EVENT: '活动横幅' }
export type Layout = { enabled: boolean; items: Ref[]; publicItems?: Ref[] | null }
export type Placement = { key: string; revision: number; publishedVersion: number; draft: Layout }
export type Release = { key: string; version: number; actor: string; publishedAt: string; restoredFrom: number | null; layout: Layout }
export type ReleaseEntry = { ref: Ref; title: string; audio: string; cover: string; jump?: string | null; visible: boolean }
export type AudienceReview = { entries: ReleaseEntry[]; fallback: boolean; empty: boolean }
export type PublicationReview = {
  publishedVersion: number; targetVersion: number | null; enabled: boolean; checkedAt: string
  invited: AudienceReview | null; guest: AudienceReview | null; error: string | null
}
export type EditorialAudience = 'invited' | 'guest'
export type FrontPublication =
  | { status: 'loaded'; version: number; count: number; enabled: boolean; images?: { checked: number; failed: number } }
  | { status: 'fallback' | 'invite-required' | 'unavailable' }

export type Employee = { id: string; name: string; canEdit: boolean; canPublish: boolean; canViewPayments: boolean; canReviewDistribution: boolean; distributionAcceptance?: boolean; rbacManaged?: boolean; canManageStaff?: boolean; canManageChannels?: boolean; canReviewRefunds?: boolean; canViewContent?: boolean; canReviewImages?: boolean; canAdjustSongMetrics?: boolean; canRedeemSummitRewards?: boolean; canViewUserEntitlements?: boolean; canGrantUserCredits?: boolean; canGrantUserMembership?: boolean; canViewEntitlementAudit?: boolean; canViewSongs?: boolean; canDownloadSongs?: boolean; canProcessSongs?: boolean; canEditSongs?: boolean }
export type EntitlementKind = 'CREDITS' | 'MEMBERSHIP'
export type EntitlementReason = 'OPERATIONS' | 'COMPENSATION' | 'EVENT' | 'OTHER'
export type EntitlementInput = { kind: EntitlementKind; amount: number; plan: string | null; days: number; reason: EntitlementReason; note: string }
export type EntitlementUser = { id: string; name: string; email: string | null; balance: number; downloadBalance: number; paidUntil: string | null
  gift: { plan: string; startsAt: string; endsAt: string; active: boolean } | null
  billing: { autoRenew: boolean; pending: boolean; blocked: boolean; message: string } }
export type EntitlementPreview = { requestId: string; stateKey: string; input: EntitlementInput; user: EntitlementUser; balanceAfter: number; startsAt: string | null; endsAt: string | null }
export type EntitlementOperation = { requestId: string; actorId: string; actorName: string; ownerId: string; kind: EntitlementKind; amount: number; plan: string | null; days: number
  reason: EntitlementReason; note: string; balanceBefore: number; balanceAfter: number; startsAt: string | null; endsAt: string | null; createdAt: string }
export type EntitlementGrant = { requestId: string; input: EntitlementInput; stateKey: string }
export interface UserEntitlementsClient {
  search(q: string, page: number): Promise<{ items: EntitlementUser[]; hasMore: boolean }>
  detail(owner: string): Promise<EntitlementUser>
  preview(owner: string, input: EntitlementInput): Promise<EntitlementPreview>
  grant(owner: string, input: EntitlementGrant): Promise<EntitlementOperation>
  receipt(owner: string, requestId: string): Promise<EntitlementOperation>
  history(owner: string | undefined, page: number): Promise<{ items: EntitlementOperation[]; hasMore: boolean }>
}
export type SongMetricSource = 'RELEASE' | 'SHARE' | 'SAMPLE' | 'UPLOAD'
export type SongCounts = { plays: number; likes: number }
export type SongMetric = { source: SongMetricSource; id: string; title: string; ownerId: string | null; artist: string
  real: SongCounts; displayed: SongCounts; revision: number; adjusted: boolean }
export type SongMetricPage = { songs: SongMetric[]; hasMore: boolean }
export type SongMetricEdit = { revision: number; plays?: number; likes?: number; reset: boolean; reason: string }
export type SongMetricChange = { revision: number; actor: string; at: string; reason: string
  real: SongCounts; before: SongCounts; after: SongCounts }
const paymentMethods: Record<string, string> = {
  WECHAT_PAY: '微信支付', STRIPE_WECHAT_PAY: '微信支付',
  CARD: '银行卡', STRIPE_CARD: '银行卡', APPLE_PAY: 'Apple Pay', STRIPE_APPLE_PAY: 'Apple Pay',
  PAYPAL: 'PayPal', PAYPAL_LIVE: 'PayPal', PAYPAL_SANDBOX: 'PayPal',
}
export const paymentMethodName = (method: string) => paymentMethods[method.toUpperCase()] ?? '付款方式未记录'
export type Payment = { orderId: string; userId: string; channel: string; paymentMethod?: string | null; fundsStatus?: string | null; status: string; amount: number; currency: string; failureCode?: string | null; createdAt: string; refundStatus?: string | null; refundedAmount?: number | null; transactionId?: string | null }
export type DistributionFinance = {
  orderId: string; currency: string; paidMinor: number; refundedMinor: number; unallocatedMinor: number; refundStatus: string
  fundsStatus?: string
  fundsEvents?: { kind: string; resourceId: string; captureId: string; currency: string; affectedMinor: number; state: string
    lossMinor: number; withdrawalId: string | null; returnId: string | null; updatedAt: string }[]
  employeeId: string; canReview: boolean; localAcceptance: boolean
  attempts: { id: string; method: string; provider: string; currency: string; amountMinor: number; status: string
    failureCode: string | null; transactionId: string | null; createdAt: string; checkedAt: string | null }[]
  checks: { attemptId: string; source: string; result: string; failureCode: string | null; at: string }[]
  receipts: { id: string; provider: string; amountMinor: number; status: string; at: string }[]
  channels: { platform: string; amountMinor: number; refunded: boolean; canRequest: boolean; canAllocate?: boolean }[]
  requests: { id: string; platform: string; amountMinor: number; currency: string; status: string; reason: string
    requestedBy: string; requestedAt: string; reviewedBy: string | null; reviewedAt: string | null; reviewNote: string | null
    receiptId: string | null; receiptBy: string | null; receiptAt: string | null; resolvedAt: string | null }[]
}
export interface DistributionFinanceClient {
  detail(orderId: string): Promise<DistributionFinance>
  request(orderId: string, platform: string, reason: string, claimOnly?: boolean): Promise<DistributionFinance>
  review(orderId: string, refundId: string, approve: boolean, note: string, receiptId?: string): Promise<DistributionFinance>
  confirm(orderId: string, refundId: string, receiptId: string | null, simulate: boolean): Promise<DistributionFinance>
}
export type MembershipFinanceReview = { revision: number; employee: string; note: string; reviewedAt: string }
export type MembershipFinanceCase = {
  invoice: string; owner: string; intent: string; charge: string; environment: string; amountMinor: number
  refundMinor: number; refundReviewMinor: number; currency: string; disputeStatus: string; unfunded: boolean
  needsReview: boolean; revision: number; checkedAt: string; latestReview: MembershipFinanceReview | null
  disputes: { id: string; status: string; amountMinor: number }[]
}
export type MembershipFinancePage = { items: MembershipFinanceCase[]; hasMore: boolean }
export type MembershipRecoveryCase = { kind: string; id: string; provider: string; eventType: string; fingerprint: string; revision: number; owner: string; state: string; createdAt: string }
export type MembershipRecoveryRequest = Pick<MembershipRecoveryCase, 'kind' | 'id' | 'eventType' | 'fingerprint' | 'revision'> & { remoteId: string; note: string }
export interface MembershipFinanceClient {
  recovery?(kind: string, page: number): Promise<{items: MembershipRecoveryCase[]; hasMore: boolean}>
  recover?(body: MembershipRecoveryRequest): Promise<void>
  list(page: number, reviewed: boolean): Promise<MembershipFinancePage>
  history(invoice: string): Promise<MembershipFinanceReview[]>
  review(invoice: string, revision: number, note: string): Promise<void>
}
export type Review = 'DRAFT' | 'SUBMITTED' | 'NEEDS_CHANGES' | 'APPROVED' | 'REJECTED'
export type Progress = 'WAITING_REVIEW' | 'CHECKING' | 'DELIVERED' | 'LIVE' | 'FAILED'
export type DistributionStage = 'PAID_DRAFT' | 'SUBMITTED' | 'NEEDS_CHANGES' | 'TO_DELIVER' | 'APPROVED' | 'REJECTED' | 'PAYMENT_HOLD'
export const distributionTodoLabels = {
  SUBMITTED: '待人工审核', TO_DELIVER: '待投递', PAID_DRAFT: '已付款待填资料', NEEDS_CHANGES: '待补件',
} as const
export type DistributionTodoStage = keyof typeof distributionTodoLabels
export type DistributionTodos = { queues: Partial<Record<DistributionTodoStage, number>>; failedDeliveries: number }
export type FailedDelivery = { orderId: string; title: string; platform: string; reason: string | null; failedAt: string | null }
export type FailedDeliveryPage = { items: FailedDelivery[]; hasMore: boolean }
export const paymentIssueLabels = {
  CHECKOUT_UNKNOWN: '支付结果待核对', FUNDS_REVIEW: '资金事件待核对', FUNDS_LOST: '已核实本金损失', REFUND_FAILED: '退款失败', REFUND_OVERDUE: '退款处理中满 24 小时',
} as const
export type PaymentIssue = keyof typeof paymentIssueLabels
export type PaymentTodos = { CHECKOUT_UNKNOWN: number; REFUND_FAILED: number; REFUND_OVERDUE: number; FUNDS_REVIEW?: number; FUNDS_LOST?: number }

export type DistributionFilters = { q: string; stage: DistributionStage | ''; platform: string }
export type DistributionSummary = {
  id: string; userId: string; title: string; version: number | null; payment: string; review: Review
  stage: DistributionStage; currency: string | null; totalMinor: number | null; platformCount: number; artworkPending?: boolean
}
export type DistributionPage = { items: DistributionSummary[]; hasMore: boolean }
export const reviewChecks = {
  AUDIO: '已试听音频并核对录音版本', COVER: '已核对封面及平台要求',
  CREDITS: '已核对歌名、艺人和署名', RIGHTS: '已核对版权及授权证明', AI_DISCLOSURE: '已核对 AI 参与声明',
} as const
export const returnReasons = {
  AUDIO: '音频信息需确认', COVER: '封面需调整', METADATA: '歌曲信息或署名需补充',
  ARTIST_PROFILE: '艺人主页需核对', RIGHTS: '版权或授权证明不完整', AI_DISCLOSURE: 'AI 参与声明需补充', OTHER: '其他',
} as const
export const deliveryFailures = {
  EMAIL_SEND_FAILED: '邮件发送失败', PLATFORM_REJECTED: '平台拒绝', NO_RESPONSE: '未收到平台回复', OTHER: '其他',
} as const
export type ReviewCheck = keyof typeof reviewChecks
export type ReturnReason = keyof typeof returnReasons
export type DeliveryFailure = keyof typeof deliveryFailures
export type ReviewDetails = { checks: ReviewCheck[]; returnReasons: ReturnReason[]; internalNote: string; failure?: DeliveryFailure | null }
export type ReviewDecision = Omit<ReviewDetails, 'failure'> & { review: Review; note: string }
export type MailDraft = { recipient: string; subject: string; body: string }
export type DistributionAudit = {
  revision: number; at: string; staff: string; operator?: string | null; type: string; platform?: string | null
  note?: string | null; url?: string | null; recipient?: string | null; receipt?: string | null; sentAt?: string | null
  details?: ReviewDetails | null
}
export type Channel = { id: string; enabled: boolean; priceMinor: number; recipient: string; usdPriceMinor?: number | null }
export type ChannelSettings = { revision: number; channels: Channel[]; updatedBy: string | null; updatedAt: string | null }
export const channelNames: Record<string, string> = {
  spotify: 'Spotify', apple: 'Apple Music', youtube: 'YouTube Music', amazon: 'Amazon Music',
  qq: 'QQ音乐', tiktok: 'TikTok', netease: '网易云音乐', kugou: '酷狗音乐', kuwo: '酷我音乐', huawei: '华为音乐', qishui: '汽水音乐',
}
export const channelName = (id: string) => channelNames[id] ?? id

export type DeliveryUpdate = { progress: Progress; note: string; url: string; recipient: string; receipt: string; sentAt?: string
  internalNote?: string; failure?: DeliveryFailure }
export function orderLink(area: 'distribution' | 'payments', id: string, options: { platform?: string; stage?: string } = {}) {
  const query = new URLSearchParams({ order: id })
  if (options.platform) query.set('channel', options.platform)
  if (options.stage) query.set('stage', options.stage)
  return '#' + area + '?' + query
}
export const distributionQueueLink = (stage: string) => stage ? '#distribution?stage=' + encodeURIComponent(stage) : '#distribution'
export type DistributionDraft = { title: string; artist: string; applicant: string; language: string; genre: string; lyricist: string; composer: string
  email: string; country: string; explicit: boolean | null; requestedDate: string; rights: string; coverRights: string
  recordingOwner: string; compositionOwner: string; authorizationVersion: string; aiUses: string[]
  applicantGender?: string; hasArtistProfiles?: boolean | null; artistProfileUrls?: Record<string, string> }
export type SubmissionComparison = {
  previousRevision: number; previousDraft: DistributionDraft; coverChanged: boolean; evidenceChanged: boolean
  previousCover: boolean; previousEvidence: boolean
}
export type DistributionLyrics = { status: string; canPrepare: boolean; downloadUrl: string | null }
export type Distribution = {
  id: string; userId: string; revision: number; payment: string; review: Review; stage: DistributionStage | null
  fundsForDelivery?: boolean
  artworkPending?: boolean; originalArtwork?: string | null; workArtwork?: string | null; finalArtwork?: string | null
  finalArtworkRights?: string | null; finalArtworkAi?: boolean | null
  reviewNote?: string | null; audio: string | null; cover?: string | null; evidence?: string | null
  recording: { title: string; version: number | null }
  draft: DistributionDraft | null; submissionRevision?: number | null; comparison?: SubmissionComparison | null
  platforms: { id: string; progress: Progress; note: string | null; url: string | null; recipient: string; refunded?: boolean }[]
  history: DistributionAudit[]
}
export type Version = { expectedDraftRevision: number; expectedPublishedVersion: number }
export type PendingTextReview = {
  id: string; owner: string; target: string; version: number; text: string; createdAt: string; labels?: string
  kind: 'ARTIST_NAME' | 'ARTIST_BIO' | 'SONG_TITLE' | 'SONG_DESCRIPTION' | 'ALBUM_TITLE' | 'ALBUM_DESCRIPTION' | 'SONG_STORY'
}
export type PendingImageReview = {
  id: string; owner: string; target: string; createdAt: string; labels?: string
  status?: 'PENDING' | 'PROCESSING'
  kind: 'PROFILE_AVATAR' | 'PROFILE_COVER' | 'SONG_COVER' | 'DISTRIBUTION_COVER' | 'ALBUM_COVER'
}
export type ChannelSnapshot = {
  status: 'available' | 'not_configured' | 'unavailable'
  metrics: {
    channel: string; metric: string; unit: string; source: 'manual' | 'vendor' | 'prometheus'
    maxAgeSeconds: number; value: number | null; observedAt: string | null; collectionFailed: boolean
    rechargeBelow?: number | null
    onlineState?: 'enabled' | 'disabled' | 'unverified'
    onlineCheckedAt?: string | null
  }[]
}
export interface OperationsClient {
  songManagement?: SongManagementClient
  channelMonitoring?(): Promise<ChannelSnapshot>
  userEntitlements?: UserEntitlementsClient
  access?: AccessClient
  summitRewards?: {
    overview(): Promise<SummitRewardOverview>
    lookup(code: string): Promise<SummitReward>
    redeem(rewardId: string, code: string, requestId: string): Promise<SummitReward>
  }
  session(): Promise<Employee>
  renewSession?(): Promise<Employee>
  logout(): Promise<void>
  textReviews?(): Promise<PendingTextReview[]>
  decideTextReview?(id: string, approve: boolean, note: string): Promise<void>
  imageReviews?(): Promise<PendingImageReview[]>
  imageReviewPreview?(id: string): string
  decideImageReview?(id: string, approve: boolean, note: string): Promise<void>
  songMetrics?(source: SongMetricSource, q: string, owner: string, page: number): Promise<SongMetricPage>
  editSongMetric?(source: SongMetricSource, id: string, edit: SongMetricEdit): Promise<SongMetric>
  songMetricHistory?(source: SongMetricSource, id: string, page: number): Promise<SongMetricChange[]>
  songLibrary?: {
    search(q: string, page: number): Promise<LibraryPage>
    detail(id: string): Promise<LibrarySong>
    storage(id: string): Promise<SongStorage>
    save(id: string, revision: number, lyrics: string, cover?: File): Promise<LibrarySong>
  }
  placements(): Promise<Placement[]>
  search(query: string, placement?: string): Promise<Track[]>
  resolve(refs: Ref[]): Promise<Track[]>
  uploadSong?(song: SongUpload, progress: (state: SongUploadProgress) => void, retry: boolean): Promise<Track>
  uploadCarouselImage(file: File, purpose?: 'track-cover'): Promise<string>
  carouselImageUrl(id: string): string
  save(key: string, version: Version, layout: Layout): Promise<Placement>
  importBaseline(key: string, revision: number, layout: Layout): Promise<Placement>
  captureExample?(key: string): Layout
  publicationCheck?(key: string, version: Version, targetVersion?: number): Promise<PublicationReview>
  publish(key: string, version: Version, requestId: string, targetVersion?: number, confirmEmpty?: boolean): Promise<Release>
  history(key: string, page?: number): Promise<Release[]>
  payments(query: string, status: string, page: number, purpose?: 'credits' | 'distribution', refund?: string, issue?: PaymentIssue | ''): Promise<Payment[]>
  distributionFinance?: DistributionFinanceClient
  membershipFinance?: MembershipFinanceClient
  distributionTodos(): Promise<DistributionTodos>
  failedDeliveries(page: number): Promise<FailedDeliveryPage>
  paymentTodos(): Promise<PaymentTodos>
  channels(): Promise<ChannelSettings>
  saveChannels(revision: number, channels: Channel[]): Promise<ChannelSettings>
  distribution(filters: DistributionFilters, page: number): Promise<DistributionPage>
  distributionOrder(id: string): Promise<Distribution>
  confirmDistributionArtwork?(id: string, body: FormData): Promise<Distribution>
  distributionLyrics?(id: string, submission: number): Promise<DistributionLyrics>
  prepareDistributionLyrics?(id: string, submission: number): Promise<DistributionLyrics>
  reviewDistribution(id: string, revision: number, decision: ReviewDecision): Promise<Distribution>
  updateDelivery(id: string, revision: number, platform: string, update: DeliveryUpdate): Promise<Distribution>
  recordDeliveryReceipt(id: string, revision: number, platform: string, receipt: string, internalNote: string): Promise<Distribution>
  deliveryMail(id: string, platform: string, submission: number): Promise<MailDraft>
  deliveryPackageUrl?(id: string, platform: string, submission: number, includeEvidence: boolean): string
}

export const shelves: Record<string, string> = {
  mandopop: '华语流行', electronic: '电子', 'global-pop': '欧美流行', 'hip-hop-rnb': '嘻哈与 R&B',
  christmas: '圣诞', folk: '华语民谣', rock: '独立摇滚', 'jazz-soul': '爵士与灵魂乐',
}

export function slotLabel(key: string): string {
  if (key === 'discover.vocal') return '真人演唱'
  if (key === 'summit.new-york') return 'Sounds of New York'
  if (key === 'discover.featured') return '青风推荐'
  if (key === 'discover.carousel') return '广场轮播'
  const parts = key.split('.')
  const name = shelves[parts[2] ?? ''] ?? key
  return parts[0] === 'home' ? `首页 · ${name}` : parts[1] === 'genre' ? `风格区 · ${name}` : name
}

export const PUBLIC_EDITORIAL_ORIGIN = 'https://cheerfulmusic.com'

const publishedSongMedia = /^\/api\/public\/artists\/[\w-]+\/songs\/[\w-]+\/\d+\/(?:cover|audio)(?:[?#]|$)/
const publicSummitMedia = /^\/media\/recommendations\/nyc-summit-[a-z0-9-]+-[a-f0-9]{12}-(?:cover\.jpg|original\.mp3)(?:[?#]|$)/
const publicEditorialMedia = /^\/api\/public\/editorial\/(?:banner-images\/[\w-]+|uploads\/[\w-]+\/(?:cover|audio))(?:[?#]|$)/
const publicEventMedia = /^\/brand\/events\/[a-z0-9/-]+\.(?:webp|jpg|png)(?:[?#]|$)/

export function publicSongMediaUrl(path: string, hostname: string, origin = PUBLIC_EDITORIAL_ORIGIN) {
  if (['localhost', '127.0.0.1', '[::1]'].includes(hostname)) return path
  return publishedSongMedia.test(path) || publicSummitMedia.test(path) || publicEditorialMedia.test(path) || publicEventMedia.test(path) ? new URL(path, origin).href : path
}

export const refKey = (ref: Ref) => `${ref.source}:${ref.id}:${ref.version}`
export const placementRefKey = (ref: Ref) => refKey(ref) + ':' + (ref.group ?? 'square')

export function layoutHasVisibleItems(layout: Layout, now = Date.now()) {
  return layout.enabled && layout.items.some(({ banner }) =>
    (!banner?.startsAt || Date.parse(banner.startsAt) <= now) && (!banner?.endsAt || Date.parse(banner.endsAt) > now))
}

const bannerSignature = (banner?: CarouselBanner | null) => JSON.stringify([
  banner?.desktopImage ?? null, banner?.mobileImage ?? null, banner?.jump ?? null,
  banner?.url ?? null, banner?.startsAt ?? null, banner?.endsAt ?? null,
])

export function layoutDiff(base: Layout, next: Layout) {
  const originals = new Map(base.items.map(item => [placementRefKey(item), item]))
  const before = new Set(originals.keys())
  const after = new Set(next.items.map(placementRefKey))
  const displayOrder = (items: Ref[]) => [...items.filter(item => item.group !== 'wide'), ...items.filter(item => item.group === 'wide')]
  const beforeShared = displayOrder(base.items).filter(item => after.has(placementRefKey(item))).map(placementRefKey)
  const afterShared = displayOrder(next.items).filter(item => before.has(placementRefKey(item))).map(placementRefKey)
  const originalIndex = new Map(beforeShared.map((key, index) => [key, index]))
  return {
    enabledChanged: base.enabled !== next.enabled,
    bannerChanged: next.items.filter(item => {
      const original = originals.get(placementRefKey(item))
      return !!original && ((item.artwork ?? null) !== (original.artwork ?? null)
        || bannerSignature(item.banner) !== bannerSignature(original.banner))
    }),
    displayChanged: next.items.filter(item => {
      const original = originals.get(placementRefKey(item))
      return !!original && ((item.displayTitle ?? null) !== (original.displayTitle ?? null)
        || (item.coverImage ?? null) !== (original.coverImage ?? null))
    }),
    added: next.items.filter(item => !before.has(placementRefKey(item))),
    removed: base.items.filter(item => !after.has(placementRefKey(item))),
    reordered: next.items.filter(item => {
      const key = placementRefKey(item)
      const index = originalIndex.get(key)
      return index !== undefined && afterShared[index] !== key
    }),
  }
}

export const placementVersion = (placement: Placement): Version => ({
  expectedDraftRevision: placement.revision, expectedPublishedVersion: placement.publishedVersion,
})

export function move<T>(items: readonly T[], from: number, to: number): T[] {
  if (!Number.isInteger(from) || !Number.isInteger(to) || from < 0 || to < 0 || from >= items.length || to >= items.length)
    return [...items]
  const result = [...items]
  const [item] = result.splice(from, 1)
  result.splice(to, 0, item!)
  return result
}

export type AccessEmployee = { id: string; name: string; active: boolean; revision: number | null; roles: string[]; direct: string[]; username?: string | null }
export type AccessRole = { id: string; name: string; revision: number; permissions: string[] }
export type AccessSnapshot = { employees: AccessEmployee[]; roles: AccessRole[]; permissions: string[]; passwordAccountsEnabled?: boolean }
export type StaffLogin = { username: string; password: string } | { issuer: string; subject: string }
export type AuditPage = { items: { id: number; actorName: string; action: string; before: string | null; after: string; at: string }[]; hasMore: boolean }
export interface AccessClient {
  list(): Promise<AccessSnapshot>
  saveEmployee(value: AccessEmployee, login: StaffLogin, newPassword?: string): Promise<AccessEmployee>
  saveRole(value: AccessRole): Promise<AccessRole>
  audit(page: number): Promise<AuditPage>
}

export type SummitReward = {
  state: 'AWARDED' | 'CLAIMED' | 'SOLD_OUT'
  id: string; badgeNumber: string; workId: string; songTitle: string
  awardedAt: string; claimedAt: string | null; claimedBy: string | null; claimOpen: boolean
}
export type SummitRewardOverview = {
  capacity: number; issued: number; pending: number; claimed: number; remaining: number; rewards: SummitReward[]
}
