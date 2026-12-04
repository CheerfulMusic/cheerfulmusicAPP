<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { deliveryFailures, distributionQueueLink, distributionTodoLabels, orderLink, returnReasons, reviewChecks } from './model'
import type { DeliveryFailure, Distribution, DistributionFilters, DistributionStage, DistributionSummary, MailDraft,
  OperationsClient, Progress, ReturnReason, Review, ReviewCheck } from './model'
import { RequestError } from './client'
import { channelName as channel, channelNames } from './model'
import DistributionSubmission from './DistributionSubmission.vue'
import DistributionArtworkReview from './DistributionArtworkReview.vue'
import DistributionSubmissionDiff from './DistributionSubmissionDiff.vue'
import DistributionLyricsDownload from './DistributionLyricsDownload.vue'
import { AudioDownloadError, fetchAudioDownload } from './audio-download'

const props = defineProps<{ client: OperationsClient; orderId?: string; initialStage?: DistributionStage | ''; initialPlatform?: string; canViewPayments: boolean }>()
const emit = defineEmits<{ expired: [] }>()
const list = ref<DistributionSummary[]>([])
const current = ref<Distribution>()
const filters = ref<DistributionFilters>({ q: '', stage: props.initialStage ?? '', platform: '' })
let searched: DistributionFilters = { ...filters.value }
const page = ref(0)
const hasMore = ref(false)
const note = ref('')
const internalNote = ref('')
const checks = ref<ReviewCheck[]>([])
const reasons = ref<ReturnReason[]>([])
const failure = ref<DeliveryFailure | ''>('')
const mail = ref<MailDraft>()
const mailError = ref('')
const includeEvidence = ref(false)
const link = ref('')
const recipient = ref('')
const receipt = ref('')
const sentAt = ref('')
const selected = ref('')
const error = ref('')
const notice = ref('')
const busy = ref(false)
const downloading = ref<'wav' | 'mp3'>()
let request = 0

const stageNames: Record<DistributionStage, string> = {
  ...distributionTodoLabels,
  APPROVED: '审核通过', REJECTED: '已驳回', PAYMENT_HOLD: '付款状态异常',
}
const reviewNames: Record<Review, string> = { DRAFT: '待填资料', SUBMITTED: '待审核', NEEDS_CHANGES: '待补件', APPROVED: '已通过', REJECTED: '已驳回' }
const progressNames: Record<Progress, string> = { WAITING_REVIEW: '待审核', CHECKING: '待投递', DELIVERED: '已送平台', LIVE: '已上架', FAILED: '平台失败' }
const downloadFile = (url: string) => url.startsWith('/api/admin/') ? url + '&download=true' : url
async function downloadAudio(url: string, format: 'wav' | 'mp3') {
  if (downloading.value) return
  downloading.value = format
  error.value = ''
  try {
    const order = current.value
    const title = order ? (order.draft?.title || order.recording.title) + '-v' + (order.recording.version ?? 1) : 'release-audio'
    const file = await fetchAudioDownload(url, format, title)
    const objectUrl = URL.createObjectURL(file.blob)
    const anchor = document.createElement('a')
    anchor.href = objectUrl
    anchor.download = file.filename
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    setTimeout(() => URL.revokeObjectURL(objectUrl), 60_000)
  } catch (cause) {
    if (cause instanceof AudioDownloadError && cause.status === 401) emit('expired')
    else fail(cause, '音频下载失败，请重试。')
  } finally { downloading.value = undefined }
}
const paymentNames: Record<string, string> = {
  PENDING: '待支付', SIMULATED_PAID: '模拟已付', PAID: '支付成功', CANCELLED: '已取消', FAILED: '支付失败',
  EXPIRED: '已过期', REFUNDED: '已退款', PARTIALLY_REFUNDED: '部分退款', PAYMENT_REVIEW: '付款待核对', FUNDS_LOST: '本金损失已核实',
}
const auditNames: Record<string, string> = { ...reviewNames, ...progressNames, CHECKING: '登记重试', RECEIPT: '补录平台回执', COVER_CONFIRMED: '确认发行封面' }
const date = (value: string) => new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' }).format(new Date(value))
const amount = (order: DistributionSummary) => order.totalMinor !== null && order.currency
  ? new Intl.NumberFormat('zh-CN', { style: 'currency', currency: order.currency }).format(order.totalMinor / 100)
  : ''
