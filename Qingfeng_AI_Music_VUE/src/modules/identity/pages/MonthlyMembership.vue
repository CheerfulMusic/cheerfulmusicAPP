<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { locale } from '../../../shared/i18n'
import { requestJson } from '../../../shared/http/api-client'
import { trustedCheckoutUrl } from '../model/order-history'

interface Plan { code: string; priceMinor: number; credits: number }
interface Membership {
  available: boolean; plans?: Plan[]; plan?: string; status?: string
  paidUntil?: string; nextPurchaseAt?: string; cancelAtEnd?: boolean; canStop?: boolean; pendingCheckoutId?: string
  gift?: { plan: string; startsAt: string; endsAt: string; active: boolean }
}
const emit = defineEmits<{ paid: [] }>()
const en = computed(() => locale.value === 'en')
const info = ref<Membership>()
const busy = ref(false)
const error = ref(false)
const cancelled = ref(false)
const returning = new URLSearchParams(window.location.search).get('membership') === 'return'
const labels: Record<string, [string, string]> = {
  basic: ['基础', 'Basic'], standard: ['创作', 'Standard'], premium: ['进阶', 'Premium']
}
const states: Record<string, [string, string]> = {
  creating: ['正在准备结账', 'Preparing checkout'], open: ['待付款', 'Awaiting payment'],
  cancel_requested: ['正在核对取消结果', 'Confirming cancellation'],
  processing: ['正在核对首期付款', 'Verifying payment'], active: ['订阅有效', 'Active'],
  past_due: ['续费待付款', 'Payment overdue'], unpaid: ['续费未付', 'Unpaid'],
  incomplete: ['等待首期付款确认', 'Initial payment pending'], paused: ['订阅暂停', 'Paused']
}
function label(key: string, items: typeof labels) {
  return items[key]?.[en.value ? 1 : 0] ?? key
}
function updateMembership(updated: Membership) {
  const previousEnd = info.value?.paidUntil
  info.value = updated
  if (updated.paidUntil && previousEnd !== updated.paidUntil) emit('paid')
}
async function refresh() {
  busy.value = true
  error.value = false
  try { updateMembership(await requestJson<Membership>('app/stripe/membership')) }
  catch { error.value = true }
  finally { busy.value = false }
}
async function subscribe(plan: string) {
  if (busy.value || info.value?.nextPurchaseAt) return
  cancelled.value = false
  busy.value = true
  try {
    const result = await requestJson<{checkoutUrl: string}>('app/stripe/membership/checkout', 'POST', { plan }, 30000)
    window.location.assign(trustedCheckoutUrl(result.checkoutUrl, 'stripe'))
  } catch { await refresh(); error.value = !info.value?.nextPurchaseAt }
  finally { busy.value = false }
}
async function cancelCheckout() {
  const id = info.value?.pendingCheckoutId
  if (!id || busy.value) return
  busy.value = true
  cancelled.value = false
  error.value = false
  try {
    const result = await requestJson<{cancelled: boolean; membership: Membership}>(
      `app/stripe/membership/checkout/${encodeURIComponent(id)}/cancel`, 'POST', undefined, 30000)
    updateMembership(result.membership)
    cancelled.value = result.cancelled
  } catch { await refresh(); error.value = true }
  finally { busy.value = false }
}
async function completePayment() {
  busy.value = true
  try {
    const result = await requestJson<{invoiceUrl: string}>('app/stripe/membership/payment-page', 'POST', undefined, 30000)
    const url = new URL(result.invoiceUrl)
    if (url.origin !== 'https://invoice.stripe.com' || url.username || url.password) throw new Error('Invalid invoice URL')
    window.location.assign(url.href)
  } catch { await refresh(); error.value = true }
  finally { busy.value = false }
}
async function stopRenewal() {
  busy.value = true
  try { info.value = await requestJson<Membership>('app/stripe/membership/stop-renewal', 'POST', undefined, 30000); error.value = false }
  catch { error.value = true }
  finally { busy.value = false }
}
onMounted(refresh)
</script>

