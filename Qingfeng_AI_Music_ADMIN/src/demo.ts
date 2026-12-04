import type { ChannelSettings, Distribution, DistributionSummary, OperationsClient, Payment, Placement, Release, Track, Version } from './model'
import { channelName, distributionTodoLabels, layoutHasVisibleItems, refKey, shelves, type DistributionTodoStage } from './model'
import coast from '../../Qingfeng_AI_Music_VUE/src/assets/discover/editorial-coast.webp?url'
import night from '../../Qingfeng_AI_Music_VUE/src/assets/discover/song-covers/after-midnight.webp?url'
import dream from '../../Qingfeng_AI_Music_VUE/src/assets/discover/song-covers/dream-wings.webp?url'
import previewAudio from '../../Qingfeng_AI_Music_VUE/public/media/sample-ocean-travel-v2-preview-128.mp3?url'
import { domesticPlatforms, overseasPlatforms } from '../../Qingfeng_AI_Music_VUE/src/modules/distribution/platforms'
import twilight from '../../Qingfeng_AI_Music_VUE/src/assets/discover/song-covers/summer-on-repeat.webp?url'
import { vocalPerformanceRows } from '../../Qingfeng_AI_Music_VUE/src/modules/artist/model/vocal-performances'
import summitRecordings from '../../Qingfeng_AI_Music_VUE/src/modules/music-events/new-york-recordings.json'

const tracks: Track[] = [
  { ref: { source: 'SAMPLE', id: 'after-midnight', version: 0 }, title: 'AFTER MIDNIGHT', artist: 'Cheerful Music', cover: night, audio: '/media/sample-after-midnight-v1-preview-128.mp3' },
  { ref: { source: 'SAMPLE', id: 'meng-de-chi-bang', version: 0 }, title: '梦的翅膀受了伤', artist: 'Cheerful Music', cover: dream, audio: '/media/sample-meng-de-chi-bang-v1-preview-128.mp3' },
  { ref: { source: 'SAMPLE', id: 'summer-on-repeat', version: 0 }, title: 'Summer on Repeat', artist: 'Cheerful Music', cover: twilight, audio: '/media/recommendations/summer-on-repeat-68e4b531c543-preview-128.mp3' },
  { ref: { source: 'SAMPLE', id: 'travel', version: 0 }, title: '去有海风的地方', artist: 'Cheerful Music', cover: coast, audio: previewAudio },
]
const playlistIds = Object.keys(shelves).slice(0, 4)
const summitKey = 'summit.new-york'
const summitTracks: Track[] = summitRecordings.map(({ id, title, credit, audio, cover }) => ({
  ref: { source: 'SAMPLE', id, version: 0 }, title, artist: credit, audio, cover,
}))
const vocalTracks: Track[] = vocalPerformanceRows.map(({track}) => ({ ref: {source: 'SAMPLE', id: track.id, version: 0}, title: track.title, artist: '', audio: track.audio, cover: track.cover }))
const keys = ['discover.vocal', 'discover.featured', 'discover.carousel', summitKey, ...[...playlistIds, 'christmas'].map(id => 'discover.playlist.' + id),
  ...['electronic', 'global-pop', 'folk', 'rock', 'jazz-soul'].map(id => 'discover.genre.' + id),
  ...playlistIds.map(id => 'home.trending.' + id)]
const storageKey = 'qf-admin-local-editorial-v1'
const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value))
type Recordings = Record<string, (Release & { requestId: string })[]>

