<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RequestError } from './client'
import { channelName, paymentMethodName, type DistributionFinance, type DistributionFinanceClient } from './model'

const props = defineProps<{ orderId: string; client: DistributionFinanceClient }>()
const emit = defineEmits<{ expired: []; updated: [payment: DistributionFinance] }>()
const detail = ref<DistributionFinance>()
const busy = ref(false)
const error = ref('')
const platform = ref('')
const reason = ref('')
const activeRequest = ref('')
const reviewNote = ref('')
const receiptId = ref('')
const available = computed(() => detail.value?.channels.filter(channel => channel.canRequest || channel.canAllocate) ?? [])
const selectedChannel = computed(() => available.value.find(channel => channel.platform === platform.value))
const availableReceipts = computed(() => {
  const payment = detail.value
  return payment?.receipts.filter(receipt => receipt.status === 'SUCCEEDED' && receipt.amountMinor === active.value?.amountMinor
    && !payment.requests.some(request => request.receiptId === receipt.id)) ?? []
})
const active = computed(() => detail.value?.requests.find(request => request.id === activeRequest.value))
const mayReview = computed(() => !!detail.value?.canReview && !!active.value
  && (detail.value.localAcceptance || active.value.requestedBy !== detail.value.employeeId))
const requiresReceipt = computed(() => active.value?.status === 'CLAIM_REQUESTED' || !!detail.value?.unallocatedMinor)
const selectedReceiptAvailable = computed(() => availableReceipts.value.some(receipt => receipt.id === receiptId.value))
const canApprove = computed(() => mayReview.value && !!reviewNote.value.trim()
  && (!requiresReceipt.value || selectedReceiptAvailable.value) && (!receiptId.value || selectedReceiptAvailable.value))
watch([availableReceipts, active], ([receipts, request]) => {
  if (!request?.receiptId && receiptId.value && !receipts.some(receipt => receipt.id === receiptId.value)) receiptId.value = ''
})
const statusNames: Record<string, string> = {
  CREATING: '创建中', OPEN: '待支付', PENDING: '处理中', CAPTURING: '确认扣款中', PAID: '支付成功', DONE: '已核验',
  FAILED: '失败', EXPIRED: '已过期', CLOSED: '已关闭', UNVERIFIED: '待核对', SUCCEEDED: '退款成功',
  REQUESTED: '待财务复核', CLAIM_REQUESTED: '待认领复核', APPROVED: '待退款回执', AWAITING_RECEIPT: '回执处理中', CONFIRMED: '退款已确认',
  REJECTED: '复核驳回', REVERSED: '退款已冲回', UNKNOWN: '资金证据待核验', UNDER_REVIEW: '争议处理中',
  LOST: '本金损失已核实', WON: '已核实恢复', PAYMENT_REVIEW: '付款待核对', FUNDS_LOST: '本金损失已核实',
}
const sources: Record<string, string> = { WEBHOOK: '支付渠道回调', RECONCILE: '主动对账', CHECKOUT: '支付请求' }
const failures: Record<string, string> = {
  CHECKOUT_EXPIRED: '支付超时', PAYMENT_ATTEMPT_FAILED: '渠道返回支付失败',
  CHECKOUT_RESULT_UNKNOWN: '支付创建结果待核对', USER_CLOSED: '用户或系统关闭支付',
  PROVIDER_CHECK_UNAVAILABLE: '支付渠道暂无法核对',
}
const status = (value: string) => statusNames[value] ?? value
const failure = (code: string | null) => code ? failures[code] ?? '待核对失败原因' : '—'
const time = (value: string | null) => value ? new Date(value).toLocaleString('zh-CN') : '—'
const money = (amount: number, currency: string) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency }).format(amount / 100)

async function load(operation: () => Promise<DistributionFinance>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    detail.value = await operation()
    emit('updated', detail.value)
    if (!available.value.some(item => item.platform === platform.value)) platform.value = ''
  } catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '无法读取支付核验信息。'
  } finally { busy.value = false }
}
function refresh() { void load(() => props.client.detail(props.orderId)) }
function open(request: DistributionFinance['requests'][number]) {
  activeRequest.value = request.id
  reviewNote.value = ''
  receiptId.value = request.receiptId ?? ''
}
function requestRefund() {
  if (!platform.value || !reason.value.trim()) return
  void load(async () => {
    const result = await props.client.request(props.orderId, platform.value, reason.value.trim(), !!selectedChannel.value?.canAllocate)
    reason.value = ''
    return result
  })
}
function review(approve: boolean) {
  const request = active.value
  if (!request || !mayReview.value || !reviewNote.value.trim()) return
  if (approve && !canApprove.value) {
    error.value = '请重新选择当前可认领的成功回执。'
    return
  }
  void load(() => props.client.review(props.orderId, request.id, approve, reviewNote.value.trim(), approve ? receiptId.value || undefined : undefined))
}
function confirm(simulate: boolean) {
  const request = active.value
  if (!request || !mayReview.value || !simulate && !receiptId.value.trim()) return
  void load(() => props.client.confirm(props.orderId, request.id, simulate ? null : receiptId.value.trim(), simulate))
}
onMounted(refresh)
</script>

