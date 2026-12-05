<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, currentCreatorId, ensureCreator, requestJson } from '../../../shared/http/api-client'
import { accountState } from '../../../shared/identity/account-state'
import { announceCreditsChanged } from '../../../shared/identity/credit-balance'
import { logtoState } from '../../../shared/identity/logto-state'
import { t, locale } from '../../../shared/i18n'
import { showLoginDialog } from '../../../shared/identity/login-dialog'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import MembershipBills from './MembershipBills.vue'
import WeChatQuoteDialog, { type WeChatPayment } from './WeChatQuoteDialog.vue'
import { readPendingOrders, savePendingOrders } from '../model/payment-orders'
import { canCapturePaypal, paypalReturn } from '../model/paypal-return'
import { isPendingOrder, mergeOrderHistory, orderAmount, orderMatchesFilter, trustedCheckoutUrl, type Order, type Provider } from '../model/order-history'
import { usePaymentRefresh } from '../model/payment-refresh'

const props = withDefaults(defineProps<{ preview?: boolean; mode?: 'balance' | 'orders' }>(), { preview: false })
const ordersOnly = props.mode === 'orders'
const balanceOnly = props.mode === 'balance'
// Preview is only reachable in a development build and must never call the payment API.
const isPreview = import.meta.env.DEV && props.preview