const selectedChannel = computed(() => current.value?.platforms.find(item => item.id === selected.value))
const reviewBlocked = computed(() => !!current.value &&
  !(current.value.fundsForDelivery ?? ['PAID', 'SIMULATED_PAID'].includes(current.value.payment)))
const decisions: { state: Review; label: string }[] = [
  { state: 'NEEDS_CHANGES', label: '退回补件' }, { state: 'REJECTED', label: '驳回' }, { state: 'APPROVED', label: '审核通过' },
]
const requiredChecks = computed(() => Object.entries(reviewChecks).filter(([key]) => key !== 'COVER' || !current.value?.artworkPending))
const deliveryContext = computed(() => {
  const order = current.value
  if (order?.review !== 'APPROVED' || order.artworkPending || reviewBlocked.value || !selectedChannel.value || selectedChannel.value.refunded) return undefined
  const submission = order.submissionRevision ?? (props.client.deliveryPackageUrl ? null : 1)
  return submission === null ? undefined : { id: order.id, platform: selectedChannel.value.id, submission }
})
const packageUrl = computed(() => {
  const context = deliveryContext.value
  return context && props.client.deliveryPackageUrl?.(context.id, context.platform, context.submission, includeEvidence.value)
})
watch(deliveryContext, async (context, _previous, onCleanup) => {
  mail.value = undefined
  mailError.value = ''
  if (!context) return
  let active = true
  onCleanup(() => { active = false })
  try {
    const result = await props.client.deliveryMail(context.id, context.platform, context.submission)
    if (active) mail.value = result
  } catch (cause) {
    if (!active) return
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else mailError.value = '暂时无法生成邮件草稿，请重新加载申请。'
  }
})

function fail(cause: unknown, fallback: string) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof RequestError && cause.status === 404
    ? fallback : cause instanceof Error ? cause.message : fallback
}

async function load(next: number) {
  const turn = ++request
  busy.value = true
  error.value = ''
  try {
    const result = await props.client.distribution(searched, next)
    if (turn !== request) return
    list.value = result.items
    hasMore.value = result.hasMore
    page.value = next
  } catch (cause) {
    if (turn === request) fail(cause, '无法读取发行队列，请确认当前环境已启用。')
  } finally {
    if (turn === request) busy.value = false
  }
}

function search() {
  searched = { ...filters.value, q: filters.value.q.trim() }
  void load(0)
}

function selectChannel(id: string) {
  selected.value = id
  note.value = ''
  internalNote.value = ''
  failure.value = ''
  includeEvidence.value = false
  link.value = ''
  receipt.value = ''
  recipient.value = selectedChannel.value?.recipient ?? ''
  const now = new Date()
  sentAt.value = new Date(now.getTime() - now.getTimezoneOffset() * 60_000).toISOString().slice(0, 19)
}

async function open(id: string, platform?: string) {
  const turn = ++request
  busy.value = true
  error.value = ''
  notice.value = ''
  current.value = undefined
  checks.value = []
  reasons.value = []
  selectChannel('')
  try {
    const result = await props.client.distributionOrder(id)
    if (turn === request) {
      current.value = result
      if (platform && result.platforms.some(item => item.id === platform)) selectChannel(platform)
      else if (result.review === 'APPROVED') selectChannel(result.platforms[0]?.id ?? '')
    }
  } catch (cause) {
    if (turn === request) fail(cause, '找不到对应的发行订单。')
  } finally {
    if (turn === request) busy.value = false
  }
}

async function update(operation: () => Promise<Distribution>) {
  const turn = ++request
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const result = await operation()
    if (turn !== request) return
    current.value = result
    selectChannel(selected.value || (result.review === 'APPROVED' ? result.platforms[0]?.id ?? '' : ''))
    notice.value = '处理结果已保存'
  } catch (cause) {
    if (turn === request) fail(cause, '无法保存处理结果。')
  } finally {
    if (turn === request) busy.value = false
  }
}

