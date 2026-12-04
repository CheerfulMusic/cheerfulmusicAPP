<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import { orderLink, paymentIssueLabels, paymentMethodName } from './model'
import type { DistributionFinance, OperationsClient, Payment, PaymentIssue } from './model'
import DistributionFinancePanel from './DistributionFinancePanel.vue'
import MembershipFinancePanel from './MembershipFinancePanel.vue'
import MembershipRecoveryPanel from './MembershipRecoveryPanel.vue'

const props = defineProps<{
  client: OperationsClient; orderId?: string; initialIssue?: PaymentIssue | ''; canReview: boolean; distributionAcceptance?: boolean
}>()
const emit = defineEmits<{ expired: [] }>()
const rows = ref<Payment[]>([])
const detail = ref<Payment>()
const query = ref(props.orderId ?? '')
const status = ref('')
const refund = ref('')
const issue = ref<PaymentIssue | ''>(props.initialIssue ?? '')
type Purpose = 'credits' | 'distribution' | 'membership'
const purpose = ref<Purpose>(props.orderId || props.initialIssue ? 'distribution' : 'credits')
const page = ref(0)
const error = ref('')
const pending = ref(false)
const labels: Record<string, string> = { CREATING: '创建中', PENDING: '待支付', PAID: '支付成功',
  FAILED: '支付失败', CANCELLED: '已取消', EXPIRED: '已过期', REFUNDED: '已退款', PARTIALLY_REFUNDED: '部分退款' }
const refunds: Record<string, string> = { NONE: '无退款', PENDING: '退款处理中', PARTIALLY_REFUNDED: '部分退款',
  REFUNDED: '全额退款', FAILED: '退款失败' }
const failureReasons: Record<string, string> = { CHECKOUT_EXPIRED: '未在支付有效期内完成付款',
  CHECKOUT_RESULT_UNKNOWN: '支付创建结果待核对', STRIPE_ASYNC_PAYMENT_FAILED: '微信支付未完成',
  payment_intent_payment_attempt_failed: '渠道付款失败', card_declined: '付款被拒绝',
  processing_error: '渠道处理失败', insufficient_funds: '余额不足' }
const code = (value: string) => labels[value] ?? value
const refundLabel = (value?: string | null) => value ? refunds[value] ?? value : '—'
const fundsLabels: Record<string,string> = { PAID: '无资金异常', PAYMENT_REVIEW: '付款待核对', FUNDS_LOST: '本金损失已核实' }
const fundsLabel = (value?: string | null) => value ? fundsLabels[value] ?? code(value) : '—'
const date = (value: string) => new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
const money = (row: Payment, amount = row.amount) =>
  new Intl.NumberFormat('zh-CN', { style: 'currency', currency: row.currency }).format(amount)

async function load(nextPage: number, focusOrder?: string) {
  if (pending.value || purpose.value === 'membership') return
  pending.value = true; error.value = ''
  rows.value = []; detail.value = undefined
  try {
    rows.value = await props.client.payments(query.value.trim(), status.value, nextPage, purpose.value, refund.value, issue.value)
    page.value = nextPage
    if (focusOrder) detail.value = rows.value.find(row => row.orderId === focusOrder)
  }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else if (cause instanceof RequestError && cause.status === 404 && purpose.value === 'distribution') error.value = '当前环境尚未启用正式发行订单。'
    else error.value = cause instanceof Error ? cause.message : '无法读取支付订单'
  } finally { pending.value = false }
}
function switchPurpose(next: Purpose) {
  if (pending.value || next === purpose.value) return
  purpose.value = next; status.value = ''; refund.value = ''; issue.value = ''
  if (next !== 'membership') void load(0)
}
function syncRefund(finance: DistributionFinance) {
  if (detail.value?.orderId !== finance.orderId) return
  const update = { refundedAmount: finance.refundedMinor / 100, refundStatus: finance.refundStatus }
  detail.value = { ...detail.value, ...update }
  rows.value = rows.value.map(row => row.orderId === finance.orderId ? { ...row, ...update } : row)
}
onMounted(() => void load(0, props.orderId))
</script>