type Credits = { enabled: boolean; balance: number; musicCost: number }
const previewPackages = [
  { credits: 100, amount: 9.9 },
  { credits: 300, amount: 25.9 },
  { credits: 700, amount: 49.9 },
]
const credits = ref<Credits>(), loading = ref(true), busy = ref(false), error = ref('')
const historyUnavailable = ref(false)
const orderNotice = ref('')
const recentOrders = ref<Order[]>([])
const wechatDialog = ref<InstanceType<typeof WeChatQuoteDialog>>()
const historyPages = ref<Record<Provider,number>>({airwallex:0,paypal:0,stripe:0})
const moreHistory = ref<Record<Provider,boolean>>({airwallex:false,paypal:false,stripe:false})
const loadingMore = ref(false), billsRefresh = ref(0)
const readingHistory = ref(false)
const hasMoreHistory = computed(() => Object.values(moreHistory.value).some(Boolean))
const historyBase = (provider: Provider) => provider === 'paypal' ? 'app/paypal/orders' : provider === 'stripe' ? 'app/stripe/orders' : 'app/payments/orders'
const orderPeriod = ref<number>(0)
const filters = [
  { id: 'all', label: '全部' },
  { id: 'pending', label: '待处理' },
  { id: 'paid', label: '已完成' },
  { id: 'closed', label: '已关闭' },
  { id: 'refund', label: '退款' },
] as const
const orderFilter = ref<typeof filters[number]['id']>('all')
const expandedOrder = ref('')
const orderKey = (order: Order) => `${order.provider}:${order.orderId}`
function paymentMethodLabel(order: Order) {
  if (order.provider === 'paypal') return 'PayPal'
  if (order.paymentMethod === 'wechat_pay') return t('微信支付')
  if (order.paymentMethod === 'apple_pay') return 'Apple Pay'
  if (order.paymentMethod === 'card') return t('银行卡')
  return t('付款方式未记录')
}
const visibleOrders = computed(() => {
  if (ordersOnly) {
    const filter = orderFilter.value
    return recentOrders.value.filter(order => orderMatchesFilter(order, filter))
  }
  if (!orderPeriod.value) return recentOrders.value
  const now = Date.now()
  const cutoff = now - orderPeriod.value * 24 * 60 * 60 * 1000
  return recentOrders.value.filter(order => {
    const created = Date.parse(order.createdAt ?? '')
    return created >= cutoff && created <= now
  })
})
const paypalApproved = ref<string[]>([])
const balanceUnavailable = ref(false)
const signedIn = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const orderOwner = computed(() => JSON.stringify([
  accountState.value.authenticated, accountState.value.email, accountState.value.name,
  logtoState.value.authenticated, logtoState.value.email, logtoState.value.phoneMasked, logtoState.value.name,
]))
let loadEpoch = 0
async function load(options?: { silent?: boolean }) {
  const epoch = ++loadEpoch
  readingHistory.value=true
  const silent = options?.silent === true
  if (!silent) loading.value = true
  error.value = ''; orderNotice.value = ''; historyUnavailable.value = false
  if (isPreview) {
    credits.value = { enabled: true, balance: 0, musicCost: 5 }
    loading.value = false
    return
  }
  try {
    await ensureCreator()
    if (epoch !== loadEpoch) return
    const creatorId = currentCreatorId()
    if (signedIn.value && !balanceOnly) {
      let stillPending = false
      let recent: Order[] = []
      let paidAny = false
      let financialChanged = false
      let paypalLimitOrder: string | undefined
      let failedHistory = false
      for (const provider of ['airwallex','paypal','stripe'] as const) {
        const base = historyBase(provider)
        let history: { orders: Omit<Order, 'provider'>[] }
        try {
          const orders: Omit<Order,'provider'>[] = []
          for(let page=0;page<=historyPages.value[provider];page++) {
            const result=await requestJson<{orders:Omit<Order,'provider'>[];hasMore?:boolean}>(base+(page?`?page=${page}`:''))
            if(epoch !== loadEpoch || currentCreatorId() !== creatorId) return
            orders.push(...result.orders)
            moreHistory.value[provider]=result.hasMore === true
            if(!result.hasMore) { historyPages.value[provider]=page;break }
          }
          history={orders}
        }
        catch { failedHistory = true; recent=mergeOrderHistory(recent,recentOrders.value.filter(order=>order.provider===provider));continue }
        recent = mergeOrderHistory(recent, history.orders.map(order => ({ ...order, provider })))
        if(history.orders.some(order=>order.status==='PAID' && recentOrders.value.some(previous=>previous.provider===provider && previous.orderId===order.orderId && isPendingOrder(previous.status))))paidAny=true
        if(history.orders.some(order=>recentOrders.value.some(previous=>previous.provider===provider && previous.orderId===order.orderId && (previous.financialState!==order.financialState || previous.refundMinor!==order.refundMinor))))financialChanged=true
        const unresolved = history.orders.filter(order => isPendingOrder(order.status))
        const pending = [...new Set([...unresolved.map(order => order.orderId), ...readPendingOrders(localStorage, creatorId, provider)])]
        const returned = provider === 'paypal' ? paypalReturn(window.location.search) : null
        const returnedNeedsReview = history.orders.some(order => order.orderId === returned?.orderId && (order.paymentReviewRequired || order.legacyReadOnly))
        if (returned && !returned.approved && pending.includes(returned.orderId) && currentCreatorId() === creatorId) {
          if (!returnedNeedsReview) {
            try { await requestJson(`${base}/${encodeURIComponent(returned.orderId)}/close`, 'POST', undefined, 30000) } catch { /* The following lookup is authoritative. */ }
          }
          savePendingOrders(localStorage, creatorId, readPendingOrders(localStorage, creatorId, 'paypal-approved').filter(id => id !== returned.orderId), 'paypal-approved')
          const clean = new URL(window.location.href); clean.searchParams.delete('paypal_cancel'); clean.searchParams.delete('token'); clean.searchParams.delete('PayerID'); window.history.replaceState(window.history.state, '', clean.pathname + clean.search + clean.hash)
        }
        if (returned && canCapturePaypal(returned, pending, currentCreatorId() === creatorId)) {
          savePendingOrders(localStorage, creatorId, [...readPendingOrders(localStorage, creatorId, 'paypal-approved'), returned.orderId], 'paypal-approved')
          // Remove the return hint before the POST: a network timeout must not trigger an automatic retry.
          const clean = new URL(window.location.href); clean.searchParams.delete('paypal_order'); clean.searchParams.delete('paypal_cancel'); clean.searchParams.delete('token'); clean.searchParams.delete('PayerID'); window.history.replaceState(window.history.state, '', clean.pathname + clean.search + clean.hash)
          if (!returnedNeedsReview) {
            try { await requestJson(`${base}/${encodeURIComponent(returned.orderId)}/capture`, 'POST', undefined, 30000) }
            catch (failure) { if (failure instanceof ApiError && failure.code === 'PAYPAL_AMOUNT_LIMIT') paypalLimitOrder = returned.orderId }
          }
        }
        const paid: string[] = []
        for (const id of pending) {
          const existing = unresolved.find(order => order.orderId === id)
          try {
            const result = await requestJson<Omit<Order,'provider'>>(`${base}/${encodeURIComponent(id)}`)
            if (currentCreatorId() !== creatorId || result.orderId !== id) throw new Error('Identity or order changed')
            const updated: Order = {...existing, ...result, provider}
            recent = mergeOrderHistory(recent, [updated])
            if (!isPendingOrder(updated.status)) { paid.push(id); if (result.status === 'PAID') paidAny = true }
            else stillPending = true
          } catch { const unknown: Order = {...existing || {orderId:id,status:'UNKNOWN' as const},provider}; stillPending = true; recent = mergeOrderHistory(recent, [unknown]) }
        }
        if (currentCreatorId() !== creatorId) return
        if (paid.length) savePendingOrders(localStorage, creatorId, readPendingOrders(localStorage, creatorId, provider).filter(id => !paid.includes(id)),provider)
        if (provider === 'paypal') {
          const approved = readPendingOrders(localStorage, creatorId, 'paypal-approved').filter(id => !paid.includes(id))
          if (paid.length) savePendingOrders(localStorage, creatorId, approved, 'paypal-approved')
          paypalApproved.value = approved
        }
      }
      if (epoch !== loadEpoch) return
      recentOrders.value = recent
      if(silent) billsRefresh.value++
      historyUnavailable.value = failedHistory
      if (failedHistory) orderNotice.value = '暂时无法核对全部订单，请稍后刷新再购买。'
      else if (paypalLimitOrder && recent.some(order => order.orderId === paypalLimitOrder && isPendingOrder(order.status))) orderNotice.value = paypalLimitNotice()
      else if (stillPending) orderNotice.value = '有订单仍待确认，请稍后刷新；请先核对付款记录，避免重复支付。'
      else if (paidAny) orderNotice.value = '支付已确认，积分余额已更新。'
      if (ordersOnly && (paidAny || financialChanged)) announceCreditsChanged()
    }
    if (ordersOnly) return
    const balance = await requestJson<Credits>('app/credits').catch(() => undefined)
    if (epoch !== loadEpoch) return
    credits.value = balance
    balanceUnavailable.value = balance === undefined
  } catch {
    if (epoch === loadEpoch) error.value = ordersOnly ? '订单暂时无法读取，请稍后刷新。' : '暂时无法读取积分信息，请稍后重试。'
  }
  finally { if (epoch === loadEpoch) { loading.value = false; readingHistory.value=false } }
}
async function loadMore() {
  if(readingHistory.value || loading.value || busy.value || loadingMore.value || !hasMoreHistory.value) return
  loadingMore.value=true
  const owner=currentCreatorId(), epoch=loadEpoch
  try {
    for(const provider of ['airwallex','paypal','stripe'] as const) {
      if(!moreHistory.value[provider]) continue
      const page=historyPages.value[provider]+1
      const result=await requestJson<{orders:Omit<Order,'provider'>[];hasMore?:boolean}>(`${historyBase(provider)}?page=${page}`)
      if(owner!==currentCreatorId() || epoch!==loadEpoch) return
      recentOrders.value=mergeOrderHistory(recentOrders.value,result.orders.map(order=>({...order,provider})))
      historyPages.value[provider]=page;moreHistory.value[provider]=result.hasMore===true
    }
  } catch { orderNotice.value='更多订单暂时无法读取，请稍后重试。' }
  finally { loadingMore.value=false }
}
async function retryPaypal(order: Order) {
  if (isPreview || busy.value || order.provider !== 'paypal' || order.paymentReviewRequired || order.legacyReadOnly) return
  const creatorId = currentCreatorId()
  if (!creatorId || !readPendingOrders(localStorage, creatorId, 'paypal-approved').includes(order.orderId)) return
  busy.value = true
  let limitReached = false
  try {
    const result = await requestJson<Pick<Order, 'status'>>(`app/paypal/orders/${encodeURIComponent(order.orderId)}/capture`, 'POST', undefined, 30000)
    if (result.status === 'PAID' && currentCreatorId() === creatorId) announceCreditsChanged()
  } catch (failure) { limitReached = failure instanceof ApiError && failure.code === 'PAYPAL_AMOUNT_LIMIT' }
  finally { busy.value = false }
  if (currentCreatorId() === creatorId) {
    await load()
    if (limitReached && recentOrders.value.some(item => item.orderId === order.orderId && isPendingOrder(item.status))) orderNotice.value = paypalLimitNotice()
  }
}
const paypalLimitNotice = () => locale.value === 'en'
  ? 'PayPal declined this amount. Check or close this order before changing the amount or payment method.'
  : 'PayPal 拒绝了本次金额。请先核对或关闭原订单，再调整金额或更换支付方式。'
