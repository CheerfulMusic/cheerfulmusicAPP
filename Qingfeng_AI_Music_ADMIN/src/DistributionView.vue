<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { distributionQueueLink, distributionTodoLabels, orderLink } from './model'
import type { Distribution, DistributionFilters, DistributionStage, DistributionSummary, OperationsClient, Progress, Review } from './model'
import { RequestError } from './client'
import { channelName as channel, channelNames } from './model'

const props = defineProps<{ client: OperationsClient; orderId?: string; initialStage?: DistributionStage | ''; initialPlatform?: string; canViewPayments: boolean }>()
const emit = defineEmits<{ expired: [] }>()
const list = ref<DistributionSummary[]>([])
const current = ref<Distribution>()
const filters = ref<DistributionFilters>({ q: '', stage: props.initialStage ?? '', platform: '' })
let searched: DistributionFilters = { ...filters.value }
const page = ref(0)
const hasMore = ref(false)
const note = ref('')
const link = ref('')
const recipient = ref('')
const receipt = ref('')
const sentAt = ref('')
const selected = ref('')
const error = ref('')
const notice = ref('')
const busy = ref(false)
let request = 0

const stageNames: Record<DistributionStage, string> = {
  ...distributionTodoLabels,
  APPROVED: '审核通过', REJECTED: '已驳回', PAYMENT_HOLD: '付款状态异常',
}
const reviewNames: Record<Review, string> = { DRAFT: '待填资料', SUBMITTED: '待审核', NEEDS_CHANGES: '待补件', APPROVED: '已通过', REJECTED: '已驳回' }
const progressNames: Record<Progress, string> = { WAITING_REVIEW: '待审核', CHECKING: '待投递', DELIVERED: '已送平台', LIVE: '已上架', FAILED: '平台失败' }
const downloadFile = (url: string) => url.startsWith('/api/admin/') ? url + '&download=true' : url
const rightsNames: Record<string, string> = { owned: '自有或已获授权', licensed: '第三方授权', cover: '翻唱或改编' }
const paymentNames: Record<string, string> = {
  PENDING: '待支付', SIMULATED_PAID: '模拟已付', PAID: '支付成功', CANCELLED: '已取消', FAILED: '支付失败',
  EXPIRED: '已过期', REFUNDED: '已退款', PARTIALLY_REFUNDED: '部分退款',
}
const auditNames: Record<string, string> = { ...reviewNames, ...progressNames, CHECKING: '恢复待投递' }
const date = (value: string) => new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' }).format(new Date(value))
const amount = (order: DistributionSummary) => order.totalMinor !== null && order.currency
  ? new Intl.NumberFormat('zh-CN', { style: 'currency', currency: order.currency }).format(order.totalMinor / 100)
  : ''