<template>
  <section class="panel summary finance-detail">
    <div class="panel-head"><h2>支付核验与渠道退款</h2><button class="button" :disabled="busy" @click="refresh">刷新</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="busy && !detail" class="quiet" role="status">正在读取支付明细…</p>
    <template v-if="detail">
      <div class="finance-totals">
        <div><span>实付</span><strong>{{ money(detail.paidMinor, detail.currency) }}</strong></div>
        <div><span>已退</span><strong>{{ money(detail.refundedMinor, detail.currency) }}</strong></div>
        <div><span>尚未分配到渠道</span><strong>{{ money(detail.unallocatedMinor, detail.currency) }}</strong></div>
      </div>
      <template v-if="detail.fundsEvents?.length">
        <h3>资金事件 · {{ status(detail.fundsStatus ?? '') }}</h3>
        <p class="quiet">资金事件按原支付交易核对。待核验或已确认本金损失时，新发行操作暂停。</p>
        <div class="table-wrap"><table><thead><tr><th>事件 / 原交易</th><th>状态</th><th>涉及金额</th><th>已核实净本金损失</th><th>最后核验</th></tr></thead><tbody>
          <tr v-for="event in detail.fundsEvents" :key="event.kind + ':' + event.resourceId">
            <td class="identifier">{{ event.resourceId }}<small>{{ event.captureId }}</small></td>
            <td>{{ status(event.state) }}</td><td>{{ money(event.affectedMinor, event.currency) }}</td>
            <td>{{ money(event.lossMinor, event.currency) }}</td><td>{{ time(event.updatedAt) }}</td>
          </tr>
        </tbody></table></div>
      </template>
      <h3>支付尝试</h3>
      <div v-if="detail.attempts.length" class="table-wrap">
        <table><thead><tr><th>尝试编号 / 渠道交易号</th><th>支付方式</th><th>金额</th><th>状态</th><th>失败原因</th><th>创建 / 最后核对</th></tr></thead>
          <tbody><tr v-for="attempt in detail.attempts" :key="attempt.id">
            <td class="identifier">{{ attempt.id }}<small v-if="attempt.transactionId">{{ attempt.transactionId }}</small></td>
            <td>{{ paymentMethodName(attempt.method) }}</td><td>{{ money(attempt.amountMinor, attempt.currency) }}</td>
            <td>{{ status(attempt.status) }}</td><td>{{ failure(attempt.failureCode) }}</td>
            <td>{{ time(attempt.createdAt) }}<small>{{ time(attempt.checkedAt) }}</small></td>
          </tr></tbody>
        </table>
      </div>
      <p v-else class="quiet">暂无支付尝试。</p>
      <details class="finance-checks">
        <summary>对账记录（最近 {{ detail.checks.length }} 条）</summary>
        <div v-if="detail.checks.length" class="table-wrap">
          <table><thead><tr><th>时间</th><th>尝试编号</th><th>来源</th><th>结果</th><th>原因</th></tr></thead><tbody>
            <tr v-for="(check, index) in detail.checks" :key="check.attemptId + ':' + check.at + ':' + index">
              <td>{{ time(check.at) }}</td><td class="identifier">{{ check.attemptId }}</td>
              <td>{{ sources[check.source] ?? check.source }}</td><td>{{ status(check.result) }}</td><td>{{ failure(check.failureCode) }}</td>
            </tr>
          </tbody></table>
        </div>
        <p v-else class="quiet">暂无逐次对账记录。已有尝试的最后核对时间见上表。</p>
      </details>
      <h3>按发行渠道退款</h3>
      <p v-if="detail.unallocatedMinor" class="notice">有已核验退款尚未关联到发行渠道。请选择对应渠道提交认领申请，再由财务选择回执完成复核。</p>
      <div class="actions">
        <span v-for="channel in detail.channels" :key="channel.platform" class="tag">
          {{ channelName(channel.platform) }} · {{ money(channel.amountMinor, detail.currency) }}{{ channel.refunded ? ' · 已退款' : '' }}
        </span>
      </div>
      <form v-if="available.length" class="finance-form" @submit.prevent="requestRefund">
        <label class="field">退款渠道<select v-model="platform">
          <option value="" disabled>请选择发行渠道</option>
          <option v-for="channel in available" :key="channel.platform" :value="channel.platform">{{ channelName(channel.platform) }}{{ channel.canAllocate ? ' · 可认领已到账退款' : '' }}</option>
        </select></label>
        <p v-if="selectedChannel?.canAllocate" class="quiet">此渠道有金额匹配的已到账回执可供财务认领。请说明退款对应的平台。</p>
        <label class="field">申请原因<textarea v-model="reason" maxlength="300" rows="2" required /></label>
        <div class="actions"><button class="button primary" :disabled="busy || !platform || !reason.trim()">{{ selectedChannel?.canAllocate ? '提交退款认领申请' : '提交退款申请' }}</button></div>
      </form>
      <div v-if="detail.requests.length" class="table-wrap">
        <table><thead><tr><th>渠道 / 编号</th><th>退款金额</th><th>状态</th><th>申请时间</th><th></th></tr></thead><tbody>
          <tr v-for="request in detail.requests" :key="request.id">
            <td>{{ channelName(request.platform) }}<small class="identifier">{{ request.id }}</small></td>
            <td>{{ money(request.amountMinor, request.currency) }}</td><td>{{ status(request.status) }}</td>
            <td>{{ time(request.requestedAt) }}</td><td><button class="plain link" @click="open(request)">查看</button></td>
          </tr>
        </tbody></table>
      </div>
      <section v-if="active" class="finance-review">
        <h3>{{ channelName(active.platform) }}退款 · {{ status(active.status) }}</h3>
        <p>申请原因 {{ active.reason }}</p>
        <p class="quiet">申请人 {{ active.requestedBy }}</p>
        <p v-if="active.reviewedAt">复核 {{ active.reviewedBy }} · {{ time(active.reviewedAt) }}<br>{{ active.reviewNote }}</p>
        <p v-if="active.receiptId">退款编号 {{ active.receiptId }} · {{ time(active.receiptAt) }}</p>
        <template v-if="mayReview && ['REQUESTED', 'CLAIM_REQUESTED'].includes(active.status)">
          <label v-if="availableReceipts.length" class="field">认领已到账回执<select v-model="receiptId">
            <option value="">请选择回执</option>
            <option v-for="receipt in availableReceipts" :key="receipt.id" :value="receipt.id">{{ receipt.id }} · {{ money(receipt.amountMinor, detail.currency) }}</option>
          </select></label>
          <p v-if="detail.unallocatedMinor && !availableReceipts.length" class="notice">当前没有与此渠道金额匹配的可认领成功回执，请核对渠道、金额和已有申请。</p>
          <label class="field">复核说明<textarea v-model="reviewNote" maxlength="300" rows="2" /></label>
          <div class="actions">
            <button class="button primary" :disabled="busy || !canApprove" @click="review(true)">{{ receiptId ? '复核并认领回执' : '复核通过' }}</button>
            <button class="button" :disabled="busy || !reviewNote.trim()" @click="review(false)">驳回复核</button>
          </div>
        </template>
        <template v-if="mayReview && ['APPROVED', 'AWAITING_RECEIPT'].includes(active.status)">
          <p v-if="availableReceipts.length" class="notice">已有金额匹配的成功回执。请先选择并核验已有退款。</p>
          <p v-else class="quiet">在原支付渠道完成退款后，填入退款编号核对实际款项。</p>
          <label v-if="availableReceipts.length && !active.receiptId" class="field">已有退款回执<select v-model="receiptId">
            <option value="">请选择回执</option>
            <option v-for="receipt in availableReceipts" :key="receipt.id" :value="receipt.id">{{ receipt.id }} · {{ money(receipt.amountMinor, detail.currency) }}</option>
          </select></label>
          <label class="field">支付渠道退款编号<input v-model="receiptId" maxlength="128" :readonly="!!active.receiptId"></label>
          <div class="actions">
            <button class="button primary" :disabled="busy || !receiptId.trim()" @click="confirm(false)">核验退款回执</button>
            <button v-if="detail.localAcceptance" class="button" :disabled="busy" @click="confirm(true)">生成并核验测试回执</button>
          </div>
        </template>
      </section>
      <details v-if="detail.receipts.length" class="finance-checks">
        <summary>支付渠道回执（{{ detail.receipts.length }}）</summary>
        <div class="table-wrap"><table><thead><tr><th>退款编号</th><th>支付渠道</th><th>金额</th><th>状态</th><th>时间</th></tr></thead>
          <tbody><tr v-for="receipt in detail.receipts" :key="receipt.provider + ':' + receipt.id">
            <td class="identifier">{{ receipt.id }}</td><td>{{ paymentMethodName(detail.attempts.find(attempt => attempt.status === 'PAID' && attempt.provider === receipt.provider)?.method ?? receipt.provider) }}</td>
            <td>{{ money(receipt.amountMinor, detail.currency) }}</td><td>{{ status(receipt.status) }}</td><td>{{ time(receipt.at) }}</td>
          </tr></tbody>
        </table></div>
      </details>
    </template>
  </section>
</template>

<style scoped>
.finance-totals { display: grid; grid-template-columns: repeat(auto-fit, minmax(130px, 1fr)); gap: 1px; background: var(--line); border: 1px solid var(--line); margin: 12px 0 20px; }
.finance-totals div { padding: 10px 14px; background: var(--wash); display: grid; gap: 4px; }
.finance-totals span, .finance-detail small { color: var(--quiet); }
.finance-detail small { display: block; margin-top: 4px; }
.finance-checks { margin-block: 14px; padding-block: 8px; border-block: 1px solid var(--line); }
.finance-checks summary { cursor: pointer; font-weight: 650; }
.finance-form, .finance-review { margin-block: 14px; border-top: 1px solid var(--line); padding-block: 10px; }
.finance-review p { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