const paypalReviewNotice = 'PayPal 订单待核对，请先查看付款记录。'
async function resumePaypal(order: Order) {
  if (isPreview || busy.value || order.provider !== 'paypal' || order.status !== 'PENDING' || order.paymentReviewRequired || order.legacyReadOnly) return
  const creatorId = currentCreatorId()
  if (!creatorId) return
  busy.value = true; error.value = ''; orderNotice.value = ''
  try {
    const result = await requestJson<{orderId:string;status:'CHECKOUT'|'APPROVED'|'PAID'|'PENDING'|'CANCELLED';checkoutUrl?:string;paymentReviewRequired?:boolean}>(`app/paypal/orders/${encodeURIComponent(order.orderId)}/resume`, 'POST', undefined, 60000)
    if (creatorId !== currentCreatorId() || result.orderId !== order.orderId) throw new Error('Identity or order changed')
    if (result.status === 'CHECKOUT' && result.checkoutUrl) { window.location.assign(trustedCheckoutUrl(result.checkoutUrl, 'paypal')); return }
    if (result.status === 'APPROVED') {
      const approved = [...readPendingOrders(localStorage, creatorId, 'paypal-approved'), order.orderId]
      savePendingOrders(localStorage, creatorId, approved, 'paypal-approved')
      paypalApproved.value = approved
      orderNotice.value = 'PayPal 已授权，请点击重新确认支付以完成付款。'
    } else if (result.status === 'PAID') {
      announceCreditsChanged()
      await load()
    } else if (result.paymentReviewRequired || result.status === 'CANCELLED') {
      await load()
      const current = recentOrders.value.find(item => item.provider === 'paypal' && item.orderId === order.orderId)
      if (currentCreatorId() === creatorId && current?.paymentReviewRequired) orderNotice.value = paypalReviewNotice
    } else { throw new Error('Unknown status') }
  } catch { orderNotice.value = '暂时无法恢复支付，请稍后刷新并核对订单状态。' }
  finally { busy.value = false }
}
async function resumeStripe(order: Order) {
  if (isPreview || busy.value || order.provider !== 'stripe' || !isPendingOrder(order.status)) return
  const creatorId = currentCreatorId()
  if (!creatorId) return
  busy.value = true; error.value = ''; orderNotice.value = ''
  try {
    const result = await requestJson<Pick<Order, 'orderId' | 'status'> & WeChatPayment>(`app/stripe/orders/${encodeURIComponent(order.orderId)}/resume`, 'POST', undefined, 60000)
    if (creatorId !== currentCreatorId() || result.orderId !== order.orderId) throw new Error('Identity or order changed')
    if (result.status === 'PAID' || result.status === 'CANCELLED' || result.status === 'FAILED') {
      if (result.status === 'PAID') announceCreditsChanged()
      await load()
      if (currentCreatorId() === creatorId) {
        orderNotice.value = result.status === 'PAID' ? '付款已确认。'
          : result.status === 'CANCELLED' ? '订单已取消，原支付链接已关闭。' : '原订单支付失败。'
      }
      return
    }
    if (result.wechatQrData || result.wechatH5Url) { await wechatDialog.value?.showPayment(result); return }
    if (result.checkoutUrl) { window.location.assign(trustedCheckoutUrl(result.checkoutUrl, 'stripe')); return }
    if (isPendingOrder(result.status)) orderNotice.value = '原订单仍在核对中，请勿重复付款。'
  } catch {
    if (currentCreatorId() === creatorId) orderNotice.value = '暂时无法恢复支付，请稍后刷新并核对订单状态。'
  }
  finally { busy.value = false }
}
async function cancelStripe(order: Order) {
  if (isPreview || busy.value || order.provider !== 'stripe' || order.status !== 'PENDING') return
  const creatorId = currentCreatorId()
  if (!creatorId || !window.confirm(t('确认取消此订单？已付款或支付处理中的订单不会取消。'))) return
  busy.value = true; error.value = ''; orderNotice.value = ''
  let notice = '取消未成功，订单可能已授权或状态尚未确认；请刷新核对，勿重复付款。'
  try {
    const result = await requestJson<{orderId:string;status:string}>(`app/stripe/orders/${encodeURIComponent(order.orderId)}/cancel`, 'POST', undefined, 60000)
    if (currentCreatorId() !== creatorId || result.orderId !== order.orderId) return
    if (result.status === 'CANCELLED') notice = '订单已取消，原支付链接已关闭。'
    else if (result.status === 'PAID') { notice = '订单已付款，不能取消；积分余额已更新。'; announceCreditsChanged() }
  } catch { /* Unknown outcomes remain visible until authoritative reconciliation. */ }
  finally { busy.value = false }
  if (currentCreatorId() === creatorId) {
    await load()
    if (currentCreatorId() === creatorId) orderNotice.value = notice
  }
}
async function cancelPaypal(order: Order) {
  if (isPreview || busy.value || order.provider !== 'paypal' || order.status !== 'PENDING' || order.cancellationRequested || order.legacyReadOnly) return
  const creatorId = currentCreatorId()
  if (!creatorId) return
  busy.value = true
  let failed = false
  let acknowledged = false
  try {
    const result = await requestJson<Pick<Order, 'orderId'|'status'|'cancellationRequested'>>(`app/paypal/orders/${encodeURIComponent(order.orderId)}/close`, 'POST', undefined, 30000)
    if (currentCreatorId() !== creatorId || result.orderId !== order.orderId) throw new Error('Identity or order changed')
    acknowledged = result.cancellationRequested === true
    if (result.status === 'PAID') announceCreditsChanged()
  } catch { failed = true }
  try { if (currentCreatorId() === creatorId) await load() }
  finally { busy.value = false }
  if (currentCreatorId() !== creatorId) return
  const current = recentOrders.value.find(item => item.provider === 'paypal' && item.orderId === order.orderId)
  if (current?.cancellationRequested || (!current && acknowledged)) orderNotice.value = '取消申请已记录，正在核对 PayPal 付款状态。'
  else if (failed && (!current || isPendingOrder(current.status))) orderNotice.value = '取消未成功，订单可能已授权或状态尚未确认；请刷新核对，勿重复付款。'
  else if (current?.paymentReviewRequired) orderNotice.value = paypalReviewNotice
}
const previewPrice = (amount: number) => new Intl.NumberFormat(locale.value, { style: 'currency', currency: 'USD' }).format(amount)
function orderTime(value?: string) {
  if (!value || Number.isNaN(Date.parse(value))) return ''
  return new Intl.DateTimeFormat(locale.value, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
}
function orderStatus(status: Order['status']) {
  return status === 'PAID' ? '支付已确认' : status === 'CANCELLED' ? '已取消支付' : status === 'FAILED' ? '支付失败' : status === 'PENDING' ? '订单等待支付确认' : status === 'CREATING' ? '订单创建状态待核对' : '订单状态暂无法确认'
}
function orderBadge(order: Order) {
  if (order.financialState === 'REFUNDED') return { label: '已退款', tone: 'closed' }
  if (order.financialState === 'PARTIAL_REFUND') return { label: '部分退款', tone: 'checking' }
  if (order.financialState === 'REVIEW' || order.status === 'PAID' && order.paymentReviewRequired) return { label: '待核对', tone: 'checking' }
  if (order.status === 'PAID') return { label: '已完成', tone: 'paid' }
  if (order.status === 'CANCELLED') return { label: '已关闭', tone: 'closed' }
  if (order.status === 'FAILED') return { label: '支付失败', tone: 'closed' }
  if (order.cancellationRequested) return { label: '取消待核对', tone: 'checking' }
  if (order.paymentReviewRequired) return { label: '待核对', tone: 'checking' }
  if (order.status === 'PENDING' && !(order.provider === 'paypal' && paypalApproved.value.includes(order.orderId))) return { label: '待支付', tone: 'due' }
  return { label: '确认中', tone: 'checking' }
}
usePaymentRefresh({enabled:()=>signedIn.value && !balanceOnly && !isPreview,
  busy:()=>readingHistory.value || loading.value || busy.value || loadingMore.value,
  pending:()=>recentOrders.value.some(order=>isPendingOrder(order.status) || order.paymentReviewRequired),
  refresh:()=>load({silent:true}),
})
onMounted(() => load())
onUnmounted(() => { ++loadEpoch })
watch(() => ordersOnly ? orderOwner.value : signedIn.value, () => {
  expandedOrder.value = ''
  paypalApproved.value = []
  recentOrders.value=[]
  historyPages.value={airwallex:0,paypal:0,stripe:0}
  moreHistory.value={airwallex:false,paypal:false,stripe:false}
  void load()
})
</script>
<template>
  <WeChatQuoteDialog ref="wechatDialog" @refresh="load()" />
  <section :id="balanceOnly ? undefined : 'payment-orders'" :class="ordersOnly ? 'order-page' : ['credits-section', { 'balance-only': balanceOnly }]" :aria-label="t(ordersOnly ? '我的订单' : '创作积分')">
    <header v-if="ordersOnly" class="order-heading">
      <h1>{{ t('我的订单') }}</h1>
      <button v-if="signedIn" type="button" class="order-refresh" :disabled="loading || busy" @click="load()">
        <NavIcon name="clock" />{{ t('已付款但状态未更新？请先刷新订单。') }}
      </button>
    </header>
    <div v-else class="credits-head">
      <NavIcon v-if="balanceOnly" name="coins" />
      <div><span v-if="!balanceOnly" class="eyebrow">{{ t('为下一首歌准备') }}</span><h2>{{ t('创作积分') }}</h2><p>{{ t('购买积分，用于创作歌曲。') }}</p></div>
      <button v-if="!balanceOnly || error || balanceUnavailable" type="button" class="refresh" :disabled="loading || busy" @click="load()">{{ t('刷新') }}</button>
    </div>
    <div v-if="!isPreview && !props.mode" class="recharge-entry">
      <RouterLink class="recharge-link" to="/recharge">{{ t('充值积分') }}</RouterLink>
    </div>
    <div v-if="ordersOnly && signedIn" class="order-filters" role="group" :aria-label="t('订单状态')">
      <button v-for="filter in filters" :key="filter.id" type="button" :aria-pressed="filter.id === orderFilter"
        @click="orderFilter = filter.id; expandedOrder = ''">{{ t(filter.label) }}</button>
    </div>
    <p v-if="loading" class="subtle" role="status">{{ t(ordersOnly ? '正在读取订单…' : '正在读取积分…') }}</p>
    <p v-else-if="error" class="error" role="alert">{{ t(error) }}</p>
    <div v-else-if="ordersOnly && !signedIn" class="order-sign-in">
      <p>{{ t('登录后查看你的订单。') }}</p>
      <button type="button" class="recharge-link" @click="showLoginDialog">{{ t('登录/注册') }}</button>
    </div>
    <template v-else>
      <div v-if="!ordersOnly && credits && (signedIn || credits.enabled)" class="balance"><span>{{ t('可用积分') }}</span><strong>{{ credits.balance }}</strong><small v-if="credits.enabled && !balanceOnly">{{ t('每次歌曲生成消耗 {count} 积分', {count: credits.musicCost}) }}</small></div>
      <p v-if="orderNotice" class="subtle" role="status">{{ t(orderNotice) }}</p>
      <p v-if="balanceUnavailable" class="subtle" role="status">{{ t('暂时无法读取积分信息，请稍后重试。') }}</p>
      <MembershipBills v-if="signedIn && !balanceOnly && !isPreview" :key="orderOwner" :exclude-we-chat="true" :filter="orderFilter" :refresh-token="billsRefresh" />
      <component :is="ordersOnly ? 'div' : 'details'" v-if="signedIn && !balanceOnly" :class="{ history: !ordersOnly }">
        <summary v-if="!ordersOnly">{{ t('我的订单') }}</summary>
        <p v-if="!ordersOnly" class="history-help">{{ t('待付款订单可继续支付或申请取消；是否可取消由服务端核对付款状态。') }}</p>
        <label v-if="recentOrders.length && !ordersOnly" class="order-period">
          {{ t('下单时间') }}
          <select v-model="orderPeriod">
            <option :value="0">{{ t('全部时间') }}</option>
            <option v-for="days in [7, 30, 90]" :key="days" :value="days">{{ t('最近 {count} 天', { count: days }) }}</option>
          </select>
        </label>
        <p v-if="!recentOrders.length" class="subtle">{{ t(historyUnavailable ? '订单暂时无法读取，请稍后刷新。' : '暂无订单。') }}</p>
        <p v-else-if="!visibleOrders.length" class="subtle" role="status">{{ t(ordersOnly ? '此状态下暂无订单。' : '这段时间内暂无订单。') }}</p>
        <template v-else>
        <div v-if="ordersOnly" class="order-columns" aria-hidden="true">
          <span>{{ t('订单') }}</span><span>{{ t('金额') }}</span><span>{{ t('状态') }}</span><span>{{ t('操作') }}</span>
        </div>
        <ul class="orders"><li v-for="order in visibleOrders" :key="orderKey(order)">
          <div v-if="ordersOnly" class="order-title"><strong>{{ order.purchaseKind==='MONTH' ? (locale==='en' ? 'WeChat monthly pass' : '微信月卡') : order.purchaseKind==='UPGRADE' ? (locale==='en' ? 'Membership upgrade' : '会员升级') : t(order.topupEndsAt ? '会员增量包' : '积分充值') }}</strong><span v-if="order.topupEndsAt">{{ t('积分到期时间') }} · {{ orderTime(order.topupEndsAt) }}</span><span v-if="order.lateTopupReceipt">{{ t(order.topupRefundStatus === 'REFUNDED' ? '已核实全额退款' : order.topupRefundStatus === 'PARTIAL' ? '已核实部分退款，剩余款项待核对' : '此款在原周期结束后确认，请凭订单号查询退款处理。') }}</span><span>{{ t('订单号') }}：{{ order.orderId }}</span></div>
          <div v-else><strong>{{ t(order.paymentReviewRequired ? orderBadge(order).label : orderStatus(order.status)) }}</strong> · {{ paymentMethodLabel(order) }}<template v-if="order.credits != null"> · {{ order.creditsExact ?? order.credits }} {{ t('积分') }}</template><template v-if="orderTime(order.createdAt)"> · {{ orderTime(order.createdAt) }}</template></div>
          <div v-if="ordersOnly || orderAmount(order)" class="order-amount"><span v-if="ordersOnly" class="order-mobile-label">{{ t('金额') }}</span>{{ orderAmount(order) || '—' }}</div>
          <div v-if="ordersOnly" class="order-badge" :data-tone="orderBadge(order).tone">{{ t(orderBadge(order).label) }}</div>
          <div v-else class="order-number">{{ t('订单号') }}：<code>{{ order.orderId }}</code></div>
          <div v-if="isPendingOrder(order.status) && order.provider === 'paypal'" class="order-actions">
            <template v-if="order.paymentReviewRequired || order.legacyReadOnly">
              <button type="button" class="order-action plain" :disabled="busy" @click="load()">{{ t('刷新状态') }}</button>
              <button v-if="order.status === 'PENDING' && !order.cancellationRequested && !order.legacyReadOnly" type="button" class="order-action cancel-order" :disabled="busy" @click="cancelPaypal(order)">{{ t('申请取消') }}</button>
            </template>
            <template v-else>
            <button v-if="paypalApproved.includes(order.orderId)" type="button" class="order-action primary" :disabled="busy" @click="retryPaypal(order)">{{ t('重新确认支付') }}</button>
            <button v-else-if="order.status === 'PENDING'" type="button" class="order-action primary" :disabled="busy" @click="resumePaypal(order)">{{ t('继续支付') }}</button>
            <button v-if="order.status === 'PENDING'" type="button" class="order-action cancel-order" :disabled="busy" @click="cancelPaypal(order)">{{ t('取消订单') }}</button>
            <button v-else-if="ordersOnly && !paypalApproved.includes(order.orderId)" type="button" class="order-action plain" :disabled="busy" @click="load()">{{ t('刷新状态') }}</button>
            <p v-else-if="!ordersOnly" class="subtle">{{ t('订单创建结果尚未确认，请刷新核对，暂不能直接取消。') }}</p>
            </template>
          </div>
          <div v-if="isPendingOrder(order.status) && order.provider === 'stripe'" class="order-actions">
            <button v-if="ordersOnly && order.status !== 'PENDING'" type="button" class="order-action plain" :disabled="busy" @click="load()">{{ t('刷新状态') }}</button>
            <button v-else type="button" class="order-action primary" :disabled="busy" @click="resumeStripe(order)">{{ t(ordersOnly ? '继续支付' : '继续核对订单') }}</button>
            <button v-if="order.status === 'PENDING'" type="button" class="order-action cancel-order" :disabled="busy" @click="cancelStripe(order)">{{ t('取消订单') }}</button>
            <p v-else-if="!ordersOnly" class="subtle">{{ t('订单创建结果尚未确认，请刷新核对，暂不能直接取消。') }}</p>
          </div>
          <div v-if="ordersOnly && (order.provider === 'airwallex' || !isPendingOrder(order.status))" class="order-actions">
            <button v-if="isPendingOrder(order.status)" type="button" class="order-action plain" :disabled="busy" @click="load()">{{ t('刷新状态') }}</button>
            <button v-else type="button" class="order-action plain" :aria-expanded="expandedOrder === orderKey(order)"
              @click="expandedOrder = expandedOrder === orderKey(order) ? '' : orderKey(order)">{{ t(expandedOrder === orderKey(order) ? '收起详情' : '查看详情') }}</button>
          </div>
          <dl v-if="ordersOnly && expandedOrder === orderKey(order) && !isPendingOrder(order.status)" class="order-details">
            <div><dt>{{ t('状态') }}</dt><dd>{{ t(order.financialState && order.financialState !== 'PAID' ? orderBadge(order).label : orderStatus(order.status)) }}</dd></div>
            <div v-if="order.refundMinor && order.currency"><dt>{{ t('退款金额') }}</dt><dd>{{ order.currency }} {{ (order.refundMinor / 100).toFixed(2) }}</dd></div>
            <div><dt>{{ t('支付方式') }}</dt><dd>{{ paymentMethodLabel(order) }}</dd></div>
            <div v-if="order.credits != null"><dt>{{ t('积分') }}</dt><dd>{{ order.creditsExact ?? order.credits }}</dd></div>
            <div v-if="orderTime(order.createdAt)"><dt>{{ t('下单时间') }}</dt><dd>{{ orderTime(order.createdAt) }}</dd></div>
          </dl>
        </li></ul>
        </template>
        <button v-if="hasMoreHistory" type="button" class="order-action" :disabled="readingHistory || loading || busy || loadingMore" @click="loadMore">{{ t(loadingMore ? '正在读取订单…' : '加载更多订单') }}</button>
      </component>
      <template v-if="isPreview">
        <div class="selection-head"><div><h3>{{ t('选择积分套餐') }}</h3><p>{{ t('选择适合你的创作计划。') }}</p></div><span class="currency-label">USD $</span></div>
        <section class="provider-section" aria-label="PayPal">
          <div class="provider-label">{{ t('支付方式') }} · PayPal</div>
          <div class="packages">
            <article v-for="item in previewPackages" :key="item.credits" class="package">
              <div class="package-top"><span class="package-caption">{{ t('创作积分') }}</span><span aria-hidden="true">✦</span></div>
              <strong>{{ item.credits }} <small>{{ t('积分') }}</small></strong>
              <p class="package-price">{{ previewPrice(item.amount) }}</p>
              <button type="button" class="buy-button" @click="orderNotice = '这是界面预览，不会产生订单或扣款。'">{{ t('选择此套餐') }}</button>
            </article>
          </div>
        </section>
        <p class="subtle">{{ t('支付完成后，积分将在确认到账后发放。') }}</p>
      </template>
    </template>
    <RouterLink v-if="balanceOnly" class="recharge-link" to="/recharge">{{ t('充值积分') }}</RouterLink>
  </section>
</template>
<style scoped>
.history summary { cursor: pointer; font-size: 21px; font-weight: 700; }
.order-period { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; font-size: 13px; color: var(--text); }
.order-period select { min-height: 44px; padding: 8px 12px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); color: var(--text); font: inherit; }
#payment-orders{scroll-margin-top:110px}.history{padding:22px;border:2px solid #ee8069;border-radius:16px;background:#fff8f4}.history h3{font-size:21px!important}.history-help{font-size:13px;color:var(--muted);line-height:1.7}.history .orders li{padding:18px;background:var(--surface)}.order-number{margin-top:8px}.order-actions{display:flex;gap:12px;flex-wrap:wrap;margin-top:14px}.order-action{min-height:44px;padding:10px 22px;border-radius:10px;border:1px solid #e27660;font-size:14px;font-weight:700;cursor:pointer}.order-action.primary{background:#ed614b;color:#fff}.order-action.cancel-order{background:var(--surface);color:#b94432}.order-action:disabled{opacity:.5;cursor:wait}