<template>
  <section v-if="info?.available || info?.status || info?.paidUntil || info?.nextPurchaseAt || info?.gift || returning || cancelled || error" class="membership">
    <h2>{{ en ? 'Monthly membership' : '月度会员' }}</h2>
    <p v-if="info?.plan">{{ label(info.plan, labels) }} · {{ info.nextPurchaseAt
      ? (en ? 'No active paid period' : '当前没有可用的付费周期') : label(info.status ?? '', states) }}</p>
    <p v-if="info?.paidUntil">{{ en ? 'Membership benefits until ' : '会员权益截至 ' }}{{ new Date(info.paidUntil).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
    <p v-if="info?.nextPurchaseAt" role="status">
      {{ en ? 'You can start a new membership period from ' : '新的会员周期可开通时间 ' }}{{ new Date(info.nextPurchaseAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}
    </p>
    <div v-if="info?.gift" class="gift-membership" role="status">
      <strong>{{ en ? 'Membership gift' : '后台赠送会员' }} · {{ label(info.gift.plan, labels) }}</strong>
      <p>{{ info.gift.active ? (en ? 'Active' : '已生效') : (en ? 'Scheduled' : '待生效') }}：{{ new Date(info.gift.startsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }} — {{ new Date(info.gift.endsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p>{{ en ? 'This gift includes membership time only, without credits or automatic renewal.' : '本次仅赠送会员时长，不含积分，不自动续费。' }}</p>
    </div>
    <p v-if="info?.cancelAtEnd">{{ en ? 'Automatic renewal is off.' : '已关闭自动续费。' }}</p>
    <p v-if="returning && (!info || info.status) && info?.status !== 'cancel_requested' && !info?.paidUntil && !cancelled">{{ en ? 'We are checking your payment.' : '正在核对付款结果。' }}</p>
    <p v-if="cancelled" role="status">{{ en ? 'This unpaid order has been cancelled.' : '该笔待付款订单已取消。' }}</p>
    <template v-if="info?.available && !info.gift && (!info.status || ['open','creating'].includes(info.status)) && !info.paidUntil && !info.nextPurchaseAt">
      <p>{{ en ? 'Your card is charged monthly until you cancel. Monthly credits expire at the end of each paid period.' : '授权后按月从银行卡扣款，可随时关闭续费。每期积分在该付费周期结束时清零。' }}</p>
      <div class="monthly-plans">
        <button v-for="plan in info.plans?.filter(p => !info?.plan || p.code === info.plan)" :key="plan.code" :disabled="busy" @click="subscribe(plan.code)">
          <strong>{{ label(plan.code, labels) }}</strong>
          <span>USD {{ (plan.priceMinor / 100).toFixed(2) }}{{ en ? '/month' : '/月' }}</span>
          <span>{{ plan.credits }} {{ en ? 'credits' : '积分' }}</span>
          <span>{{ en ? 'Pay by card' : '使用银行卡支付' }} →</span>
        </button>
      </div>
    </template>
    <p v-if="error" role="alert">{{ en ? 'Subscription status could not be confirmed. Refresh to check.' : '暂时无法确认订阅状态，请刷新核对。' }}</p>
    <div v-if="returning || info?.status || info?.gift || error" class="membership-actions">
      <button v-if="info?.pendingCheckoutId" type="button" :disabled="busy" @click="cancelCheckout">{{ info.status === 'cancel_requested' ? (en ? 'Check cancellation' : '核对取消结果') : (en ? 'Cancel order' : '取消订单') }}</button>
      <button v-if="['past_due','unpaid','incomplete'].includes(info?.status ?? '')" :disabled="busy" @click="completePayment">{{ en ? 'Review unpaid invoice' : '查看待付账单' }}</button>
      <button v-if="info?.canStop" :disabled="busy" @click="stopRenewal">{{ en ? 'Turn off automatic renewal' : '关闭自动续费' }}</button>
      <button type="button" :disabled="busy" @click="refresh">{{ en ? 'Refresh status' : '刷新订阅状态' }}</button>
    </div>
  </section>
</template>

<style scoped>
.membership{background:white;border:1px solid #efe5df;border-radius:20px;padding:24px;margin-bottom:24px}
h2{font-size:19px;margin:0 0 12px}p{font-size:14px;line-height:1.5}.monthly-plans{display:flex;flex-wrap:wrap;gap:12px}
button{border:1px solid #ddcfc5;background:#fff;border-radius:10px;padding:10px 14px;color:inherit;cursor:pointer}
.monthly-plans button{display:grid;gap:6px;text-align:left;flex:1;min-width:145px}button:disabled{opacity:.6;cursor:wait}
.membership-actions{display:flex;flex-wrap:wrap;gap:10px;margin-top:12px}
</style>