export function demoClient(): OperationsClient {
  const bannerImages = new Map<string, string>()
  let placements: Placement[] = keys.map((key) => ({
    key, revision: 0, publishedVersion: 0,
    draft: { enabled: true, items: key === 'discover.featured' ? tracks.slice(0, 3).map(track => track.ref) : [] },
  }))
  let releases: Recordings = {}
  try {
    const saved = localStorage.getItem(storageKey)
    if (saved) ({ placements, releases } = JSON.parse(saved))
  } catch { /* Preview remains usable without browser storage. */ }
  if (!placements.some(row => row.key === summitKey))
    placements.push({ key: summitKey, revision: 0, publishedVersion: 0, draft: { enabled: true, items: [] } })

  if (!placements.some(row => row.key === 'discover.vocal')) placements.push({ key: 'discover.vocal', revision: 0, publishedVersion: 0, draft: { enabled: true, items: [] } })
  const channelKey = 'qf-admin-local-channels-v1'
  let settings: ChannelSettings = { revision: 0, updatedBy: null, updatedAt: null,
    channels: [...domesticPlatforms, ...overseasPlatforms]
      .map(id => ({ id, enabled: true, priceMinor: domesticPlatforms.includes(id) ? 3000 : 4000, recipient: '' })) }
  try {
    const stored = localStorage.getItem(channelKey)
    if (stored) {
      settings = JSON.parse(stored)
      settings.channels = settings.channels.filter(channel => domesticPlatforms.includes(channel.id) || overseasPlatforms.includes(channel.id))
    }
  } catch { /* Preview remains usable without browser storage. */ }

  const demoOrders: Distribution[] = [{
    id: 'DEMO-GD-00217', userId: '演示用户 A', revision: 1, payment: 'PAID',
    review: 'SUBMITTED', stage: 'SUBMITTED', audio: previewAudio, cover: coast, history: [],
    recording: { title: '去有海风的地方', version: 1 },
    draft: { title: '去有海风的地方', artist: '渠道演示', applicant: '示例音乐工作室', language: 'zh', genre: 'pop',
      email: 'artist@example.test', country: '中国', explicit: false, requestedDate: '2026-12-18', rights: 'owned', coverRights: 'owned',
      lyricist: '示例作词人', composer: '示例作曲人', recordingOwner: '示例音乐工作室', compositionOwner: '示例词曲权利人',
      authorizationVersion: 'demo-v1', aiUses: ['production', 'artwork'] },
    platforms: ['spotify', 'apple', 'qq'].map(id => ({ id, progress: 'WAITING_REVIEW', note: '', url: '',
      recipient: id + '@example.test' })),
  }]
  demoOrders.push({ ...clone(demoOrders[0]!), id: 'DEMO-GD-00218', review: 'APPROVED', stage: 'APPROVED',
    platforms: [
      { id: 'spotify', progress: 'LIVE', note: '', url: 'https://example.test/track', recipient: 'spotify@example.test' },
      { id: 'apple', progress: 'FAILED', note: '平台要求补齐封面来源说明', url: '', recipient: 'apple@example.test' },
    ],
    history: [{ type: 'FAILED', revision: 1, at: new Date(Date.now() - 4_500_000).toISOString(), staff: 'local-preview', platform: 'apple' }],
  })
  const failed = () => demoOrders.filter(item => item.review === 'APPROVED' && item.payment === 'PAID')
    .flatMap(item => item.platforms.filter(platform => platform.progress === 'FAILED').map(platform => ({
      orderId: item.id, title: item.draft?.title ?? item.recording.title, platform: platform.id, reason: platform.note,
      failedAt: item.history.find(row => row.type === 'FAILED' && row.platform === platform.id)?.at ?? null,
    })))

  const payments: Payment[] = [
    { orderId: 'DEMO-PAY-00002', userId: '演示用户 A', channel: '示例渠道', status: 'PAID', amount: 150, currency: 'CNY', createdAt: '2026-11-25T09:00:00Z' },
    { orderId: 'DEMO-PAY-00001', userId: '演示用户 B', channel: '示例渠道', status: 'FAILED', amount: 50, currency: 'CNY', failureCode: 'DEMO_DECLINED', createdAt: '2026-11-25T08:00:00Z' },
  ]
  const distributionPayments: Payment[] = [{
    orderId: 'DEMO-GD-00217', userId: '演示用户 A', channel: 'STRIPE_WECHAT_PAY',
    status: 'PAID', amount: 150, currency: 'CNY', refundStatus: 'NONE', refundedAmount: 0, createdAt: '2026-11-25T08:00:00Z',
  }]
  function order(id: string, revision?: number) {
    const item = demoOrders.find(entry => entry.id === id)
    if (!item || (revision !== undefined && item.revision !== revision)) throw new Error('发行申请已变化，请刷新')
    return item
  }

  function persist() { try { localStorage.setItem(storageKey, JSON.stringify({ placements, releases })) } catch {} }
  function check(key: string, version: Version) {
    const row = placements.find(row => row.key === key)
    if (!row || row.revision !== version.expectedDraftRevision || row.publishedVersion !== version.expectedPublishedVersion)
      throw new Error('栏目版本已变化，请重新加载')
    return row
  }
  return {
    async session() { return { id: 'local-preview', name: '内容运营', canEdit: true, canPublish: true, canViewPayments: true, canReviewDistribution: true } },
    async logout() {},
    async uploadCarouselImage(file) {
      const id = crypto.randomUUID()
      bannerImages.set(id, URL.createObjectURL(file))
      return id
    },
    carouselImageUrl(id) { return bannerImages.get(id) ?? '' },
    async placements() { return clone(placements) },
    async search(q, placement) { return (placement === summitKey ? summitTracks : placement === 'discover.vocal' ? vocalTracks : tracks)
      .filter(track => track.title.toLocaleLowerCase().includes(q.toLocaleLowerCase())) },
    async resolve(refs) { return [...tracks, ...summitTracks, ...vocalTracks].filter(track => refs.some(ref => refKey(ref) === refKey(track.ref))) },
    async save(key, version, layout) {
      const row = check(key, version)
      row.draft = clone(layout); row.revision++
      persist()
      return clone(row)
    },
    captureExample(key) {
      if (key === 'discover.vocal') return { enabled: true, items: vocalTracks.map(track => track.ref) }
      if (key === summitKey) return { enabled: true, items: summitTracks.map(track => track.ref) }
      const sample = tracks.slice(0, key === 'discover.carousel' ? 3 : 5).map(track => track.ref)
      return { enabled: true, items: sample }
    },
    async importBaseline(key, revision, layout) {
      const row = check(key, { expectedDraftRevision: revision, expectedPublishedVersion: 0 })
      const history = releases[key] ??= []
      if (history.some(record => record.version === 0)) throw new Error('接管前快照已保存')
      history.push({ key, version: 0, actor: 'local-preview', publishedAt: new Date().toISOString(),
        restoredFrom: null, requestId: crypto.randomUUID(), layout: clone(layout) })
      row.draft = clone(layout)
      row.revision++
      persist()
      return clone(row)
    },
    async publish(key, version, requestId, targetVersion, confirmEmpty) {
      const row = check(key, version)
      const history = releases[key] ??= []
      const layout = targetVersion == null ? row.draft : history.find(record => record.version === targetVersion)?.layout
      if (!row.publishedVersion && !history.some(record => record.version === 0)) throw new Error('请先导入前台现有内容')
      if (!layout) throw new Error('历史版本不存在')
      if (!layoutHasVisibleItems(layout) && !confirmEmpty) throw new Error('请确认停止展示栏目')
      const record = { key, actor: 'local-preview', publishedAt: new Date().toISOString(), version: ++row.publishedVersion,
        restoredFrom: targetVersion ?? null, requestId, layout: clone(layout) }
      row.revision++
      history.unshift(record)
      persist()
      return clone(record)
    },
    async history(key) { return clone(releases[key] ?? []) },
    async distributionTodos() {
      const queues = Object.fromEntries(Object.keys(distributionTodoLabels).map(stage =>
        [stage, demoOrders.filter(item => item.stage === stage).length])) as Record<DistributionTodoStage, number>
      return { queues, failedDeliveries: failed().length }
    },
    async failedDeliveries(page) { return { items: page ? [] : failed(), hasMore: false } },
    async paymentTodos() { return { CHECKOUT_UNKNOWN: 0, REFUND_FAILED: 0, REFUND_OVERDUE: 0 } },
    async payments(q, status, page, purpose, refund, issue) {
      if (issue) return []
      const source = purpose === 'distribution' ? distributionPayments : payments
      return page === 0 ? source.filter(row => (!status || row.status === status) && (!refund || row.refundStatus === refund)
        && (!q || [row.orderId, row.userId].includes(q))) : []
    },
    async distribution(filters, page) {
      const q = filters.q.toLocaleLowerCase()
      const items = page ? [] : demoOrders.filter(item =>
        (!q || [item.id, item.userId, item.recording.title].some(value => value.toLocaleLowerCase().includes(q)))
        && (!filters.stage || item.stage === filters.stage || (filters.stage === 'APPROVED' && item.stage === 'TO_DELIVER'))
        && (!filters.platform || item.platforms.some(platform => platform.id === filters.platform
          && (filters.stage !== 'TO_DELIVER' || platform.progress === 'CHECKING'))))
        .map((item): DistributionSummary => ({ id: item.id, userId: item.userId, title: item.recording.title, version: 1,
          payment: item.payment, review: item.review, stage: item.stage ?? 'SUBMITTED', currency: 'CNY',
          totalMinor: 15000, platformCount: item.platforms.length }))
      return { items, hasMore: false }
    },
    async channels() { return clone(settings) },
    async saveChannels(revision, channels) {
      if (revision !== settings.revision) throw new Error('发行渠道配置已更新，请重新读取。')
      settings = { revision: revision + 1, channels: clone(channels), updatedBy: 'local-preview', updatedAt: new Date().toISOString() }
      try { localStorage.setItem(channelKey, JSON.stringify(settings)) } catch { /* Use this session’s settings. */ }
      return clone(settings)
    },
    async distributionOrder(id) { return clone(order(id)) },
    async reviewDistribution(id, revision, { review, note, checks, returnReasons, internalNote }) {
      const item = order(id, revision)
      if (review === 'DRAFT' || review === 'SUBMITTED') throw new Error('请选择审核结论')
      item.revision++; item.review = review; item.reviewNote = note
      item.stage = review === 'APPROVED' ? 'TO_DELIVER' : review
      if (review === 'APPROVED') item.platforms.forEach(platform => { platform.progress = 'CHECKING' })
      item.history.unshift({ revision: item.revision, at: new Date().toISOString(), staff: 'local-preview',
        operator: '内容运营', type: review, note, details: { checks, returnReasons, internalNote } })
      return clone(item)
    },
    async updateDelivery(id, revision, platform, { progress, note, url, recipient, receipt, sentAt, internalNote, failure }) {
      const item = order(id, revision)
      const target = item.platforms.find(entry => entry.id === platform)
      if (!target) throw new Error('发行平台不存在')
      if (progress === 'LIVE' && !url.startsWith('https://')) throw new Error('请填写 HTTPS 上架链接')
      if (progress === 'DELIVERED' && !recipient.includes('@')) throw new Error('请填写投递收件邮箱')
      Object.assign(target, { progress, note, url })
      item.revision++
      item.stage = item.platforms.some(entry => entry.progress === 'CHECKING') ? 'TO_DELIVER' : 'APPROVED'
      item.history.unshift({ revision: item.revision, at: new Date().toISOString(), staff: 'local-preview',
        operator: '内容运营', type: progress, platform, note, url, recipient: progress === 'DELIVERED' ? recipient : '', receipt, sentAt,
        details: { checks: [], returnReasons: [], internalNote: internalNote ?? '', failure } })
      return clone(item)
    },
    async deliveryMail(id, platform) {
      const item = order(id)
      return { recipient: item.platforms.find(row => row.id === platform)?.recipient ?? '',
        subject: '[' + channelName(platform) + '] 发行申请 ' + id,
        body: '请协助处理 ' + (item.draft?.title ?? item.recording.title) + ' 的发行申请。' }
    },
    async recordDeliveryReceipt(id, revision, platform, receipt, internalNote) {
      const item = order(id, revision)
      item.revision++
      item.history.unshift({ revision: item.revision, at: new Date().toISOString(), staff: 'local-preview',
        operator: '内容运营', type: 'RECEIPT', platform, receipt, details: { checks: [], returnReasons: [], internalNote } })
      return clone(item)
    },
  }
}