const selectedChannel = computed(() => current.value?.platforms.find(item => item.id === selected.value))
const reviewBlocked = computed(() => !!current.value && !['PAID', 'SIMULATED_PAID'].includes(current.value.payment))
const decisions: { state: Review; label: string }[] = [
  { state: 'NEEDS_CHANGES', label: '退回补件' }, { state: 'REJECTED', label: '驳回' }, { state: 'APPROVED', label: '审核通过' },
]
const mail = computed(() => {
  const order = current.value
  const platform = selectedChannel.value
  if (!order?.draft || !platform) return ''
  const draft = order.draft
  return [
    '主题｜音乐发行申请 ' + order.id + ' · ' + draft.title,
    '',
    '您好，请协助处理以下单曲发行申请。',
    '发行平台：' + channel(platform.id),
    '发行单号：' + order.id,
    '歌曲：' + draft.title,
    '艺人：' + draft.artist,
    '录音版本：' + (order.recording.version ?? '—'),
    '语言与曲风：' + draft.language + ' / ' + draft.genre,
    '词曲署名：' + (draft.lyricist || '—') + ' / ' + (draft.composer || '—'),
    '期望发行日：' + (draft.requestedDate || '由平台安排'),
    '',
    '请确认是否收到音频、封面及所需授权材料，并回复处理进度。',
  ].join('\n')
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
  selectChannel('')
  try {
    const result = await props.client.distributionOrder(id)
    if (turn === request) {
      current.value = result
      if (platform && result.platforms.some(item => item.id === platform)) selectChannel(platform)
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
    selectChannel(selected.value)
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
  void update(() => props.client.reviewDistribution(order.id, order.revision, decision, note.value))
}

function progress(state: Progress) {
  const order = current.value
  const platform = selectedChannel.value
  if (!order || !platform || busy.value) return
  let sent: string | undefined
  if (state === 'DELIVERED') {
    const actualTime = new Date(sentAt.value)
    if (!Number.isFinite(actualTime.getTime())) { error.value = '请填写实际发送时间。'; return }
    if (!window.confirm('确认已向 ' + recipient.value + ' 人工发送发行资料？')) return
    sent = actualTime.toISOString()
  }
  void update(() => props.client.updateDelivery(order.id, order.revision, platform.id, {
    progress: state, note: note.value, url: link.value, recipient: recipient.value, receipt: receipt.value, sentAt: sent,
  }))
}

async function copyEmail() {
  try {
    await navigator.clipboard.writeText(mail.value)
    notice.value = '邮件草稿已复制'
  } catch { error.value = '无法访问剪贴板，请在邮件草稿里手动复制。' }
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
            <td><span class="tag">{{ stageNames[order.stage] }}</span></td><td>{{ order.platformCount }}</td>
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
      </section>
      <section v-if="!current.draft" class="panel empty">创作者尚未提交发行资料。</section>
      <div v-else class="editor-grid distribution-detail">
        <section class="panel summary">
          <h2>送审资料</h2>
          <dl>
            <dt>主要艺人</dt><dd>{{ current.draft.artist }}</dd><dt>申请人</dt><dd>{{ current.draft.applicant }}</dd>
            <dt>联系邮箱</dt><dd>{{ current.draft.email || '—' }}</dd>
            <dt>国家或地区</dt><dd>{{ current.draft.country || '—' }}</dd>
            <dt>语言与曲风</dt><dd>{{ current.draft.language }} · {{ current.draft.genre }}</dd>
            <dt>显式内容</dt><dd>{{ current.draft.explicit === null ? '—' : current.draft.explicit ? '有' : '无' }}</dd>
            <dt>期望发行日</dt><dd>{{ current.draft.requestedDate || '—' }}</dd>
            <dt>词曲署名</dt><dd>{{ current.draft.lyricist || '—' }} / {{ current.draft.composer || '—' }}</dd>
            <dt>授权声明</dt><dd>{{ current.draft.authorizationVersion || '—' }}</dd>
            <dt>录音权利人</dt><dd>{{ current.draft.recordingOwner }}</dd>
            <dt>词曲权利人</dt><dd>{{ current.draft.compositionOwner }}</dd>
            <dt>歌曲权利来源</dt><dd>{{ rightsNames[current.draft.rights] ?? '—' }}</dd>
            <dt>封面权利来源</dt><dd>{{ rightsNames[current.draft.coverRights] ?? '—' }}</dd>
            <dt>AI 参与</dt><dd>{{ current.draft.aiUses.join('、') || '—' }}</dd>
            <dt>发行封面</dt><dd><a v-if="current.cover" class="link" :href="current.cover" target="_blank" rel="noopener">查看封面</a><span v-else>—</span></dd>
            <dt>授权附件</dt><dd><a v-if="current.evidence" class="link" :href="current.evidence">下载附件</a><span v-else>—</span></dd>
          </dl>
          <p v-if="current.reviewNote" class="quiet">审核说明为 {{ current.reviewNote }}</p>
        </section>
        <section class="panel summary">
          <p v-if="reviewBlocked" role="status">当前为{{ paymentNames[current.payment] ?? current.payment }}，审核和渠道操作已暂停。</p>
          <template v-else-if="current.review === 'SUBMITTED'">
            <h2>审核结论</h2>
            <label class="field">用户可见说明<textarea v-model="note" maxlength="300" rows="4"></textarea></label>
            <div class="actions">
              <button v-for="decision in decisions" :key="decision.state" class="button"
                :class="{ primary: decision.state === 'APPROVED' }" :disabled="busy" @click="review(decision.state)">{{ decision.label }}</button>
            </div>
          </template>
          <template v-else-if="current.review === 'APPROVED'">
            <h2>逐平台处理</h2>
            <div class="work-list">
              <button v-for="platform in current.platforms" :key="platform.id" type="button" class="platform-row"
                :aria-pressed="selected === platform.id" :disabled="busy" @click="selectChannel(platform.id)">
                {{ channel(platform.id) }} <span class="tag">{{ progressNames[platform.progress] }}</span>
              </button>
            </div>
            <template v-if="selectedChannel">
              <p v-if="selectedChannel.note" class="quiet">{{ selectedChannel.note }}</p>
              <a v-if="selectedChannel.url" class="link" :href="selectedChannel.url" target="_blank" rel="noopener noreferrer">查看上架作品</a>
              <template v-if="selectedChannel.progress === 'CHECKING'">
                <label class="field">投递收件邮箱<input v-model.trim="recipient" type="email" maxlength="320" :placeholder="selectedChannel.recipient ? '' : '填写实际收件邮箱'"></label>
                <label class="field">实际发送时间<input v-model="sentAt" type="datetime-local" step="1"></label>
                <details>
                  <summary>邮件草稿与发行文件</summary>
                  <label class="field">邮件草稿<textarea :value="mail" readonly rows="10"></textarea></label>
                  <div class="actions">
                    <a v-if="current.audio" class="link" :href="downloadFile(current.audio)" download>下载录音</a>
                    <a v-if="current.cover" class="link" :href="downloadFile(current.cover)" download>下载封面</a>
                    <button type="button" class="button" :disabled="busy" @click="copyEmail">复制邮件草稿</button>
                  </div>
                </details>
              </template>
              <template v-if="selectedChannel.progress === 'CHECKING' || selectedChannel.progress === 'DELIVERED'">
                <label class="field">平台回执（选填）<input v-model.trim="receipt" maxlength="300" placeholder="平台单号或邮件回执"></label>
                <label class="field">用户可见说明<textarea v-model.trim="note" maxlength="300" rows="2"></textarea></label>
              </template>
              <label v-if="selectedChannel.progress === 'DELIVERED'" class="field">上架链接<input v-model.trim="link" type="url" maxlength="500" placeholder="https://"></label>
              <div class="actions">
                <button v-if="selectedChannel.progress === 'CHECKING'" class="button primary" :disabled="busy || !recipient" @click="progress('DELIVERED')">登记已发送</button>
                <button v-if="selectedChannel.progress === 'DELIVERED'" class="button primary" :disabled="busy || !link" @click="progress('LIVE')">登记已上架</button>
                <button v-if="['CHECKING', 'DELIVERED'].includes(selectedChannel.progress)" class="button" :disabled="busy || !note" @click="progress('FAILED')">记录失败</button>
                <button v-if="selectedChannel.progress === 'FAILED'" class="button" :disabled="busy" @click="progress('CHECKING')">恢复待投递</button>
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
            <p v-if="row.note">{{ row.note }}</p>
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