.credits-section { margin-top:34px; padding:26px; border:1px solid var(--line); border-radius:20px; background:var(--surface); }
.credits-head { display:flex; align-items:start; justify-content:space-between; gap:16px; }
.recharge-entry { margin-bottom:20px; }
.recharge-link { display:inline-flex; align-items:center; min-height:44px; padding:10px 22px; border-radius:10px; background:var(--accent); color:var(--on-accent); font-weight:700; }
.recharge-link:hover { background:#e94935; }
.credits-head h2 { margin:6px 0; font-size:20px; }.credits-head p,.subtle { color:var(--muted); font-size:13px; line-height:1.7; }.credits-head p { margin:0 0 18px; }.eyebrow { color:var(--accent-text); font-size:11px; font-weight:700; letter-spacing:.08em; }
.refresh { color:var(--accent-text); font-size:12px; }.balance { display:flex; align-items:baseline; gap:12px; margin:8px 0 20px; }.balance span,.balance small { color:var(--muted); font-size:12px; }.balance strong { color:var(--accent-text); font-size:28px; }
.history { margin:20px 0; }.history h3 { font-size:15px; margin:0 0 10px; }.orders { list-style:none; padding:0; color:var(--muted); font-size:12px; line-height:1.8; overflow-wrap:anywhere; }.orders li { padding:10px 12px; margin:8px 0; border:1px solid var(--line); border-radius:10px; }.orders strong { color:var(--text); }
.selection-head p { margin:5px 0 0; color:var(--muted); font-size:12px; }
.selection-head { display:flex; justify-content:space-between; align-items:center; gap:16px; margin:24px 0 16px; }.selection-head h3 { margin:0; font-size:15px; }
.provider-label { margin:14px 0 9px; color:var(--muted); font-size:12px; font-weight:600; }.packages { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:12px; margin-bottom:18px; }.package { padding:18px; border:1px solid var(--line); border-radius:15px; background:var(--surface-raised); }.package-top { display:flex; justify-content:space-between; gap:8px; color:var(--accent-text); margin-bottom:14px; }.package-caption { font-size:12px; }.package strong { font-size:25px; }.package small { font-size:12px; font-weight:400; }.package-price { margin:8px 0 18px; color:var(--muted); font-size:14px; }.buy-button { width:100%; padding:10px 12px; border:1px solid var(--line); border-radius:10px; background:var(--surface); font-size:12px; font-weight:700; }.buy-button:disabled,.refresh:disabled { opacity:.5; cursor:not-allowed; }.error { color:var(--danger); font-size:12px; }
.credits-section.balance-only { margin: 0; padding: 0; border: 0; background: transparent; }
.balance-only .credits-head { justify-content: flex-start; align-items: flex-start; gap: 15px; }
.balance-only .credits-head svg { width: 28px; height: 28px; margin-top: 3px; color: var(--accent-text); flex: none; }
.balance-only .credits-head h2 { margin: 0; font-size: 24px; }
.balance-only .credits-head p { margin: 3px 0 0; color: #4c4947; }
.balance-only .balance { align-items: baseline; margin: 17px 0 14px; }
.balance-only .balance span { font-size: 14px; color: #4c4947; }
.balance-only .balance strong { color: #191715; font-size: clamp(34px, 4vw, 48px); line-height: 1.2; }
.balance-only .recharge-link { width: min(100%, 180px); justify-content: center; background: #e72816; color: white; }
.order-page { --order-line: #dedbd6; --order-ink: #171614; --order-muted: #514d49; color: var(--order-ink); }
.order-heading { display: flex; justify-content: space-between; align-items: center; gap: 18px; margin-bottom: 26px; }
.order-heading h1 { margin: 0; color: var(--order-ink); font-size: clamp(32px, 4vw, 48px); line-height: 1.15; letter-spacing: -.04em; }
.order-refresh { display: inline-flex; align-items: center; gap: 8px; min-height: 44px; color: #862f14; font-size: 15px; font-weight: 600; text-align: start; }
.order-refresh svg { width: 20px; height: 20px; flex: none; }
.order-refresh:hover:not(:disabled) { text-decoration: underline; }
.order-refresh:disabled { opacity: .6; }
.order-filters { display: flex; gap: 4px; padding: 4px; border-radius: 14px; background: #eae7e2; }
.order-filters button { min-width: min(25%, 128px); min-height: 44px; padding: 5px 12px; border-radius: 10px; color: var(--order-ink); font-weight: 650; }
.order-filters button[aria-pressed="true"] { background: white; color: #bb2617; }
.order-columns, .order-page .orders li { display: grid; grid-template-columns: minmax(0, 2.4fr) minmax(0, .85fr) minmax(0, .7fr) minmax(142px, 1fr); align-items: center; gap: 16px; padding: 16px 22px; }
.order-columns { margin-top: 16px; color: var(--order-muted); font-weight: 620; }
.order-columns span:last-child { text-align: right; }
.order-page .orders { margin: 0; }
.order-page .orders li { margin: 0 0 14px; min-height: 96px; border-color: var(--order-line); border-radius: 13px; background: #fff; color: var(--order-ink); font-size: 14px; }
.order-title { display: grid; gap: 2px; }
.order-page .order-title strong, .order-page .order-amount { color: var(--order-ink); font-size: clamp(16px, 2vw, 21px); line-height: 1.2; font-weight: 720; }
.order-title span { color: var(--order-muted); font-size: 13px; }
.order-mobile-label { display: none; }
.order-badge { justify-self: start; display: inline-flex; gap: 7px; align-items: center; padding: 4px 11px; border-radius: 999px; background: #eeece8; color: #4f4841; font-weight: 650; }
.order-badge::before { content: ''; width: 7px; height: 7px; border-radius: 50%; background: currentColor; flex: none; }
.order-badge[data-tone="due"] { background: #fce9e7; color: #b92617; }
.order-badge[data-tone="checking"] { background: #fcf3dc; color: #835500; }
.order-badge[data-tone="paid"] { background: #e6f3e9; color: #17653c; }
.order-page .order-actions { justify-content: flex-end; column-gap: 8px; row-gap: 3px; margin: 0; }
.order-page .order-action { padding: 7px 12px; border: 0; color: var(--order-ink); font-size: 14px; }
.order-page .order-action:hover:not(.primary):not(:disabled) { background: #f5f2ed; }
.order-page .order-action.primary { background: #252422; color: white; }
.order-page .order-action.primary:hover:not(:disabled) { background: #3e3b37; }
.order-page .order-action.cancel-order { color: #9b2e23; }
.order-details { grid-column: 1 / -1; display: flex; flex-wrap: wrap; gap: 10px 28px; border-top: 1px solid var(--order-line); margin: 0; padding: 14px 0 0; }
.order-details dt { color: var(--order-muted); font-size: 12px; }
.order-details dd { margin: 0; font-weight: 550; }
.order-sign-in { padding: 24px; border: 1px solid var(--order-line); border-radius: 13px; background: #fff; }
.order-page :is(button, a):focus-visible { outline: 2px solid var(--accent-text); outline-offset: 2px; }
@media (max-width: 700px) {
  .order-heading { align-items: flex-start; flex-direction: column; gap: 4px; margin-bottom: 16px; }
  .order-filters button { flex: 1; min-width: 0; padding-inline: 4px; }
  .order-page .order-columns { display: none; }
  .order-page .orders { margin-top: 16px; }
  .order-page .orders li { grid-template-columns: minmax(0, 1fr) auto; gap: 12px 8px; padding: 14px; }
  .order-title { grid-column: 1 / -1; }
  .order-mobile-label { display: block; margin-bottom: 4px; color: var(--order-muted); font-size: 12px; font-weight: 500; }
  .order-badge { justify-self: end; }
  .order-page .order-actions { grid-column: 1 / -1; }
}
@media(max-width:640px){.credits-section{padding:20px;margin-top:28px}.balance{flex-wrap:wrap}.balance small{width:100%}.selection-head{align-items:flex-start;flex-direction:column}.packages{grid-template-columns:1fr}.package{display:grid;grid-template-columns:1fr auto;align-items:center;gap:4px 16px}.package-top{grid-column:1/-1;margin-bottom:2px}.package-price{margin:0}.buy-button{grid-column:1/-1;margin-top:8px}}
</style>