<template>
  <header class="page-head"><h1>支付订单</h1></header>
  <p v-if="purpose === 'distribution' && distributionAcceptance" class="notice">本地发行验收 · 以下为测试支付记录</p>
  <section class="panel">
    <div class="tools" aria-label="订单类型">
      <button type="button" class="button" :class="{ primary: purpose === 'credits' }" :aria-pressed="purpose === 'credits'"
        :disabled="pending" @click="switchPurpose('credits')">积分充值</button>
      <button type="button" class="button" :class="{ primary: purpose === 'distribution' }" :aria-pressed="purpose === 'distribution'"
        :disabled="pending" @click="switchPurpose('distribution')">全球发行订单</button>
      <button v-if="client.membershipFinance" type="button" class="button" :class="{ primary: purpose === 'membership' }"
        :aria-pressed="purpose === 'membership'" :disabled="pending" @click="switchPurpose('membership')">月会员资金复核</button>
    </div>
    <template v-if="purpose !== 'membership'">
    <form class="tools" @submit.prevent="load(0)">
      <input v-model="query" maxlength="64" aria-label="订单号或用户编号" placeholder="订单号或用户编号">
      <select v-model="status" aria-label="支付状态"><option value="">全部状态</option>
        <option v-for="(label, key) in (purpose === 'credits' ? labels : { PENDING: '待支付', PAID: '支付成功', FAILED: '支付失败', EXPIRED: '已过期' })"
          :key="key" :value="key">{{ label }}</option></select>
      <select v-if="purpose === 'distribution'" v-model="refund" aria-label="退款状态"><option value="">全部退款状态</option>
        <option v-for="(label, key) in refunds" :key="key" :value="key">{{ label }}</option></select>
      <select v-if="purpose === 'distribution'" v-model="issue" aria-label="支付异常"><option value="">全部异常类型</option>
        <option v-for="(label, key) in paymentIssueLabels" :key="key" :value="key">{{ label }}</option></select>
      <button class="button" :disabled="pending">查询</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="table-wrap"><table><thead><tr><th>订单</th><th>用户编号</th><th>渠道</th><th>金额</th><th>支付状态</th><th v-if="purpose === 'distribution'">退款状态</th><th v-if="purpose === 'distribution'">资金状态</th><th>创建时间</th><th>操作</th></tr></thead>
      <tbody><tr v-for="row in rows" :key="row.orderId"><td class="identifier">{{ row.orderId }}</td><td class="identifier">{{ row.userId }}</td>
        <td>{{ paymentMethodName(row.paymentMethod ?? row.channel) }}</td><td>{{ money(row) }}</td><td><span class="tag" :class="row.status.toLowerCase()">{{ code(row.status) }}</span></td>
        <td v-if="purpose === 'distribution'">{{ refundLabel(row.refundStatus) }}</td>
        <td v-if="purpose === 'distribution'">{{ fundsLabel(row.fundsStatus) }}</td>
        <td>{{ date(row.createdAt) }}</td><td><button class="plain link" @click="detail = row">查看</button></td></tr></tbody></table></div>
    <p v-if="!rows.length && !error" class="empty">{{ pending ? '正在读取…' : '暂无符合条件的支付订单。' }}</p>
    <footer class="pager"><button class="button" :disabled="!page || pending" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页</span><button class="button" :disabled="rows.length < 20 || pending" @click="load(page + 1)">下一页</button></footer>
    </template>
  </section>
  <MembershipFinancePanel v-if="purpose === 'membership' && client.membershipFinance"
    :client="client.membershipFinance" @expired="emit('expired')" />
  <MembershipRecoveryPanel v-if="purpose === 'membership' && canReview && client.membershipFinance?.recovery && client.membershipFinance?.recover"
    :client="client.membershipFinance" @expired="emit('expired')" />
  <section v-if="detail && purpose !== 'membership'" class="panel summary">
    <div class="panel-head"><h2>支付详情</h2><button class="plain" @click="detail = undefined">关闭</button></div>
    <dl>
      <dt>订单号</dt><dd>{{ detail.orderId }}</dd>
      <dt>用户编号</dt><dd>{{ detail.userId }}</dd>
      <dt>订单金额</dt><dd>{{ money(detail) }}</dd>
      <dt>支付状态</dt><dd>{{ code(detail.status) }}</dd>
      <dt>失败原因</dt><dd>{{ detail.failureCode ? failureReasons[detail.failureCode] || '待核对失败原因' : '—' }}</dd>
      <template v-if="purpose === 'distribution'">
        <dt>支付渠道</dt><dd>{{ paymentMethodName(detail.paymentMethod ?? detail.channel) }}</dd>
        <dt>渠道交易号</dt><dd>{{ detail.transactionId || '—' }}</dd>
        <dt>退款状态</dt><dd>{{ refundLabel(detail.refundStatus) }}</dd>
        <dt>已退金额</dt><dd>{{ money(detail, detail.refundedAmount ?? 0) }}</dd>
        <dt>资金状态</dt><dd>{{ fundsLabel(detail.fundsStatus) }}</dd>
      </template>
    </dl>
    <a v-if="purpose === 'distribution' && canReview" class="button link" :href="orderLink('distribution', detail.orderId)">查看发行申请</a>
  </section>
  <DistributionFinancePanel v-if="detail && purpose === 'distribution' && client.distributionFinance"
    :key="detail.orderId" :order-id="detail.orderId" :client="client.distributionFinance" @expired="emit('expired')" @updated="syncRefund" />
</template>