function review(decision: Review) {
  const order = current.value
  if (!order || busy.value) return
  if (decision !== 'APPROVED' && !note.value.trim()) { error.value = '请先填写处理原因'; return }
  if (decision === 'NEEDS_CHANGES' && !reasons.value.length) { error.value = '请选择退补原因'; return }
  if (decision === 'APPROVED' && requiredChecks.value.some(([key]) => !checks.value.includes(key as ReviewCheck))) {
    error.value = '请先完成全部资料检查'; return
  }
  void update(() => props.client.reviewDistribution(order.id, order.revision, {
    review: decision, note: note.value, internalNote: internalNote.value,
    checks: checks.value, returnReasons: decision === 'NEEDS_CHANGES' ? reasons.value : [],
  }))
}

function progress(state: Progress) {
  const order = current.value
  const platform = selectedChannel.value
  if (!order || !platform || busy.value) return
  if (state === 'FAILED' && (!failure.value || !note.value.trim())) { error.value = '请选择失败类型并填写说明'; return }
  let sent: string | undefined
  if (state === 'DELIVERED') {
    const actualTime = new Date(sentAt.value)
    if (!Number.isFinite(actualTime.getTime())) { error.value = '请填写实际发送时间。'; return }
    if (!window.confirm('确认已向 ' + recipient.value + ' 人工发送发行资料？')) return
    sent = actualTime.toISOString()
  }
  void update(() => props.client.updateDelivery(order.id, order.revision, platform.id, {
    progress: state, note: note.value, url: link.value, recipient: recipient.value, receipt: receipt.value, sentAt: sent,
    internalNote: internalNote.value, failure: state === 'FAILED' ? failure.value || undefined : undefined,
  }))
}

async function copyEmail() {
  const draft = mail.value
  if (!draft) return
  try {
    await navigator.clipboard.writeText(['收件人：' + (recipient.value || draft.recipient), '主题：' + draft.subject, '', draft.body].join('\n'))
    notice.value = '邮件草稿已复制'
  } catch { error.value = '无法访问剪贴板，请在邮件草稿里手动复制。' }
}

function recordReceipt() {
  const order = current.value
  const platform = selectedChannel.value
  if (!order || !platform || busy.value || !receipt.value.trim()) return
  void update(() => props.client.recordDeliveryReceipt(order.id, order.revision, platform.id, receipt.value, internalNote.value))
}

watch(() => [props.orderId, props.initialStage, props.initialPlatform] as const, ([id, stage, platform], previous) => {
  if (!previous || stage !== previous[1]) {
    filters.value = { q: '', stage: stage ?? '', platform: '' }
    searched = { ...filters.value }
    page.value = 0
  }
  if (id) {
    void open(id, platform)
  } else {
    current.value = undefined
    notice.value = ''
    void load(page.value)
  }
}, { immediate: true })
</script>

<template>
  <header class="page-head"><h1>发行申请</h1></header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>

  <section v-if="!orderId" class="panel">
    <form class="tools" @submit.prevent="search">
      <input v-model="filters.q" maxlength="100" aria-label="订单号、用户编号或歌曲" placeholder="订单号、用户编号或歌曲">
      <select v-model="filters.stage" aria-label="处理状态">
        <option value="">全部处理状态</option>
        <option v-for="(label, value) in stageNames" :key="value" :value="value">{{ label }}</option>
      </select>
      <select v-model="filters.platform" aria-label="发行平台">
        <option value="">全部发行平台</option>
        <option v-for="(label, value) in channelNames" :key="value" :value="value">{{ label }}</option>
      </select>
      <button class="button" :disabled="busy">查询</button>
    </form>
    <div class="table-wrap">
      <table>
        <thead><tr><th>申请单</th><th>用户编号</th><th>歌曲与版本</th><th>支付</th><th>处理状态</th><th>平台数</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="order in list" :key="order.id">
            <td class="identifier">{{ order.id }}</td><td class="identifier">{{ order.userId }}</td>
            <td>{{ order.title }} · {{ order.version ?? '—' }}</td>
            <td>{{ paymentNames[order.payment] ?? order.payment }}<template v-if="amount(order)"> · {{ amount(order) }}</template></td>
            <td><span class="tag">{{ order.artworkPending && order.stage === 'TO_DELIVER' ? '待确认封面' : stageNames[order.stage] }}</span></td><td>{{ order.platformCount }}</td>
            <td><a class="link" :href="orderLink('distribution', order.id, { stage: initialStage })">查看</a></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!list.length && !error" class="empty">{{ busy ? '正在读取…' : '暂无符合条件的发行申请。' }}</p>
    <div class="pager">
      <button class="button" :disabled="busy || !page" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页</span>
      <button class="button" :disabled="busy || !hasMore" @click="load(page + 1)">下一页</button>
    </div>
  </section>

  <template v-else>
    <div class="actions">
      <a class="button" :href="initialPlatform ? '#delivery-failures' : distributionQueueLink(initialStage ?? '')">{{ initialPlatform ? '返回平台投递失败列表' : '返回申请列表' }}</a>
      <a v-if="canViewPayments && current && current.payment !== 'SIMULATED_PAID'" class="button link" :href="orderLink('payments', current.id)">查看支付详情</a>
      <button v-if="error && !busy" class="button" @click="open(orderId)">重新加载申请</button>
    </div>
    <p v-if="busy && !current" class="quiet" role="status">正在读取发行申请…</p>
    <template v-if="current">
      <section class="panel summary">
        <h2>{{ current.draft?.title || current.recording.title }}</h2>
        <dl>
          <dt>单号</dt><dd class="identifier">{{ current.id }}</dd>
          <dt>用户编号</dt><dd class="identifier">{{ current.userId }}</dd>
          <dt>录音版本</dt><dd>{{ current.recording.version ?? '—' }}</dd>
          <dt>支付状态</dt><dd>{{ paymentNames[current.payment] ?? current.payment }}</dd>
          <dt>处理状态</dt><dd>{{ current.stage ? stageNames[current.stage] : reviewNames[current.review] }}</dd>
        </dl>
        <div v-if="current.audio" class="player"><audio :src="current.audio" controls preload="none" aria-label="试听送审录音" /></div>
        <div v-if="current.audio" class="actions">
          <button class="button" :disabled="!!downloading" @click="downloadAudio(current.audio, 'wav')">{{ downloading === 'wav' ? '正在准备 WAV…' : '下载 WAV' }}</button>
          <button class="button" :disabled="!!downloading" @click="downloadAudio(current.audio, 'mp3')">{{ downloading === 'mp3' ? '正在准备 MP3…' : '下载 MP3' }}</button>
          <DistributionLyricsDownload v-if="current.submissionRevision" :client="client" :order-id="current.id"
            :submission="current.submissionRevision" @expired="emit('expired')" />
        </div>
      </section>
      <section v-if="!current.draft" class="panel empty">创作者尚未提交发行资料。</section>
      <div v-else class="editor-grid distribution-detail">
        <div class="distribution-materials">
          <DistributionSubmissionDiff v-if="current.comparison && current.submissionRevision" :comparison="current.comparison"
            :draft="current.draft" :order-id="current.id" :revision="current.submissionRevision" :cover="current.cover" :evidence="current.evidence" />
          <DistributionSubmission :draft="current.draft" :cover="current.cover" :evidence="current.evidence"
            :review-note="current.reviewNote" />
          <DistributionArtworkReview v-if="current.artworkPending || current.finalArtwork" :key="current.id"
            :order="current" :client="client" :blocked="reviewBlocked || busy"
            @confirmed="current = $event" @expired="emit('expired')" />
        </div>
        <section class="panel summary">
          <p v-if="reviewBlocked" role="status">当前为{{ paymentNames[current.payment] ?? current.payment }}，审核和渠道操作已暂停。</p>
          <template v-else-if="current.review === 'SUBMITTED'">
            <h2>审核结论</h2>
            <fieldset class="distribution-checks" :disabled="busy">
              <legend>资料检查项</legend>
              <label v-for="[key, label] in requiredChecks" :key="key"><input type="checkbox" v-model="checks" :value="key">{{ label }}</label>
            </fieldset>
            <fieldset class="distribution-checks" :disabled="busy">
              <legend>退补原因</legend>
              <label v-for="(label, key) in returnReasons" :key="key"><input type="checkbox" v-model="reasons" :value="key">{{ label }}</label>
            </fieldset>
            <label class="field">用户可见说明<textarea v-model="note" maxlength="300" rows="4"></textarea></label>
            <label class="field">内部备注<textarea v-model="internalNote" maxlength="1000" rows="3" placeholder="仅后台审核人员可见"></textarea></label>
            <div class="actions">
              <button v-for="decision in decisions" :key="decision.state" class="button"
                :class="{ primary: decision.state === 'APPROVED' }" :disabled="busy" @click="review(decision.state)">{{ decision.label }}</button>
            </div>
          </template>
          <template v-else-if="current.review === 'APPROVED'">
            <h2>逐平台处理</h2>
            <p v-if="current.artworkPending" role="status">资料已审核。请先确认发行封面，再下载发行包或登记投递。</p>
            <div class="work-list">
              <button v-for="platform in current.platforms" :key="platform.id" type="button" class="platform-row"
                :aria-pressed="selected === platform.id" :disabled="busy" @click="selectChannel(platform.id)">
                {{ channel(platform.id) }} <span class="tag">{{ progressNames[platform.progress] }}</span>
                <span v-if="platform.refunded" class="tag">已退款</span>
              </button>
            </div>
            <p v-if="selectedChannel?.refunded" class="quiet">此渠道已退款，投递和上架记录可在下方查看。</p>
            <template v-else-if="selectedChannel">
              <p v-if="selectedChannel.note" class="quiet">{{ selectedChannel.note }}</p>
              <a v-if="selectedChannel.url" class="link" :href="selectedChannel.url" target="_blank" rel="noopener noreferrer">查看上架作品</a>
              <details class="delivery-materials" v-if="deliveryContext" :key="selectedChannel.id" :open="selectedChannel.progress === 'CHECKING'">
                <summary>{{ channel(selectedChannel.id) }}邮件草稿与发行包</summary>
                <p class="quiet">在邮箱手动发送，发送后回到此处登记。</p>
                <p v-if="mailError" class="error" role="alert">{{ mailError }}</p>
                <template v-else-if="mail">
                  <label class="field">邮件主题<input :value="mail.subject" readonly></label>
                  <label class="field">邮件正文<textarea :value="mail.body" readonly rows="8"></textarea></label>
                </template>
                <label v-if="packageUrl && current.evidence" class="distribution-check">
                  <input type="checkbox" v-model="includeEvidence">按平台要求将授权证明加入 ZIP
                </label>
                <div class="actions">
                  <button type="button" class="button" :disabled="busy || !mail" @click="copyEmail">复制邮件草稿</button>
                  <a v-if="packageUrl" class="button" :href="packageUrl" download>下载发行包（ZIP）</a>
                </div>
                <div class="actions delivery-files">
                  <button v-if="current.audio" class="link" :disabled="!!downloading" @click="downloadAudio(current.audio, 'wav')">下载录音 WAV</button>
                  <button v-if="current.audio" class="link" :disabled="!!downloading" @click="downloadAudio(current.audio, 'mp3')">下载录音 MP3</button>
                  <a v-if="current.finalArtwork || current.cover" class="link" :href="downloadFile((current.finalArtwork || current.cover)!)" download>单独下载封面</a>
                </div>
              </details>
              <template v-if="selectedChannel.progress === 'CHECKING'">
                <label class="field">投递收件邮箱<input v-model.trim="recipient" type="email" maxlength="320" :placeholder="selectedChannel.recipient ? '' : '填写实际收件邮箱'"></label>
                <label class="field">实际发送时间<input v-model="sentAt" type="datetime-local" step="1"></label>
              </template>
              <template v-if="['CHECKING', 'DELIVERED', 'LIVE'].includes(selectedChannel.progress)">
                <label class="field">平台回执（选填）<input v-model.trim="receipt" maxlength="300" placeholder="平台单号或邮件回执"></label>
              </template>
              <template v-if="['CHECKING', 'DELIVERED', 'FAILED'].includes(selectedChannel.progress)">
                <label class="field">用户可见说明<textarea v-model.trim="note" maxlength="300" rows="2"></textarea></label>
              </template>
              <label class="field">{{ selectedChannel.progress === 'FAILED' ? '重试备注（仅内部可见）' : '内部备注' }}
                <textarea v-model.trim="internalNote" maxlength="1000" rows="2" placeholder="仅后台审核人员可见"></textarea>
              </label>
              <label v-if="['CHECKING', 'DELIVERED'].includes(selectedChannel.progress)" class="field">失败类型
                <select v-model="failure"><option value="">选择失败类型</option>
                  <option v-for="(label, key) in deliveryFailures" :key="key" :value="key">{{ label }}</option>
                </select>
              </label>
              <label v-if="selectedChannel.progress === 'DELIVERED'" class="field">上架链接<input v-model.trim="link" type="url" maxlength="500" placeholder="https://"></label>
              <div class="actions">
                <button v-if="selectedChannel.progress === 'CHECKING'" class="button primary" :disabled="busy || !recipient || current.artworkPending" @click="progress('DELIVERED')">登记已发送</button>
                <button v-if="selectedChannel.progress === 'DELIVERED'" class="button primary" :disabled="busy || !link" @click="progress('LIVE')">登记已上架</button>
                <button v-if="['DELIVERED', 'LIVE'].includes(selectedChannel.progress)" class="button" :disabled="busy || !receipt" @click="recordReceipt">补录平台回执</button>
                <button v-if="['CHECKING', 'DELIVERED'].includes(selectedChannel.progress)" class="button" :disabled="busy || !note || !failure" @click="progress('FAILED')">记录失败</button>
                <button v-if="selectedChannel.progress === 'FAILED'" class="button" :disabled="busy" @click="progress('CHECKING')">登记重试并恢复待投递</button>
              </div>
            </template>
          </template>
          <template v-else><h2>审核结论</h2><p class="quiet">{{ reviewNames[current.review] }}</p></template>
        </section>
      </div>

      <section class="panel summary">
        <h2>审核与投递记录</h2>
        <p v-if="!current.history.length" class="quiet">暂无员工操作记录。</p>
        <ol v-else class="distribution-history">
          <li v-for="row in current.history" :key="row.revision">
            <div><strong>{{ auditNames[row.type] ?? row.type }}</strong> <span v-if="row.platform">· {{ channel(row.platform) }}</span></div>
            <p class="quiet"><time :datetime="row.at">{{ date(row.at) }}</time> · {{ row.operator || row.staff }}</p>
            <p v-if="row.note">用户可见说明｜{{ row.note }}</p>
            <p v-if="row.details?.checks.length">已检查｜{{ row.details.checks.map(key => reviewChecks[key]).join('、') }}</p>
            <p v-if="row.details?.returnReasons.length">退补原因｜{{ row.details.returnReasons.map(key => returnReasons[key]).join('、') }}</p>
            <p v-if="row.details?.failure">失败类型｜{{ deliveryFailures[row.details.failure] }}</p>
            <p v-if="row.details?.internalNote" class="review-internal">内部备注｜{{ row.details.internalNote }}</p>
            <p v-if="row.recipient">收件邮箱 {{ row.recipient }}</p>
            <p v-if="row.sentAt">实际发送时间 <time :datetime="row.sentAt">{{ date(row.sentAt) }}</time></p>
            <p v-if="row.receipt">平台回执 {{ row.receipt }}</p>
            <a v-if="row.url" class="link" :href="row.url" target="_blank" rel="noopener noreferrer">查看当次上架链接</a>
          </li>
        </ol>
      </section>
    </template>
  </template>
</template>
