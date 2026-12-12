<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { currentCreatorId, requestJson } from '../../../shared/http/api-client'
import { trustedCheckoutUrl, type Order } from '../model/order-history'
import { paypalOrderAction } from '../api/paypal-order-actions'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import WeChatQuoteDialog from '../components/WeChatQuoteDialog.vue'
import PaymentGuidanceDialog from '../components/PaymentGuidanceDialog.vue'

interface Plan { code: string; priceMinor: number; credits: number }
type PaymentMethod = 'card' | 'apple_pay' | 'paypal' | 'wechat_pay'
interface MethodOption { id: PaymentMethod; enabled: boolean; reason?: string }
interface PricingStatus { ready: boolean; needsCheck: boolean; reason: string }
interface UpgradeOffer { plan: string; amountMinor: number; credits: number; monthlyMinor: number; monthlyCredits: number; periodRef: string; fromPlan: string; endsAt: string }
interface Membership {
  available: boolean; plans?: Plan[]; annualAvailable?: boolean; annualPlans?: Plan[]; plan?: string; status?: string
  paymentMethods?: MethodOption[]; paymentMethod?: PaymentMethod
  provider?: 'stripe' | 'paypal' | 'wechat' | 'pass'
  passMethods?: PaymentMethod[]; passBoundary?: string; giftBoundary?: string
  wechatCanRenew?: boolean; wechatNextPeriod?: string; wechatPendingOrderId?: string
  wechatPrepaidPlans?: Plan[]; wechatQuarterlyPlans?: Plan[]; wechatGiftPlans?: Plan[]; wechatQuarterly?: boolean
  wechatPendingQuote?: { cnyMinor?: number; usdMinor?: number; paymentMethod?: PaymentMethod }
  annualPaymentMethods?: MethodOption[]
  paidUntil?: string; nextPurchaseAt?: string; cancelAtEnd?: boolean; canStop?: boolean; canResumeRenewal?: boolean; renewalAuthorization?: boolean; pendingCheckoutId?: string
  needsReview?: boolean
  cancellationReason?: string
  canResumeCheckout?: boolean
  canCancelPurchase?: boolean; canConfirmPurchase?: boolean; merchantActivation?: boolean
  cancelledPayPalCheckoutId?: string; paypalRefundPending?: boolean; paypalRefundReview?: boolean
  pricing?: PricingStatus; annualPricing?: PricingStatus
  gift?: { plan: string; startsAt: string; endsAt: string; active: boolean }
  upgrade?: {available: boolean; offers: UpgradeOffer[]; pending: boolean; needsReview?: boolean; pendingOffer?: UpgradeOffer; pendingUpgradeId?: string; legacyPending?: boolean; cancelling?: boolean}
}
defineProps<{ downloadCost?: number | null }>()
const emit = defineEmits<{ paid: []; state: [summary: { planLabel: string; paidUntil?: string; status?: string; canUpgrade: boolean; canPrepay: boolean } | undefined] }>()
const en = computed(() => locale.value === 'en')
const info = ref<Membership>()
const busy = ref(false)
const error = ref(false)
const cancelled = ref(false)
const cancellationMessage = ref('')
const loading = ref(true)
const statusConfirmed = ref(false)
const billing = ref<'month' | 'quarter' | 'year'>('month')
const paymentMethod = ref<PaymentMethod>('card')
const passChoice = ref<PaymentMethod>('wechat_pay')
const passOptions = computed<PaymentMethod[]>(() => info.value?.passMethods ?? ['wechat_pay'])
const passMethod = computed(() => passOptions.value.includes(passChoice.value) ? passChoice.value : passOptions.value[0] ?? 'wechat_pay')
const pendingMethod = computed(() => info.value?.wechatPendingQuote?.paymentMethod ?? 'wechat_pay')
const panel = ref<'upgrade' | 'prepay'>()
const quarter = computed(() => billing.value === 'quarter' && !methodLocked.value)
const hasPrepay = computed(() => !!(info.value?.paidUntil || info.value?.passBoundary)
  && !info.value?.canStop && !info.value?.wechatNextPeriod && !info.value?.wechatPendingOrderId
  && !!(info.value?.wechatPrepaidPlans?.length || info.value?.wechatQuarterlyPlans?.length))
const passSelection = ref<{ plan: Plan; gift: boolean }>()
const passDialog = ref<HTMLDialogElement>()
async function choosePass(plan: Plan, gift = false) {
  if (busy.value || !passOptions.value.length) return
  passError.value = ''
  passSelection.value = { plan, gift }
  await nextTick()
  passDialog.value?.showModal()
}
async function confirmPass() {
  const selection = passSelection.value
  if (!selection || busy.value) return
  passDialog.value?.close()
  passSelection.value = undefined
  await buyPass(selection.plan, selection.gift)
}
watch(info, () => {
  passSelection.value = undefined
  if (panel.value === 'prepay' && !hasPrepay.value) panel.value = undefined
  if (!info.value?.wechatQuarterlyPlans?.length && quarter.value) billing.value = 'month'
})
const passError = ref('')
async function buyPass(plan: Plan, gift = false) {
  const owner = currentCreatorId(), method = passMethod.value
  if (!owner || busy.value || !info.value || !passOptions.value.includes(method)) return
  passError.value = ''
  if (method === 'wechat_pay') {
    await wechatDialog.value?.open({kind:'MONTH',plan:plan.code,...(gift ? {packageId:'gift-conversion'} : {})})
    return
  }
  busy.value = true
  try {
    const order = await requestJson<{orderId:string;checkoutUrl:string}>('app/membership/passes','POST',{
      plan: plan.code, paymentMethod: method, amountMinor: plan.priceMinor, giftConversion: gift,
      expectedBoundary: gift ? info.value.giftBoundary : info.value.passBoundary,
    },30000)
    if (owner !== currentCreatorId()) return
    window.location.assign(trustedCheckoutUrl(order.checkoutUrl,method === 'paypal' ? 'paypal' : 'stripe'))
  } catch {
    await refresh()
    passError.value = en.value ? 'Check your order status before trying again.' : '未能打开付款页，请核对订单状态后再试。'
  } finally { busy.value = false }
}
const wechatDialog = ref<InstanceType<typeof WeChatQuoteDialog>>()
const methodLabels: Record<PaymentMethod, [string,string]> = {
  card:['银行卡','Credit / debit card'],apple_pay:['Apple Pay','Apple Pay'],paypal:['PayPal','PayPal'],
  wechat_pay:['微信支付','WeChat Pay'],
}
const methodLocked = computed(() => !!info.value?.pendingCheckoutId)
const unapprovedPayPal = computed(() => info.value?.provider === 'paypal' && !!info.value?.pendingCheckoutId
  && !info.value?.paidUntil && !info.value?.nextPurchaseAt && (info.value?.canResumeCheckout === true
    || info.value?.canCancelPurchase === true
    || info.value?.cancellationReason === 'PAYPAL_APPROVAL_PENDING' && info.value?.status === 'cancel_requested'))
const isAnnualPlan = (code: string) => code.endsWith('-annual')
const annual = computed(() => info.value?.plan ? isAnnualPlan(info.value.plan) : billing.value === 'year')
const methodOptions = computed(() => {
  const available = annual.value ? info.value?.annualPaymentMethods : info.value?.paymentMethods
  return (['card','apple_pay','paypal','wechat_pay'] as const)
    .filter(id => id !== 'wechat_pay' || (!annual.value && available?.some(method => method.id === id)))
    .map(id =>
    available?.find(method => method.id === id) ?? {id,enabled:!annual.value && id === 'card'})
})
const checkoutReady = computed(() => ((annual.value ? info.value?.annualAvailable : info.value?.available) || methodLocked.value)
  && (methodLocked.value || methodOptions.value.some(method=>method.id===paymentMethod.value && method.enabled)))
watch([info, annual], ([value]) => {
  if (value?.pendingCheckoutId) {
    paymentMethod.value = value.paymentMethod ?? 'card'
    billing.value = annual.value ? 'year' : 'month'
  } else if (!methodOptions.value.some(method=>method.id===paymentMethod.value && method.enabled))
    paymentMethod.value=methodOptions.value.find(method=>method.enabled)?.id ?? 'card'
})
const choices = ref<HTMLElement>()
const upgradeOffer = ref<UpgradeOffer>()
const upgradeDialog = ref<HTMLDialogElement>()
const upgradeMessage = ref('')
const upgradeQuote = ref<{amountMinor: number; baseAmountMinor: number; taxMinor?: number; taxIncluded?: boolean}>()
const quoting = ref(false)
const returning = new URLSearchParams(window.location.search).get('membership') === 'return'
const returnedWithoutPayment = new URLSearchParams(window.location.search).get('membership') === 'cancel'
const paypalCheckoutStorage = 'qf.paypal.membership.checkout'
function savedPayPalCheckout() {
  try { return sessionStorage.getItem(paypalCheckoutStorage) } catch { return null }
}
function forgetPayPalCheckout(id: string) {
  try { if (savedPayPalCheckout() === id) sessionStorage.removeItem(paypalCheckoutStorage) } catch { /* Browser storage may be disabled. */ }
}
function cleanPayPalReturn() {
  const url = new URL(window.location.href)
  for (const key of ['membership', 'membership_checkout', 'subscription_id', 'ba_token', 'token']) url.searchParams.delete(key)
  window.history.replaceState(window.history.state, '', url.pathname + url.search + url.hash)
}
const labels: Record<string, [string, string]> = {
  basic: ['基础', 'Basic'], standard: ['创作', 'Standard'], premium: ['进阶', 'Premium']
}
const states: Record<string, [string, string]> = {
  creating: ['正在准备结账', 'Preparing checkout'], open: ['待付款', 'Awaiting payment'],
  cancel_requested: ['正在核对取消结果', 'Confirming cancellation'],
  review_required: ['订阅待人工核对', 'Subscription under review'],
  processing: ['正在核对首期付款', 'Verifying payment'], active: ['订阅有效', 'Active'],
  past_due: ['续费待付款', 'Payment overdue'], unpaid: ['续费未付', 'Unpaid'],
  incomplete: ['等待首期付款确认', 'Initial payment pending'], paused: ['订阅暂停', 'Paused'],
  renewal_resume_pending: ['正在核对恢复续费', 'Confirming renewal resumption']
}
const planDescriptions: Record<string, [string, string]> = {
  basic: ['轻松开启音乐创作', 'Make room for your first songs'],
  standard: ['给持续创作的你', 'Keep your ideas flowing'],
  premium: ['为更多音乐灵感而来', 'More room to create'],
}
const canSubscribe = computed(() => (info.value?.available || info.value?.annualAvailable || info.value?.annualPricing?.needsCheck || methodLocked.value) && !info.value?.gift && !info.value?.wechatPendingOrderId && !info.value?.needsReview
  && !(info.value?.provider === 'paypal' && info.value.status === 'processing' && !info.value.canConfirmPurchase)
  && (!info.value?.status || ['open', 'creating'].includes(info.value.status) || unapprovedPayPal.value) && !info.value?.paidUntil && !info.value?.nextPurchaseAt)
const visiblePlans = computed(() => ((quarter.value ? info.value?.wechatQuarterlyPlans : annual.value ? info.value?.annualPlans : info.value?.plans) ?? [])
  .filter(plan => !info.value?.plan || plan.code === info.value.plan))
const checkoutPlanCode = ref<string>()
const checkoutPlan = computed(() => visiblePlans.value.find(plan => plan.code === checkoutPlanCode.value))
const paymentDialog = ref<HTMLDialogElement>()
const guidance = ref<InstanceType<typeof PaymentGuidanceDialog>>()
const guidanceView = ref<'replace' | 'plans' | 'status' | 'renewal'>('status')
const requestedPlan = ref<Plan>()
const requestedMethod = ref<PaymentMethod>()
const guidanceMessage = ref('')
const monthPlans = computed(() => info.value?.plans ?? [])
const otherPlans = computed(() => {
  const current = info.value?.plan ?? info.value?.gift?.plan
  const plans = isAnnualPlan(current ?? '') ? info.value?.annualPlans : monthPlans.value
  return (plans ?? []).filter(plan => plan.code !== current)
})
const replacementPlans = computed(() => [...monthPlans.value,
  ...(info.value?.annualAvailable ? info.value.annualPlans ?? [] : [])])
const replacementMethods = computed(() => {
  if (!requestedPlan.value) return []
  const methods = isAnnualPlan(requestedPlan.value.code) ? info.value?.annualPaymentMethods : info.value?.paymentMethods
  return methods?.filter(method => method.enabled) ?? []
})
const hasPending = computed(() => !!(info.value?.pendingCheckoutId || info.value?.wechatPendingOrderId))
const wechatOrderStatus = ref<Pick<Order, 'orderId' | 'status'>>()
const wechatPayable = computed(() => wechatOrderStatus.value?.orderId === info.value?.wechatPendingOrderId
  && wechatOrderStatus.value?.status === 'PENDING')
const canResumeOriginal = computed(() => info.value?.wechatPendingOrderId ? wechatPayable.value : (
  info.value?.provider === 'paypal'
    ? info.value.canResumeCheckout || info.value.canConfirmPurchase
    : info.value?.status === 'open'))
const canReplace = computed(() => info.value?.wechatPendingOrderId ? wechatPayable.value : (
  info.value?.provider === 'paypal'
    ? !!info.value.canCancelPurchase || ['open', 'cancel_requested'].includes(info.value.status ?? '')
    : info.value?.status === 'open' || info.value?.status === 'cancel_requested'))
const memberUntil = computed(() => {
  const date = info.value?.paidUntil ?? info.value?.nextPurchaseAt
  return date ? new Date(date).toLocaleDateString(en.value ? 'en-US' : 'zh-CN') : ''
})
watch([canSubscribe, checkoutPlan], ([available, plan]) => {
  if (!available || !plan) {
    paymentDialog.value?.close()
    checkoutPlanCode.value = undefined
  }
})
watch([info, en, statusConfirmed], ([value, , confirmed]) => {
  emit('state', value && confirmed ? { planLabel: planName(value.gift?.plan ?? value.plan ?? ''), paidUntil: value.paidUntil, status: value.status,
    canPrepay: hasPrepay.value || !!value.canStop,
    canUpgrade: !!(value.upgrade?.offers.length || value.upgrade?.pendingOffer) } : undefined)
}, { immediate: true })
function label(key: string, items: typeof labels) {
  return items[key]?.[en.value ? 1 : 0] ?? key
}
function tierCode(code: string) {
  return code.replace(/-(annual|quarterly)$/, '')
}
function planName(code: string) {
  const tier = label(tierCode(code), labels)
  return isAnnualPlan(code) ? tier + (en.value ? ' Annual' : '年付') : tier
}
function showGuidance(view: typeof guidanceView.value) {
  const currentSelection = view==='replace' ? checkoutPlan.value : undefined
  paymentDialog.value?.close()
  guidanceView.value = view
  guidanceMessage.value = ''
  requestedPlan.value = currentSelection && replacementPlans.value.some(plan => plan.code===currentSelection.code)
    ? currentSelection : undefined
  requestedMethod.value = undefined
  guidance.value?.open()
  if (view==='replace' && info.value?.wechatPendingOrderId) void readWeChatOrder()
}
async function readWeChatOrder() {
  const id = info.value?.wechatPendingOrderId
  if (!id) return
  wechatOrderStatus.value = undefined
  try {
    const result = await requestJson<Pick<Order, 'orderId' | 'status'>>(`app/${pendingMethod.value==='paypal'?'paypal':'stripe'}/orders/${encodeURIComponent(id)}`)
    if (result.orderId===id && info.value?.wechatPendingOrderId===id) wechatOrderStatus.value = result
  } catch { /* Keep the check action available when status cannot be confirmed. */ }
}
async function openReplacementPayment(plan: Plan) {
  billing.value = isAnnualPlan(plan.code) ? 'year' : 'month'
  await nextTick()
  if (requestedMethod.value && methodOptions.value.some(method => method.id === requestedMethod.value && method.enabled))
    paymentMethod.value = requestedMethod.value
  await guidance.value?.close()
  await choosePayment(plan)
}
async function resumeOriginal() {
  if (!canResumeOriginal.value || busy.value) return
  guidance.value?.close()
  if (info.value?.wechatPendingOrderId) { await wechatOrder('resume'); return }
  const original = visiblePlans.value.find(plan => plan.code === info.value?.plan)
  if (original) await choosePayment(original)
}
async function replaceWith(plan: Plan) {
  if (busy.value || !canReplace.value) return
  requestedPlan.value = plan
  guidanceMessage.value = ''
  const closed = info.value?.wechatPendingOrderId ? await wechatOrder('cancel') : await cancelCheckout()
  if (closed && canSubscribe.value && !hasPending.value) {
    await openReplacementPayment(plan)
  } else if (info.value?.paidUntil) {
    guidanceView.value = 'status'
    guidanceMessage.value = en.value ? 'Payment was confirmed. Your membership is shown below.' : '原订单已付款，会员权益已生效。'
  } else {
    guidanceMessage.value = en.value ? 'Still checking the original order. Check its status before buying again.' : '仍在核对原订单，请确认结果后再购买。'
  }
}
async function recheckMembership() {
  if (info.value?.provider === 'paypal' && info.value.pendingCheckoutId) await checkPayPalCheckout()
  else await refresh()
  if (info.value?.wechatPendingOrderId) await readWeChatOrder()
  if (!statusConfirmed.value || error.value) {
    guidanceMessage.value = en.value ? 'We could not confirm the order. Please try again.' : '暂时无法确认订单状态，请重试。'
  } else if (info.value?.paidUntil) {
    guidanceView.value = 'status'
    guidanceMessage.value = en.value ? 'Your membership is active.' : '会员权益已生效。'
  } else if (!hasPending.value && canSubscribe.value) {
    const plan = requestedPlan.value
    if (plan) await openReplacementPayment(plan)
    else guidance.value?.close()
  } else if (wechatPayable.value || canResumeOriginal.value || canReplace.value) {
    guidanceMessage.value = ''
  } else {
    guidanceMessage.value = en.value ? 'Your order is still being checked.' : '原订单仍在核对中，请勿重复付款。'
  }
}
async function inspectPlan(plan: Plan) {
  const upgrade = info.value?.upgrade
  const offer = upgrade?.pendingOffer?.plan === plan.code ? upgrade.pendingOffer : upgrade?.offers.find(option => option.plan === plan.code)
  if (offer && !upgrade?.needsReview && !upgrade?.cancelling && !upgrade?.legacyPending) {
    guidance.value?.close()
    await openUpgrade(offer)
    return
  }
  requestedPlan.value = plan
  guidanceView.value = 'status'
}
function updateMembership(updated: Membership) {
  const previousEnd = info.value?.paidUntil
  const previousPlan = info.value?.plan
  info.value = updated
  statusConfirmed.value = true
  if (updated.paidUntil && (previousEnd !== updated.paidUntil || previousPlan !== updated.plan)) emit('paid')
}
async function openUpgrade(offer: UpgradeOffer) {
  if (busy.value) return
  if (info.value?.provider === 'wechat') {
    await wechatDialog.value?.open({kind:'UPGRADE',plan:offer.plan,periodRef:offer.periodRef})
    return
  }
  if (info.value?.upgrade?.legacyPending || info.value?.upgrade?.cancelling) return
  upgradeOffer.value = offer
  upgradeMessage.value = ''
  upgradeQuote.value = undefined
  quoting.value = true
  await nextTick()
  upgradeDialog.value?.showModal()
  try {
    const quote = await requestJson<{amountMinor: number; baseAmountMinor: number; taxMinor?: number; taxIncluded?: boolean}>('app/stripe/membership/upgrade/quote', 'POST',
      {plan: offer.plan, periodRef: offer.periodRef, fromPlan: offer.fromPlan}, 30000)
    if (quote.amountMinor !== offer.amountMinor || quote.taxIncluded !== true) throw new Error('Unexpected upgrade total')
    upgradeQuote.value = quote
  } catch { upgradeMessage.value = en.value ? 'Unable to confirm the total. Close and try again.' : '暂时无法确认含税实付金额，请关闭后重试。' }
  finally { quoting.value = false }
}
defineExpose({ refresh: refreshWhenIdle, isBusy: busy, openPrepay() {
  panel.value = 'prepay'
  void nextTick(() => choices.value?.scrollIntoView?.({block:'center'}))
}, openUpgrade() {
  if (info.value?.upgrade?.pendingOffer) return openUpgrade(info.value.upgrade.pendingOffer)
  panel.value = 'upgrade'
  void nextTick(() => choices.value?.scrollIntoView?.({block:'center'}))
} })
async function confirmUpgrade() {
  const offer = upgradeOffer.value
  if (!offer || busy.value || quoting.value || !upgradeQuote.value) return
  busy.value = true
  try {
    const result = await requestJson<{state: string; invoiceUrl?: string; expired?: boolean}>('app/stripe/membership/upgrade', 'POST',
      {plan: offer.plan, periodRef: offer.periodRef, fromPlan: offer.fromPlan, amountMinor: upgradeQuote.value.amountMinor}, 30000)
    if (result.invoiceUrl) {
      const url = new URL(result.invoiceUrl)
      if (url.origin !== 'https://invoice.stripe.com' || url.username || url.password) throw new Error('Invalid invoice URL')
      window.location.assign(url.href)
      return
    }
    if (result.state === 'PAID') {
      upgradeDialog.value?.close()
      upgradeMessage.value = result.expired
        ? (en.value ? 'The upgrade payment was confirmed. Its paid period has ended, so no expired credits were issued.' : '升级付款已确认；对应付费周期已结束，不再发放过期积分。')
        : (en.value ? 'Your membership has been upgraded.' : '会员已升级，额外积分已按本期有效期发放。')
    } else {
      upgradeMessage.value = en.value ? 'The upgrade payment is being checked. Refresh to confirm.' : '升级付款正在核对，请刷新确认结果。'
    }
    await refresh()
    if (result.state === 'PAID' && info.value?.plan !== offer.plan) emit('paid')
  } catch {
    await refresh()
    upgradeMessage.value = en.value ? 'Upgrade status needs checking. Refresh before trying again.' : '升级结果暂时无法确认，请刷新核对后继续。'
  } finally { busy.value = false }
}
let refreshEpoch = 0
async function refresh() {
  const epoch = ++refreshEpoch
  busy.value = true
  error.value = false
  try {
    let current=await requestJson<Membership>('app/stripe/membership')
    const checkAnnual = current.plan ? isAnnualPlan(current.plan) : billing.value === 'year'
    const pricing = checkAnnual ? current.annualPricing : current.pricing
    if(pricing?.needsCheck) {
      const endpoint = checkAnnual ? 'app/stripe/membership/pricing/check?annual=true' : 'app/stripe/membership/pricing/check'
      try { current=await requestJson<Membership>(endpoint,'POST',undefined,30000) }
      catch { /* Keep the confirmed paid state when a purchase-readiness check is offline. */ }
    }
    if (epoch === refreshEpoch) updateMembership(current)
  }
  catch { if(epoch === refreshEpoch) { error.value = true; statusConfirmed.value = false } }
  finally { if(epoch === refreshEpoch) { busy.value = false; loading.value = false } }
}
function selectBilling(value: 'month' | 'quarter' | 'year') {
  if (busy.value || methodLocked.value) return
  billing.value = value
  if (value === 'quarter') return
  if ((value === 'year' ? info.value?.annualPricing : info.value?.pricing)?.needsCheck) void refresh()
}
let refreshQueued = false
function refreshWhenIdle() {
  if(busy.value) { refreshQueued=true;return }
  return refresh()
}
watch(busy,value=>{ if(!value && refreshQueued) { refreshQueued=false;void refresh() } })
async function subscribe(plan: string) {
  if (busy.value || !canSubscribe.value || !checkoutReady.value || checkoutPlan.value?.code !== plan) return
  const selectedMethod=paymentMethod.value
  if (selectedMethod==='wechat_pay') {
    paymentDialog.value?.close()
    await wechatDialog.value?.open({kind:'MONTH',plan})
    return
  }
  cancelled.value = false
  busy.value = true
  try {
    const paypal=selectedMethod==='paypal'
    if (paypal && info.value?.canConfirmPurchase && info.value.pendingCheckoutId) {
      updateMembership(await requestJson<Membership>(`app/paypal/membership/checkout/${encodeURIComponent(info.value.pendingCheckoutId)}/complete`, 'POST', undefined, 30000))
      paymentDialog.value?.close()
      return
    }
    const resume = paypal && info.value?.canResumeCheckout === true && unapprovedPayPal.value && info.value?.pendingCheckoutId
    const result = await requestJson<{checkoutUrl: string; checkoutId?: string}>(resume ? `app/paypal/membership/checkout/${encodeURIComponent(info.value!.pendingCheckoutId!)}/resume` : paypal?'app/paypal/membership/checkout':'app/stripe/membership/checkout', 'POST',
      paypal?{plan}:{ plan, paymentMethod: selectedMethod }, 30000)
    const url = trustedCheckoutUrl(result.checkoutUrl, paypal?'paypal':'stripe')
    const id = result.checkoutId ?? (resume ? info.value?.pendingCheckoutId : undefined)
    if (paypal && id && /^[a-f0-9-]{36}$/i.test(id)) {
      try { sessionStorage.setItem(paypalCheckoutStorage, id) } catch { /* Explicit cancel remains available. */ }
    }
    window.location.assign(url)
  } catch {
    await refresh()
    if (statusConfirmed.value && info.value?.wechatPendingOrderId) { showGuidance('replace'); return }
    const pricing = isAnnualPlan(plan) ? info.value?.annualPricing : info.value?.pricing
    error.value = !info.value?.nextPurchaseAt && !(selectedMethod!=='paypal' && pricing?.ready===false)
    if (hasPending.value || statusConfirmed.value && info.value?.paidUntil || error.value)
      showGuidance(hasPending.value ? 'replace' : 'status')
  }
  finally { busy.value = false }
}
async function choosePayment(plan: Plan) {
  if (busy.value || !canSubscribe.value) return
  error.value = false
  checkoutPlanCode.value = plan.code
  await nextTick()
  if (paymentDialog.value && !paymentDialog.value.open) paymentDialog.value.showModal()
}
function closePaymentDialog() {
  if (!busy.value) paymentDialog.value?.close()
}
async function cancelUpgrade() {
  const upgrade=info.value?.upgrade
  if(busy.value || !upgrade?.pendingUpgradeId || !upgrade.pendingOffer) return
  busy.value=true
  try {
    const response=await requestJson<{result:{state:string};membership:Membership}>(
      `app/stripe/membership/upgrade/${encodeURIComponent(upgrade.pendingUpgradeId)}/cancel`,'POST',
      {periodRef:upgrade.pendingOffer.periodRef},30000)
    updateMembership(response.membership)
    upgradeMessage.value=response.result.state==='CLOSED'
      ? (en.value?'The unpaid upgrade was cancelled. Refresh to view the new quote.':'原升级订单已取消，刷新后可查看新的升级报价。')
      :response.result.state==='PAID'
        ? (en.value?'Payment was confirmed. Your upgraded membership has been retained.':'该订单已付款，升级权益已保留。')
        :response.result.state==='MANUAL'
          ? (en.value?'This upgrade needs a payment review. Please contact support.':'该升级订单需要人工核对，请联系客服。')
          : (en.value?'Cancellation is being verified. Refresh before placing another order.':'取消正在核对，请刷新确认后再下单。')
  } catch { await refresh();upgradeMessage.value=en.value?'Unable to confirm cancellation. Refresh to check.':'暂时无法确认取消结果，请刷新核对。' }
  finally { busy.value=false }
}
async function cancelCheckout(checkoutId?: string) {
  const id = typeof checkoutId === 'string' ? checkoutId : info.value?.pendingCheckoutId
  if (!id || busy.value) return
  busy.value = true
  cancelled.value = false
  error.value = false
  cancellationMessage.value = ''
  try {
    const result = await requestJson<{cancelled: boolean; membership: Membership}>(
      `app/${typeof checkoutId === 'string' || info.value?.provider==='paypal'?'paypal':'stripe'}/membership/checkout/${encodeURIComponent(id)}/cancel`, 'POST', undefined, 30000)
    updateMembership(result.membership)
    cancelled.value = result.cancelled
    if (result.cancelled) { forgetPayPalCheckout(id); paymentDialog.value?.close(); checkoutPlanCode.value = undefined }
    if (!result.cancelled) cancellationMessage.value = result.membership.cancellationReason === 'PAYPAL_APPROVAL_PENDING'
      ? (en.value ? 'You have left payment. Membership is not confirmed. You can resume the original PayPal order below; no replacement order will be created. Its unapproved link has not been revoked.' : '已退出本次付款，尚未确认开通会员。可在下方继续原 PayPal 订单，不会重复创建订单；原授权链接尚未撤销。')
      : result.membership.pendingCheckoutId
      ? (en.value ? 'Cancellation is recorded, but the payment provider has not confirmed it yet. Retry this check; do not place another order.' : '取消请求已记录，支付渠道尚未确认。请稍后再点核对，勿重复下单。')
      : result.membership.paidUntil || ['active','processing'].includes(result.membership.status ?? '')
        ? (en.value ? 'Payment or an active subscription was found. Paid benefits were retained; this did not cancel renewal.' : '检测到付款或已生效订阅，已保留原有权益；本次没有关闭自动续费。')
        : (en.value ? 'The result needs verification. Refresh or contact support with the original order ID.' : '结果仍需核对，请刷新或携原订单号联系客服。')
    return result.cancelled
  } catch { await refresh(); error.value = true }
  finally { busy.value = false }
}
async function checkPayPalCheckout() {
  const id=info.value?.pendingCheckoutId
  if(busy.value || !id || info.value?.provider!=='paypal') return
  busy.value=true;error.value=false
  try {
    updateMembership(await requestJson<Membership>(`app/paypal/membership/checkout/${encodeURIComponent(id)}/refresh`,'POST',undefined,30000))
    cancellationMessage.value=unapprovedPayPal.value
      ? (en.value?'PayPal still reports an unapproved order. Membership has not been confirmed. You may continue the original payment below.':'PayPal 仍返回未授权订单，尚未确认开通会员。可在下方继续原订单付款。')
      : (en.value?'The latest PayPal status has been checked.':'已核对 PayPal 最新状态。')
  } catch { error.value=true }
  finally {busy.value=false}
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
  try { updateMembership(await requestJson<Membership>(`app/${info.value?.provider==='paypal'?'paypal':'stripe'}/membership/stop-renewal`, 'POST', undefined, 30000)); error.value = false }
  catch { error.value = true }
  finally { busy.value = false }
}
async function resumeRenewal() {
  const current = info.value
  if (busy.value || !current) return
  if (current.provider === 'paypal' && (current.canResumeRenewal || current.renewalAuthorization)) {
    const id = current.pendingCheckoutId
    if (!current.plan || !current.paidUntil || (!id && !current.canResumeRenewal)) return
    const date = new Date(current.paidUntil).toLocaleString(en.value ? 'en-US' : 'zh-CN')
    if (!window.confirm(en.value
      ? 'Authorize automatic renewal with PayPal? Your first renewal is scheduled for ' + date + '.'
      : '确认通过 PayPal 重新授权自动续费？首次续费时间为 ' + date + '，本期不重复扣款。')) return
    busy.value = true
    try {
      if (id && current.canConfirmPurchase) {
        updateMembership(await requestJson<Membership>('app/paypal/membership/checkout/'+encodeURIComponent(id)+'/complete','POST',undefined,30000))
      } else {
        const result = await requestJson<{checkoutUrl:string;checkoutId:string}>(
          id ? 'app/paypal/membership/checkout/'+encodeURIComponent(id)+'/resume' : 'app/paypal/membership/resume-renewal',
          'POST', id ? undefined : {plan:current.plan,paidUntil:current.paidUntil},30000)
        if (info.value!==current || !/^[a-f0-9-]{36}$/i.test(result.checkoutId) || (id && id!==result.checkoutId)) throw new Error('Checkout changed')
        const url = trustedCheckoutUrl(result.checkoutUrl,'paypal')
        try { sessionStorage.setItem(paypalCheckoutStorage,result.checkoutId) } catch { /* Return URL also carries the checkout ID. */ }
        window.location.assign(url)
      }
      error.value = false
    } catch {
      await refresh()
      error.value = true
    } finally { busy.value = false }
    return
  }
  if (current.provider !== 'stripe' || !current.canResumeRenewal) return
  const accepted = window.confirm(en.value
    ? 'Turn automatic renewal back on? Your subscription will be charged on its next billing date.'
    : '确定重新开启自动续费？本期到期后，系统将按当前订阅套餐自动扣款。')
  if (!accepted) return
  busy.value = true
  try {
    updateMembership(await requestJson<Membership>('app/stripe/membership/resume-renewal', 'POST', undefined, 30000))
    error.value = false
  } catch {
    error.value = true
  } finally {
    busy.value = false
  }
}
async function stopRenewalFromGuidance() {
  await stopRenewal()
  if (!error.value && (info.value?.cancelAtEnd || !info.value?.canStop)) {
    guidanceMessage.value = en.value ? 'Automatic renewal is off.' : '已关闭自动续费。'
    guidanceView.value = 'status'
  }
}
async function wechatOrder(action: 'resume' | 'cancel') {
  const owner = currentCreatorId(), orderId = info.value?.wechatPendingOrderId
  if(busy.value || !owner || !orderId) return
  busy.value=true
  try {
    if (pendingMethod.value === 'paypal') {
      let result = await paypalOrderAction(owner,orderId,action==='cancel'?'close':'resume')
      if (action==='resume' && result.status==='APPROVED') result = await paypalOrderAction(owner,orderId,'capture')
      if (action==='resume' && result.status==='CHECKOUT' && result.checkoutUrl)
        window.location.assign(trustedCheckoutUrl(result.checkoutUrl,'paypal'))
      else { await refresh(); if (result.status==='PAID') emit('paid') }
      return result.status==='CANCELLED'
    }
    const result=await requestJson<import('../components/WeChatQuoteDialog.vue').WeChatPayment>(`app/stripe/orders/${encodeURIComponent(orderId)}/${action}`,'POST',undefined,30000)
    if (owner !== currentCreatorId() || result.orderId !== orderId) throw new Error('Payment order changed')
    const payable = result.status === 'PENDING' || !result.status
    if(action==='resume' && payable && (result.wechatQrData || result.wechatH5Url)) { await wechatDialog.value?.showPayment(result); return }
    if(action==='resume' && payable && result.checkoutUrl) window.location.assign(trustedCheckoutUrl(result.checkoutUrl,'stripe'))
    else {
      await refresh()
      if (action === 'cancel' && result.status === 'CANCELLED' && statusConfirmed.value && !info.value?.wechatPendingOrderId) {
        cancelled.value = true
        return true
      }
    }
  } catch { await refresh(); error.value=true }
  finally { busy.value=false }
}
async function loadPage() {
  await refresh()
  if (busy.value || error.value) return
  const query = new URLSearchParams(window.location.search)
  const modes = query.getAll('membership'), ids = query.getAll('membership_checkout')
  const returnedId = ids.length === 1 && /^[a-f0-9-]{36}$/i.test(ids[0]!) ? ids[0] : undefined
  if (modes.length === 1 && modes[0] === 'return' && returnedId) {
    busy.value = true
    try {
      updateMembership(await requestJson<Membership>(`app/paypal/membership/checkout/${encodeURIComponent(returnedId)}/complete`, 'POST', undefined, 30000))
      forgetPayPalCheckout(returnedId); cleanPayPalReturn()
    } catch {
      await refresh()
      error.value = !info.value?.paidUntil && info.value?.cancelledPayPalCheckoutId !== returnedId
    }
    finally { busy.value = false }
    if (!info.value?.paidUntil && (hasPending.value || error.value)) showGuidance(hasPending.value ? 'replace' : 'status')
    return
  }
  const saved = savedPayPalCheckout()
  const id = modes.length === 1 && modes[0] === 'cancel' && returnedId ? returnedId
    : modes.length === 0 && saved && saved === info.value?.pendingCheckoutId ? saved : undefined
  if (id) {
    await cancelCheckout(id)
    if (!error.value) cleanPayPalReturn()
    if (returnedId===id && info.value?.pendingCheckoutId===id && !info.value.paidUntil) showGuidance('replace')
  } else if (saved && saved !== info.value?.pendingCheckoutId) forgetPayPalCheckout(saved)
}
function returnedFromCache(event: PageTransitionEvent) { if (event.persisted && !busy.value) void loadPage() }
onMounted(() => { window.addEventListener('pageshow', returnedFromCache); void loadPage() })
onUnmounted(() => window.removeEventListener('pageshow', returnedFromCache))
</script>

<template>
  <section id="membership-passes" class="membership" :aria-label="en ? 'Membership plans' : '会员方案'" :aria-busy="loading">
    <p v-if="cancellationMessage" role="status" data-testid="membership-cancellation-message">{{ cancellationMessage }}</p>
    <p v-if="info?.paypalRefundPending" role="status" data-testid="paypal-refund-pending">{{ en ? 'A payment was received for a cancelled PayPal purchase. Its refund is being processed; no membership or credits were granted. Check My orders for updates.' : '已取消的 PayPal 订单收到后续付款，正在处理原路退款，未发放会员或积分。可在订单管理中查看进度。' }}</p>
    <p v-if="info?.paypalRefundReview" role="status" data-testid="paypal-refund-review">{{ en ? 'A refund for a cancelled PayPal purchase needs review. Please contact support with its bill ID.' : '已取消 PayPal 订单的退款需要核对，请携账单号联系客服处理。' }}</p>
    <WeChatQuoteDialog ref="wechatDialog" @refresh="refresh" />
    <PaymentGuidanceDialog ref="guidance" :busy="busy || loading" :close-label="en ? 'Back' : '返回'"
      :title="guidanceView === 'replace' ? (en ? 'Resolve your previous membership order' : '请先处理原会员订单')
        : guidanceView === 'plans' ? (en ? 'Choose a membership plan' : '查看其他会员套餐')
        : guidanceView === 'renewal' ? (en ? 'Manage automatic renewal' : '管理自动续费')
        : (en ? 'Membership status' : '会员状态')">
      <p v-if="guidanceMessage" role="status">{{ guidanceMessage }}</p>
      <template v-if="guidanceView === 'replace'">
        <p v-if="hasPending">
          {{ en ? 'Original order' : '原订单' }} · {{ info?.plan ? planName(info.plan) + ' · ' : '' }}{{ methodLabels[info?.wechatPendingOrderId ? pendingMethod : info?.paymentMethod ?? 'card'][en ? 1 : 0] }} · {{ info?.wechatPendingOrderId ?? info?.pendingCheckoutId }}
          <template v-if="info?.wechatPendingOrderId && info.wechatPendingQuote?.cnyMinor"> · ¥{{ (info.wechatPendingQuote.cnyMinor / 100).toFixed(2) }}</template>
        </p>
        <p v-if="canReplace">{{ en ? 'Close the original order first to change the plan or payment method.' : '更换套餐或支付方式前，需要先关闭原订单。' }}</p>
        <p v-else>{{ en ? 'The original order needs to be checked before you can select another plan.' : '原订单仍待核对，确认结果后才可重新选择。' }}</p>
        <template v-if="canReplace && !guidanceMessage">
          <button v-for="plan in replacementPlans" :key="plan.code" type="button" :disabled="busy"
            :aria-pressed="requestedPlan?.code === plan.code" @click="requestedPlan = plan; requestedMethod = undefined">
            {{ planName(plan.code) }} · ${{ (plan.priceMinor / 100).toFixed(2) }}
          </button>
          <p v-if="replacementMethods.length">{{ en ? 'Payment method for the new order' : '新订单的支付方式' }}</p>
          <button v-for="method in replacementMethods" :key="method.id" type="button" :disabled="busy"
            :aria-pressed="requestedMethod === method.id" @click="requestedMethod = method.id">{{ methodLabels[method.id][en ? 1 : 0] }}</button>
          <button v-if="requestedPlan" type="button" class="primary" :disabled="busy" data-testid="replace-membership-order" @click="replaceWith(requestedPlan)">
            {{ en ? 'Close original order and continue with ' + planName(requestedPlan.code) : '关闭原单，继续购买' + planName(requestedPlan.code) }}
          </button>
        </template>
        <button v-if="canResumeOriginal && !guidanceMessage" type="button" :disabled="busy" @click="resumeOriginal">{{ en ? 'Continue original payment' : '继续原订单付款' }}</button>
        <button type="button" :disabled="busy" @click="recheckMembership">{{ en ? 'Check order status' : '核对订单状态' }}</button>
      </template>
      <template v-else-if="guidanceView === 'plans'">
        <p>{{ en ? 'Your current plan' : '当前套餐' }} · {{ planName(info?.plan ?? info?.gift?.plan ?? '') }}<template v-if="memberUntil"> · {{ en ? 'Valid through' : '有效期至' }} {{ memberUntil }}</template></p>
        <button v-for="plan in otherPlans" :key="plan.code" type="button" :disabled="busy" @click="inspectPlan(plan)">{{ planName(plan.code) }} · ${{ (plan.priceMinor / 100).toFixed(2) }}</button>
      </template>
      <template v-else-if="guidanceView === 'renewal'">
        <p>{{ en ? 'Turning off renewal keeps your paid benefits until ' + memberUntil + '.' : '关闭自动续费后，当前已付权益仍可使用至 ' + memberUntil + '。' }}</p>
        <p v-if="error" role="alert">{{ en ? 'Could not confirm the change. Refresh to check.' : '暂时无法确认续费设置，请刷新核对。' }}</p>
        <button v-if="info?.canStop && !info.cancelAtEnd" type="button" class="primary" :disabled="busy" @click="stopRenewalFromGuidance">
          {{ en ? 'Turn off automatic renewal' : '关闭自动续费' }}
        </button>
      </template>
      <template v-else>
        <p v-if="requestedPlan">{{ en ? 'Selected plan' : '你选择了' }} · {{ planName(requestedPlan.code) }}</p>
        <p v-if="info?.paidUntil && memberUntil" role="status">
          {{ en ? 'Your ' + planName(info?.plan ?? info?.gift?.plan ?? '') + ' membership is active through ' + memberUntil + '. You can choose a different plan after your paid period ends.' : '你的' + planName(info?.plan ?? info?.gift?.plan ?? '') + '会员有效至 ' + memberUntil + '，已付周期结束后可以重新选择套餐。' }}
        </p>
        <p v-else-if="memberUntil" role="status">{{ en ? 'You can select a new plan from ' + memberUntil + '.' : '可从 ' + memberUntil + ' 起重新选择套餐。' }}</p>
        <p v-else-if="!guidanceMessage">{{ en ? 'We could not confirm the payment. Check its status before trying again.' : '暂时无法确认付款状态，请先核对再试。' }}</p>
        <button v-if="memberUntil && info?.canStop && !info.cancelAtEnd" type="button" class="primary" :disabled="busy" @click="guidanceView = 'renewal'">{{ en ? 'Manage renewal' : '管理续费' }}</button>
        <button v-if="!memberUntil" type="button" :disabled="busy" @click="recheckMembership">{{ en ? 'Check status' : '核对状态' }}</button>
      </template>
    </PaymentGuidanceDialog>
    <p v-if="loading" class="membership-loading" role="status">{{ en ? 'Loading membership plans…' : '正在读取会员方案…' }}</p>
    <div v-if="info?.plan || info?.paidUntil" class="membership-current">
      <div>
        <span class="current-label">{{ unapprovedPayPal ? (en ? 'Unfinished subscription order' : '未完成的订阅订单') : (en ? 'Your membership' : '当前会员') }}</span>
        <strong v-if="info?.plan">{{ planName(info.plan) }}{{ en ? ' membership' : '会员' }} <span>{{ unapprovedPayPal ? (en ? 'Payment unfinished · No membership opened' : '付款未完成 · 尚未开通会员') : info.nextPurchaseAt ? (en ? 'No active paid period' : '当前没有可用的付费周期') : label(info.status ?? '', states) }}</span></strong>
        <strong v-else>{{ en ? 'Membership benefits' : '会员权益' }}</strong>
      </div>
      <p v-if="info?.paidUntil">{{ en ? 'Benefits until ' : '权益有效期至 ' }}{{ new Date(info.paidUntil).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
    </div>
    <p v-if="info?.nextPurchaseAt" role="status" data-testid="membership-period-reserved">
      {{ en ? 'You can start a new membership period from ' : '新的会员周期可开通时间 ' }}{{ new Date(info.nextPurchaseAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}
      {{ en ? '. An existing period still reserves this time. If you have received a full refund, refresh the status or contact support to check the original order.' : '。原会员周期仍占用该时段。如已全额退款，请刷新状态或联系客服核对原订单。' }}
      <button type="button" :disabled="busy" @click="refresh">{{ en ? 'Refresh status' : '刷新订阅状态' }}</button>
    </p>
    <div v-if="info?.gift" class="gift-membership" role="status">
      <strong>{{ en ? 'Membership gift' : '后台赠送会员' }} · {{ label(info.gift.plan, labels) }}</strong>
      <p>{{ info.gift.active ? (en ? 'Active' : '已生效') : (en ? 'Scheduled' : '待生效') }}：{{ new Date(info.gift.startsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }} — {{ new Date(info.gift.endsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p>{{ en ? 'This gift includes membership time only, without credits or automatic renewal.' : '本次仅赠送会员时长，不含积分，不自动续费。' }}</p>
    </div>
    <p v-if="info?.provider==='wechat'">{{ info.wechatQuarterly
      ? (en ? 'WeChat quarterly pass · No automatic renewal.' : '微信季卡 · 不自动续费。')
      : (en ? 'WeChat monthly pass · No automatic renewal.' : '微信月卡 · 不自动续费。') }}</p>
    <p v-else-if="info?.status === 'renewal_resume_pending'" role="status">{{ en ? 'Confirming renewal resumption.' : '正在核对恢复续费结果。' }}</p>
    <p v-else-if="info?.cancelAtEnd">{{ en ? 'Automatic renewal is off.' : '已关闭自动续费。' }}</p>
    <p v-if="info?.renewalAuthorization && info.canStop && info.paidUntil" role="status">
      {{ en ? 'PayPal automatic renewal is on. Next payment' : 'PayPal 自动续费已开启，下次扣款时间' }}
      {{ new Date(info.paidUntil).toLocaleString(en ? 'en-US' : 'zh-CN') }}
    </p>
    <div v-if="info?.renewalAuthorization && info.pendingCheckoutId && (info.canResumeCheckout || info.canConfirmPurchase)" class="membership-actions">
      <button type="button" :disabled="busy" @click="resumeRenewal">{{ en ? 'Continue PayPal authorization' : '继续 PayPal 续费授权' }}</button>
    </div>
    <dialog v-if="passSelection" ref="passDialog" class="payment-dialog" @close="passSelection = undefined" :aria-label="en ? 'Choose payment method' : '选择支付方式'">
      <div class="payment-dialog-heading">
        <h2>{{ en ? 'Choose payment method' : '选择支付方式' }}</h2>
        <button type="button" class="payment-dialog-close" :aria-label="en ? 'Close' : '关闭'" @click="passDialog?.close()"><NavIcon name="close" /></button>
      </div>
      <div class="payment-plan-summary">
        <strong>{{ planName(passSelection.plan.code) }} · {{ passSelection.plan.code.endsWith('-quarterly') ? (en ? '3 months' : '3 个月') : (en ? '1 month' : '1 个月') }}</strong>
        <div class="payment-plan-price"><strong>${{ (passSelection.plan.priceMinor / 100).toFixed(2) }}</strong> USD</div>
        <p v-if="passSelection.gift">{{ en ? 'Starts now. Your expiry date stays the same.' : '付款后立即生效，原到期日不变。' }}</p>
        <p v-else-if="info?.passBoundary">{{ en ? 'Starts when your membership ends on ' : '当前会员到期后生效，预计开始时间 ' }}{{ new Date(info.passBoundary).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
        <p v-else>{{ en ? 'Starts after payment.' : '付款后生效。' }}</p>
      </div>
      <fieldset class="pass-methods" :disabled="busy">
      <legend>{{ en ? 'One-time payment · No automatic renewal' : '一次性付款 · 不自动续费' }}</legend>
      <div class="membership-actions">
        <label v-for="method in passOptions" :key="method">
          <input type="radio" name="pass-method" :value="method" :checked="passMethod===method" @change="passChoice=method">
          {{ methodLabels[method][en ? 1 : 0] }}
        </label>
      </div>
      <p v-if="passMethod==='apple_pay'">{{ en ? 'Choose Apple Pay at Stripe Checkout on a compatible device.' : '请使用支持 Apple Pay 的设备，在 Stripe 收银台选择 Apple Pay。' }}</p>
    </fieldset>
      <button class="subscribe-button" data-testid="confirm-pass" type="button" :disabled="busy || !passOptions.length" @click="confirmPass">{{ en ? 'Continue with ' : '继续付款 · ' }}{{ methodLabels[passMethod][en ? 1 : 0] }}</button>
    </dialog>
    <div v-if="info?.wechatCanRenew && !info.wechatPrepaidPlans" class="membership-actions">
      <button type="button" :disabled="busy" @click="wechatDialog?.open({kind:'MONTH',plan:info?.plan})">{{ en ? 'Buy the next month with WeChat' : '微信续购一个月' }}</button>
    </div>
    <p v-if="passError" role="alert">{{ passError }}</p>
    <section v-if="info?.wechatGiftPlans?.length" class="upgrade-options">
      <h2>{{ en ? 'Switch to paid membership' : '转为付费会员' }}</h2>
      <p>{{ en ? 'Pay the regular monthly price and get all credits for the selected plan. Your membership end date stays the same.'
        : '按所选档位的月付原价购买，发放该档全额积分，原会员到期日不变。' }}</p>
      <div class="membership-actions">
        <button v-for="plan in info.wechatGiftPlans" :key="plan.code" type="button" :disabled="busy"
          @click="choosePass(plan,true)">
          {{ planName(plan.code) }} · ${{ (plan.priceMinor / 100).toFixed(2) }}
        </button>
      </div>
    </section>
    <p v-if="info?.wechatNextPeriod">{{ en ? 'The next pass is paid and will start when the current period ends. Paid through ' : '下期套餐已付款，将于当前周期结束后生效。已购有效期至 ' }}{{ new Date(info.wechatNextPeriod).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
    <div v-if="info?.wechatPendingOrderId" data-testid="wechat-membership-recovery">
      <p role="status">{{ pendingMethod==='wechat_pay' ? (en ? 'You have an unfinished WeChat membership order. Continue or cancel it first.' : '有一笔微信会员订单待处理。可以继续付款，或取消原订单后再选择其他支付方式。') : en ? 'You have an unfinished membership order. Continue that order or cancel it before choosing another payment method.' : '有一笔会员订单待处理。可以继续付款，或取消原订单后再选择其他支付方式。' }}</p>
      <div class="membership-actions">
        <button type="button" :disabled="busy" @click="wechatOrder('resume')">{{ pendingMethod==='wechat_pay' ? (en ? 'Continue WeChat payment' : '继续微信付款') : en ? 'Continue payment' : '继续付款' }}</button>
        <button type="button" :disabled="busy" @click="wechatOrder('cancel')">{{ en ? 'Cancel unpaid order' : '取消待付订单' }}</button>
        <button type="button" :disabled="busy" @click="showGuidance('replace')">{{ en ? 'Change plan or payment method' : '更换套餐或支付方式' }}</button>
      </div>
    </div>
    <p v-if="info?.needsReview || info?.upgrade?.needsReview" role="status">{{ en ? 'This payment needs a manual check. Existing paid benefits remain available. Please contact support; do not pay again.' : '该笔付款需要人工核对，已验款的当期权益仍可使用。请联系客服核对，请勿重复付款。' }}</p>
    <p v-if="unapprovedPayPal && !cancellationMessage" role="status">{{ info?.canCancelPurchase ? (en ? 'Payment is unfinished. Continue this purchase or cancel it to choose another plan or payment method.' : '付款尚未完成，可以继续付款，也可以取消本次购买后重新选择套餐和付款方式。') : (en ? 'Payment is unfinished. You can continue the original PayPal purchase or check its status below.' : '付款尚未完成，可以继续原 PayPal 订单，或在下方核对付款状态。') }}</p>
    <p v-if="returnedWithoutPayment && !loading && !info?.paidUntil && !cancellationMessage" role="status">{{ en ? 'You returned without completing checkout. This does not confirm a charge or revoke a payment authorization.' : '你已退出支付，尚未确认付款；返回本站不代表已扣款或已撤销支付授权。' }}</p>
    <p v-if="returning && (!info || info.status) && info?.status !== 'cancel_requested' && !info?.paidUntil && !cancelled">{{ en ? 'We are checking your payment.' : '正在核对付款结果。' }}</p>
    <p v-if="cancelled || info?.cancelledPayPalCheckoutId && !info?.status && !info?.pendingCheckoutId && !info?.paidUntil" role="status" data-testid="purchase-cancelled">{{ en ? 'This purchase has been cancelled. You can choose a plan and payment method again.' : '本次购买已取消，可以重新选择套餐和付款方式。' }}</p>
    <template v-if="canSubscribe">
      <div v-if="info?.annualPlans?.length || info?.wechatQuarterlyPlans?.length" class="billing-options" role="group" :aria-label="en ? 'Billing interval' : '付费周期'">
        <button type="button" :aria-pressed="!annual && !quarter" :disabled="busy || methodLocked" @click="selectBilling('month')">{{ en ? 'Monthly' : '按月付费' }}</button>
        <button v-if="info?.wechatQuarterlyPlans?.length" type="button" :aria-pressed="quarter" :disabled="busy || methodLocked" @click="selectBilling('quarter')">{{ en ? 'Quarterly · Save 5%' : '按季度付费 · 95折' }}</button>
        <button v-if="info?.annualPlans?.length" type="button" :aria-pressed="annual" :disabled="busy || methodLocked" @click="selectBilling('year')">{{ en ? 'Annual · Save 20%' : '按年付费 · 8 折' }}</button>
      </div>
      <p v-if="annual && !info?.annualAvailable" class="annual-unavailable" role="status">{{ en ? 'Annual checkout is currently unavailable.' : '年付暂未开放购买。' }}</p>
      <div class="monthly-plans" :class="{ 'single-plan': visiblePlans.length === 1 }">
        <article v-for="plan in visiblePlans" :key="plan.code" class="membership-plan" :class="{ featured: tierCode(plan.code) === 'standard' }">
          <div class="plan-heading">
            <h2>{{ label(tierCode(plan.code), labels) }}</h2>
            <span v-if="tierCode(plan.code) === 'standard'" class="plan-recommendation">{{ en ? 'Recommended' : '推荐' }}</span>
          </div>
          <p class="plan-description">{{ label(tierCode(plan.code), planDescriptions) }}</p>
          <p class="membership-price"><span class="price-currency">$</span><strong>{{ (plan.priceMinor / 100).toFixed(2) }}</strong><span class="price-period">{{ quarter ? (en ? '/ quarter' : '/ 季') : annual ? (en ? '/ year' : '/ 年') : (en ? '/ month' : '/ 月') }}</span></p>
          <button class="subscribe-button" type="button" :disabled="busy || (quarter ? !passOptions.length : !checkoutReady)" @click="quarter ? choosePass(plan) : choosePayment(plan)">
            {{ quarter ? (en ? 'Buy quarterly pass' : '购买季卡') : info?.pendingCheckoutId
              ? (en ? 'Continue payment' : '继续付款')
              : (en ? 'Subscribe to ' + planName(plan.code) : '订阅' + planName(plan.code) + '会员') }}
          </button>
          <div class="monthly-credits"><span>{{ en ? 'Credits each month' : '每月创作积分' }}</span><span><strong>{{ plan.credits }}</strong> {{ en ? 'credits' : '积分' }}</span></div>
          <ul class="plan-benefits">
            <li>{{ en ? 'AI lyrics and music creation' : 'AI 歌词与音乐创作' }}</li>
            <li>{{ en ? 'Adjust music and lyrics' : '解锁音乐调整与歌词修改' }}</li>
            <li>{{ downloadCost != null
              ? (en ? 'First downloads at ' + downloadCost + ' credits each' : '首次下载歌曲，' + downloadCost + ' 积分 / 首')
              : (en ? 'Unlock song downloads with credits' : '使用积分解锁歌曲下载') }}</li>
            <li>{{ en ? 'Access to extra credit purchases' : '支持会员积分加购' }}</li>
          </ul>
          <p v-if="annual" class="plan-validity">{{ en ? 'Issued monthly. Unused credits expire each month.' : '按月发放 · 每期到期清零' }}</p>
          <p v-else class="plan-validity">{{ en ? 'Issued monthly. Valid for the paid period.' : '按月发放 · 当期有效' }}</p>
        </article>
      </div>
      <p class="renewal-note"><NavIcon name="clock" />
        <span v-if="quarter">{{ en ? 'Pay once for three months at 5% off. No automatic renewal.' : '一次付清三个月费用，已享 95 折，到期不自动续费。' }}</span>
        <span v-else-if="annual">{{ en ? 'The full year is charged upfront in USD and renews annually at the displayed price, including applicable taxes. We cover payment processing fees. You can turn off renewal at any time.' : '以美元一次性支付全年费用，按页面标价每年自动续费。标价已含适用税费，支付渠道手续费由我们承担，可随时关闭续费。' }}</span>
        <span v-else>{{ paymentMethod==='wechat_pay' ? (en ? 'Priced in USD and paid in CNY at the confirmed quote. One month per purchase, no automatic renewal. Unused credits expire with the paid period.' : '美元统一定价，按确认报价以人民币付款。每次购买一个月，不自动续费；当期未使用积分到期清零。') : (en ? 'Renews monthly in USD at the displayed price, including applicable taxes. We cover payment processing fees. You can turn off renewal at any time. Unused monthly credits expire at the end of each paid period.' : '按页面标价以美元按月自动续费，已含适用税费，支付渠道手续费由我们承担，可随时关闭续费。每期未使用的会员积分在该付费周期结束时清零。') }}</span>
      </p>
    </template>
    <dialog v-if="checkoutPlan" ref="paymentDialog" class="payment-dialog" :aria-label="en ? 'Choose payment method' : '选择支付方式'" :aria-busy="busy" @cancel.prevent="closePaymentDialog" @close="checkoutPlanCode = undefined">
      <div class="payment-dialog-heading">
        <h2>{{ en ? 'Choose payment method' : '选择支付方式' }}</h2>
        <button type="button" class="payment-dialog-close" :aria-label="en ? 'Close' : '关闭'" :disabled="busy" @click="closePaymentDialog"><NavIcon name="close" /></button>
      </div>
      <div class="payment-plan-summary">
        <strong>{{ planName(checkoutPlan.code) }}{{ en ? ' membership' : '会员' }}</strong>
        <div class="payment-plan-price"><strong>${{ (checkoutPlan.priceMinor / 100).toFixed(2) }}</strong><span>{{ quarter ? (en ? '/ quarter' : '/ 季') : annual ? (en ? '/ year' : '/ 年') : (en ? '/ month' : '/ 月') }}</span></div>
        <div class="payment-plan-details"><span>{{ en ? checkoutPlan.credits + ' credits each month' : '每月 ' + checkoutPlan.credits + ' 积分' }}</span><span class="payment-plan-cycle">{{ paymentMethod==='wechat_pay' ? (en ? 'One month · No auto-renewal' : '单月购买 · 不自动续费') : annual ? (en ? 'Annual renewal' : '连续包年') : (en ? 'Monthly renewal' : '连续包月') }}</span></div>
      </div>
      <fieldset class="subscription-methods" :disabled="busy || methodLocked">
        <legend>{{ en ? 'Subscription payment method' : '订阅付款方式' }}</legend>
        <div class="subscription-method-list">
          <label v-for="method in methodOptions" :key="method.id" :class="{ selected: paymentMethod === method.id, unavailable: !method.enabled && !(methodLocked && paymentMethod === method.id) }">
            <span class="subscription-method-icon" :class="method.id" aria-hidden="true">
              <svg v-if="method.id === 'card'" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><rect x="2" y="4" width="20" height="16" rx="3" /><path d="M2 9h20M6 15h5" /></svg>
              <svg v-else-if="method.id === 'apple_pay'" viewBox="0 0 24 24" fill="currentColor"><path d="M17.05 20.28c-.98.95-2.05.8-3.08.35-1.09-.46-2.09-.48-3.24 0-1.44.62-2.2.44-3.06-.35C2.79 15.25 3.51 7.59 9.05 7.31c1.34.07 2.27.76 3.05.82 1.16-.24 2.27-.94 3.51-.85 1.49.12 2.61.71 3.35 1.78-3.06 1.84-2.34 5.88.47 7.01-.56 1.47-1.28 2.93-2.39 4.22ZM12.03 7.25c-.15-2.19 1.63-4 3.68-4.18.28 2.53-2.3 4.42-3.68 4.18Z" /></svg>
              <span v-else-if="method.id === 'wechat_pay'" class="wechat-mark">微</span>
              <span v-else class="paypal-mark">P</span>
            </span>
            <span class="subscription-method-text"><strong>{{ methodLabels[method.id][en ? 1 : 0] }}</strong><span>{{ method.enabled || (methodLocked && paymentMethod === method.id) ? method.id==='wechat_pay' ? (en ? 'One month · No auto-renewal' : '单月购买 · 不自动续费') : annual ? (en ? 'Annual renewal' : '支持按年续费') : (en ? 'Monthly renewal' : '支持按月续费') : (en ? 'Not available yet' : '暂未开通') }}</span></span>
            <input v-model="paymentMethod" type="radio" name="subscription-payment-method" :value="method.id" :disabled="!method.enabled" />
          </label>
        </div>
      </fieldset>
      <p v-if="methodLocked" class="subscription-method-note">{{ unapprovedPayPal ? (en ? 'This resumes the original PayPal order without creating another subscription. Its approval link has not been revoked; other methods remain reserved to prevent duplicate charges.' : '将继续原 PayPal 订单，不会新建订阅。原授权链接尚未撤销，为避免重复扣费，暂不更换其他付款方式。') : (en ? 'Continue the original order with its saved payment method. Cancel this unpaid order to choose another method.' : '待付订单沿用原付款方式；如需更换，请先取消该笔待付订单。') }}</p>
      <button v-if="methodLocked" type="button" class="membership-guidance-action" :disabled="busy" @click="showGuidance('replace')">{{ en ? 'Change plan or payment method' : '更换套餐或支付方式' }}</button>
      <p v-else-if="paymentMethod === 'apple_pay'" class="subscription-method-note">{{ en ? 'Apple Pay appears at checkout on eligible devices with a supported wallet. Card payment is also available there.' : '收银台会在设备及钱包支持时显示 Apple Pay，也可使用银行卡付款。' }}</p>
      <p v-if="error" role="alert">{{ en ? 'Payment status could not be confirmed. Close and refresh before trying again.' : '暂时无法确认付款状态，请关闭弹窗并刷新核对后继续。' }}</p>
      <div class="payment-total"><span>{{ paymentMethod==='wechat_pay' ? (en ? 'Catalog price in USD' : '商品美元价格') : (en ? 'Due today' : '本次支付') }}</span><strong>${{ (checkoutPlan.priceMinor / 100).toFixed(2) }}</strong></div>
      <button class="payment-confirm" type="button" :disabled="busy || !checkoutReady" @click="subscribe(checkoutPlan.code)">{{ busy ? (en ? 'Preparing checkout…' : '正在前往收银台…') : paymentMethod==='wechat_pay' ? (en ? 'Review CNY payment quote' : '查看人民币付款报价') : (en ? 'Confirm subscription and continue' : '确认订阅并前往支付') }}</button>
      <p class="payment-renewal-note">{{ paymentMethod==='wechat_pay' ? (en ? 'One-time CNY payment. No automatic renewal.' : '人民币单次付款，不自动续费') : annual ? (en ? 'Charged yearly in USD. Turn off renewal at any time.' : '以美元按年自动续费，可随时关闭') : (en ? 'Renews monthly in USD. Turn off renewal at any time.' : '以美元按月自动续费，可随时关闭') }}</p>
    </dialog>
    <div v-if="!loading && !canSubscribe && (info?.paidUntil || info?.gift)" class="member-benefits">
      <h2>{{ en ? 'Member benefits' : '会员权益' }}</h2>
      <ul>
        <li><NavIcon name="sliders" /><span>{{ en ? 'Adjust music' : '调整音乐' }}</span></li>
        <li><NavIcon name="pen" /><span>{{ en ? 'Edit lyrics' : '修改歌词' }}</span></li>
        <li><NavIcon name="download" /><span>{{ en ? 'Download songs using credits' : '使用积分下载歌曲' }}</span></li>
      </ul>
      <p>{{ en ? 'Creation and downloads use credits at the price shown before each action.' : '创作、调整及下载按对应功能消耗积分，操作前会显示费用。' }}</p>
    </div>
    <div v-if="info?.upgrade?.offers.length || hasPrepay || info?.canStop" ref="choices" class="membership-actions member-choices">
      <button v-if="info?.upgrade?.offers.length" type="button" :disabled="busy" :aria-expanded="panel==='upgrade'" @click="panel = panel==='upgrade' ? undefined : 'upgrade'">{{ en ? 'Upgrade by paying the difference' : '补差价升级会员' }}</button>
      <button v-if="hasPrepay || info?.canStop" type="button" :disabled="busy" :aria-expanded="panel==='prepay'" @click="panel = panel==='prepay' ? undefined : 'prepay'">{{ en ? 'One-time pass · Next period' : '一次性会员套餐 · 次月生效' }}</button>
    </div>
    <section v-if="panel==='prepay' && (hasPrepay || info?.canStop)" class="upgrade-options">
      <p v-if="info?.canStop">{{ en ? 'Turn off renewal before prepaying to avoid duplicate charges.' : '为避免重复扣款，请先关闭自动续费，再购买下期套餐。' }}</p>
      <template v-else-if="hasPrepay">
        <h2>{{ en ? 'Pay now, start after expiry' : '现在付款，当前会员到期后生效' }}</h2>
        <p>{{ en ? 'No automatic renewal. Quarterly prices include 5% off.' : '一次性付款，不自动续费。季卡价格已享 95 折。' }}</p>
        <div class="membership-actions">
          <button v-for="plan in [...(info?.wechatPrepaidPlans ?? []), ...(info?.wechatQuarterlyPlans ?? [])]" :key="plan.code" type="button" :disabled="busy || !passOptions.length" @click="choosePass(plan)">
            {{ planName(plan.code) }} · {{ plan.code.endsWith('-quarterly') ? (en ? '3 months' : '3 个月') : (en ? '1 month' : '1 个月') }} · ${{ (plan.priceMinor / 100).toFixed(2) }}
          </button>
        </div>
      </template>
    </section>
    <section v-if="(panel==='upgrade' && info?.upgrade?.offers.length) || info?.upgrade?.pendingOffer" class="upgrade-options">
      <h2>{{ en ? 'Choose a higher tier' : '选择升级档位' }}</h2>
      <p v-if="info?.provider==='wechat'">{{ en ? 'WeChat Pay · No automatic renewal' : '微信支付 · 升级后仍不自动续费' }}</p>
      <p v-else>{{ info?.cancelAtEnd ? (en ? 'Automatic renewal stays off.' : '升级后保持关闭自动续费。') : (en ? 'Automatic renewal stays on at the new rate.' : '升级后按新档位自动续费。') }}</p>
      <p>{{ en ? 'Pay the tier difference and receive extra credits for this paid period. Your expiry date stays the same.' : '补两档差价，获得本期额外积分，订阅到期日保持不变。' }}</p>
      <div class="membership-actions">
        <button v-for="offer in info?.upgrade?.offers" :key="offer.plan" type="button" :disabled="busy" @click="openUpgrade(offer)">{{ en ? 'Upgrade to ' : '升级' }}{{ label(offer.plan, labels) }}{{ en ? '' : '会员' }} · $ {{ (offer.amountMinor / 100).toFixed(2) }}</button>
        <button v-if="info?.upgrade?.pendingOffer && !info.upgrade.legacyPending && !info.upgrade.cancelling" type="button" :disabled="busy" @click="openUpgrade(info.upgrade.pendingOffer)">{{ en ? 'Continue upgrade payment' : '继续升级付款' }}</button>
        <button v-if="info?.upgrade?.pendingUpgradeId" type="button" data-testid="cancel-upgrade" :disabled="busy" @click="cancelUpgrade">{{ info.upgrade.cancelling ? (en?'Check upgrade cancellation':'核对升级取消结果') : (en?'Cancel unpaid upgrade':'取消升级订单') }}</button>
      </div>
      <p v-if="info?.upgrade?.legacyPending">{{ en?'This unpaid upgrade uses the previous pricing. Cancel it and review a new tax-inclusive quote.':'该待付款升级订单使用旧报价，请先取消，再查看新的含税报价。' }}</p>
      <p v-if="info?.upgrade?.cancelling" role="status">{{ en?'Upgrade cancellation is being verified.':'正在核对升级订单的取消结果。' }}</p>
    </section>
    <p v-if="upgradeMessage" role="status">{{ upgradeMessage }}</p>
    <dialog v-if="upgradeOffer" ref="upgradeDialog" class="upgrade-dialog" :aria-label="en ? 'Confirm membership upgrade' : '确认会员升级'" @cancel.prevent="!busy && upgradeDialog?.close()" @close="upgradeOffer = undefined">
      <h2>{{ en ? 'Upgrade to ' : '升级为' }}{{ label(upgradeOffer.plan, labels) }}{{ en ? '' : '会员' }}</h2>
      <p>{{ en ? 'Charged through your current Stripe subscription. You can review the payment method on the invoice if payment is required.' : '通过原 Stripe 订阅结算。如需手动付款，可在账单页查看可用支付方式。' }}</p>
      <div class="upgrade-comparison"><span>{{ label(upgradeOffer.fromPlan, labels) }}</span><span aria-hidden="true">→</span><strong>{{ label(upgradeOffer.plan, labels) }}</strong></div>
      <dl>
        <div><dt>{{ en ? 'Difference (tax included)' : '本次补差价（含税）' }}</dt><dd>$ {{ (upgradeOffer.amountMinor / 100).toFixed(2) }}</dd></div>
        <div v-if="upgradeQuote?.taxMinor != null"><dt>{{ en ? 'Included tax' : '其中税额（已包含）' }}</dt><dd>$ {{ (upgradeQuote.taxMinor / 100).toFixed(2) }}</dd></div>
        <div v-if="upgradeQuote"><dt>{{ en ? 'Total due today' : '本次实际支付' }}</dt><dd>$ {{ (upgradeQuote.amountMinor / 100).toFixed(2) }}</dd></div>
        <div><dt>{{ en ? 'Extra credits this period' : '本期额外获得' }}</dt><dd>{{ upgradeOffer.credits }} {{ en ? 'credits' : '积分' }}</dd></div>
        <div><dt>{{ en ? 'Expiry date stays the same' : '订阅到期日保持不变' }}</dt><dd>{{ new Date(upgradeOffer.endsAt).toLocaleDateString(en ? 'en-US' : 'zh-CN') }}</dd></div>
        <div v-if="!info?.cancelAtEnd"><dt>{{ en ? 'Next monthly renewal' : '下期按月自动续费' }}</dt><dd>$ {{ (upgradeOffer.monthlyMinor / 100).toFixed(2) }} / {{ en ? 'month' : '月' }}</dd></div>
        <div v-if="!info?.cancelAtEnd"><dt>{{ en ? 'Credits each renewal' : '下期发放积分' }}</dt><dd>{{ upgradeOffer.monthlyCredits }} {{ en ? 'credits' : '积分' }}</dd></div>
        <div v-else><dt>{{ en ? 'Automatic renewal' : '自动续费' }}</dt><dd>{{ en ? 'Off' : '已关闭' }}</dd></div>
      </dl>
      <p>{{ en ? 'Unused upgrade credits expire with the current paid period.' : '升级补发积分仅本期有效，到期未使用自动清零。' }}</p>
      <p v-if="upgradeMessage" role="status">{{ upgradeMessage }}</p>
      <p v-if="quoting" role="status">{{ en ? 'Confirming total including tax…' : '正在核对含税实付金额…' }}</p>
      <div class="membership-actions"><button type="button" :disabled="busy || quoting" @click="upgradeDialog?.close()">{{ en ? 'Not now' : '暂不升级' }}</button><button type="button" class="upgrade-pay" :disabled="busy || quoting || !upgradeQuote" @click="confirmUpgrade">{{ en ? 'Pay $' : '支付 $' }}{{ ((upgradeQuote?.amountMinor ?? upgradeOffer.amountMinor) / 100).toFixed(2) }}{{ en ? ' and upgrade' : ' 并升级' }}</button></div>
    </dialog>
    <p v-if="!loading && !error && !canSubscribe && !info?.status && !info?.paidUntil && !info?.nextPurchaseAt && !info?.needsReview && !info?.upgrade?.needsReview && !info?.gift && !info?.wechatPendingOrderId" class="membership-unavailable">{{ en ? 'Subscriptions are currently unavailable. You can refresh to check again.' : '会员订阅暂未开放，可以刷新查看最新状态。' }} <button type="button" :disabled="busy" @click="refresh">{{ en ? 'Refresh status' : '刷新订阅状态' }}</button></p>
    <p v-if="!loading && !annual && info?.pricing?.ready===false && info.provider!=='paypal' && !methodLocked" role="status" data-testid="pricing-unavailable">{{ en ? 'Card and Apple Pay subscriptions are temporarily unavailable. Choose another available payment method or refresh later.' : '银行卡及 Apple Pay 订阅暂未开放，请选择其他已开放的付款方式，或稍后刷新。' }}</p>
    <p v-if="error" role="alert">{{ en ? 'Subscription status could not be confirmed. Refresh to check.' : '暂时无法确认订阅状态，请刷新核对。' }}</p>
    <div v-if="returning || info?.status || info?.paidUntil || info?.gift || error" class="membership-actions">
      <button v-if="info?.pendingCheckoutId && !info.paidUntil" type="button" :disabled="busy" data-testid="change-membership-plan" @click="showGuidance('replace')">{{ en ? 'Change plan or payment method' : '更换套餐或支付方式' }}</button>
      <button v-if="!hasPending && !info?.paidUntil && ['processing','incomplete','review_required'].includes(info?.status ?? '')"
        type="button" :disabled="busy" @click="showGuidance('status')">{{ en ? 'Check payment progress' : '查看付款核对进度' }}</button>
      <button v-if="info?.paidUntil && otherPlans.length" type="button" :disabled="busy" data-testid="view-other-membership-plans" @click="showGuidance('plans')">{{ en ? 'View other plans' : '查看其他套餐' }}</button>
      <button v-if="info?.pendingCheckoutId" type="button" :disabled="busy" data-testid="cancel-membership-purchase" @click="cancelCheckout()">{{ info?.canCancelPurchase ? (en ? 'Cancel this purchase' : '取消本次购买') : info.status === 'cancel_requested' ? (en ? 'Check cancellation' : '核对取消结果') : (en ? 'Cancel order' : '取消订单') }}</button>
      <button v-if="info?.provider !== 'paypal' && ['past_due','unpaid','incomplete'].includes(info?.status ?? '')" :disabled="busy" @click="completePayment">{{ en ? 'Review unpaid invoice' : '查看待付账单' }}</button>
      <p v-if="info?.provider === 'paypal' && info?.status === 'past_due'">{{ en ? 'Check the subscription and payment method in your PayPal account, then refresh here.' : '请在 PayPal 账号中核对订阅及付款方式，然后刷新本站状态。' }}</p>
      <button v-if="info?.canResumeRenewal && (info.provider === 'stripe' || info.provider === 'paypal')" type="button" :disabled="busy" @click="resumeRenewal">{{ en ? 'Resume automatic renewal' : '开启自动续费' }}</button>
      <button v-else-if="info?.canStop && !info.cancelAtEnd" :disabled="busy" @click="stopRenewal">{{ en ? 'Turn off automatic renewal' : '关闭自动续费' }}</button>
      <button type="button" :disabled="busy" @click="unapprovedPayPal ? checkPayPalCheckout() : refresh()">{{ unapprovedPayPal ? (en ? 'Check PayPal payment status' : '刷新 PayPal 付款状态') : (en ? 'Refresh status' : '刷新订阅状态') }}</button>
    </div>
  </section>
</template>

<style scoped>
.membership .payment-dialog {
  box-sizing: border-box;
  width: min(540px, calc(100% - 28px));
  max-height: calc(100vh - 28px);
  max-height: calc(100dvh - 28px);
  margin: auto;
  padding: 28px;
  overflow-y: auto;
  overscroll-behavior: contain;
  border: 0;
  border-radius: 24px;
  background: #fff;
  color: #272323;
  box-shadow: 0 24px 80px #30201e26;
}
.payment-dialog::backdrop { background: #30272466; }
.payment-dialog-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; margin-bottom: 22px; }
.payment-dialog-heading h2 { margin: 0; font-size: 25px; font-weight: 750; line-height: 1.35; }
.membership .payment-dialog-close { display: grid; place-items: center; flex: none; width: 34px; height: 34px; min-height: 34px; padding: 5px; border: 0; border-radius: 50%; }
.payment-dialog-close svg { width: 24px; height: 24px; }
.membership-guidance-action { background: #fff5ef; border: 1px solid #efcfbf; border-radius: 10px; color: #813b2e; cursor: pointer; font: inherit; min-height: 44px; padding: 8px 14px; }
.membership-guidance-action:disabled { opacity: .55; cursor: wait; }
.payment-plan-summary { display: grid; grid-template-columns: 1fr auto; align-items: center; gap: 8px 14px; padding: 20px; margin-bottom: 22px; border-radius: 14px; background: #fff0ec; }
.payment-plan-summary > strong { font-size: 21px; }
.payment-plan-price { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: flex-end; gap: 5px; }
.payment-plan-price strong { font-size: 25px; color: #ef5747; font-variant-numeric: tabular-nums; }
.payment-plan-price > span { font-size: 13px; color: #746763; }
.payment-plan-details { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; grid-column: 1/-1; color: #746763; font-size: 13px; }
.payment-plan-cycle { padding: 1px 8px; border: 1px solid #f4b6a8; border-radius: 5px; color: #d85140; font-size: 11px; }
.subscription-methods { border: 0; padding: 0; margin: 0; min-width: 0; }
.subscription-methods legend { position: absolute; width: 1px; height: 1px; padding: 0; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
.subscription-method-list { display: grid; gap: 10px; }
.subscription-method-list label { display: grid; grid-template-columns: 40px minmax(0,1fr) 20px; gap: 15px; align-items: center; min-height: 72px; box-sizing: border-box; padding: 13px 17px; border: 1px solid #e0dcda; border-radius: 12px; cursor: pointer; }
.subscription-method-list label.selected { border-color: #ef5747; background: #fff6f3; }
.subscription-method-list label.unavailable { color: #8b8380; background: #f6f5f5; cursor: not-allowed; }
.subscription-methods:disabled label { cursor: default; }
.subscription-method-list label:has(input:focus-visible) { outline: 3px solid #f2917d; outline-offset: 3px; }
.subscription-method-list input { width: 18px; height: 18px; margin: 0; accent-color: #ef5747; }
.subscription-method-text { display: grid; gap: 4px; }
.subscription-method-text strong { font-size: 16px; line-height: 1.3; }
.subscription-method-text > span { font-size: 12px; color: #857671; line-height: 1.4; }
.subscription-method-icon { display: grid; place-items: center; width: 40px; height: 34px; }
.subscription-method-icon svg { width: 32px; height: 32px; }
.subscription-method-icon.card { color: #ef5747; }
.subscription-method-icon.apple_pay { color: #111; }
.wechat-mark { color: #23894b; font-size: 24px; font-weight: 700; }
.paypal-mark { padding-right: 3px; color: #235393; font: italic 800 32px/1 Arial, sans-serif; text-shadow: 3px 3px #419bd0; }
.subscription-method-note { margin: 12px 2px 0; font-size: 12px; color: #857671; }
.payment-total { display: flex; align-items: baseline; justify-content: space-between; gap: 16px; padding-top: 19px; margin: 22px 0 19px; border-top: 1px solid #e9e3e1; font-size: 16px; font-weight: 700; }
.payment-total strong { color: #ef5747; font-size: 29px; font-variant-numeric: tabular-nums; }
.membership .payment-confirm { width: 100%; min-height: 48px; border: 0; border-radius: 24px; padding: 12px 18px; background: #ef5747; color: #fff; font-size: 16px; font-weight: 700; }
.membership .payment-confirm:hover { background: #dc4538; }
.payment-renewal-note { margin: 9px 0 0; text-align: center; font-size: 12px; color: #857671; }
@media (max-width: 600px) {
  .membership .payment-dialog { width: calc(100% - 24px); padding: 22px 18px; border-radius: 20px; }
  .payment-dialog-heading { margin-bottom: 18px; }
  .payment-dialog-heading h2 { font-size: 22px; }
  .payment-plan-summary { padding: 17px 15px; gap: 8px; margin-bottom: 18px; }
  .payment-plan-summary > strong { font-size: 18px; }
  .payment-plan-price strong { font-size: 23px; }
  .subscription-method-list label { grid-template-columns: 32px minmax(0,1fr) 18px; padding: 12px; gap: 12px; }
  .subscription-method-icon { width: 32px; }
  .subscription-method-icon svg { width: 29px; height: 29px; }
  .subscription-method-text strong { font-size: 15px; }
}
.member-choices { margin-top: 22px; }
.member-choices button[aria-expanded=true] { background:#fff2ed; border-color:#eb7769; color:#aa3f32; }
.upgrade-options { border:1px solid #efd2c6; border-radius:16px; padding:22px; margin-top:20px; background:#fff6f1; }
.upgrade-options h2 { margin:0; font-size:19px; }
.upgrade-options p { font-size:13px; color:#88746d; }
.upgrade-dialog { width:min(560px,calc(100% - 28px)); border:1px solid #efdbd5; border-radius:20px; padding:28px; color:#302724; }
.upgrade-dialog::backdrop { background:#30201e70; }
.upgrade-dialog h2 { font-size:24px; margin:0 0 20px; }
.upgrade-comparison { display:flex; justify-content:space-around; padding:20px; border-radius:12px; background:#fff3ed; }
.upgrade-dialog dl > div { display:flex; justify-content:space-between; gap:18px; padding:10px 0; font-size:13px; }
.upgrade-dialog dd { margin:0; font-weight:700; color:#db5140; text-align:right; }
.upgrade-dialog > p { color:#88746d; font-size:12px; }
.membership .upgrade-pay { color:white; border-color:#ee5c45; background:#ee5c45; }
.membership { color: #272323; }
.membership h2 { font-family: inherit; }
.membership p { line-height: 1.65; }
.monthly-plans { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 20px; }
.monthly-plans.single-plan { grid-template-columns: 1fr; max-width: 400px; margin-inline: auto; }
.membership-plan { display: flex; flex-direction: column; min-width: 0; padding: 27px 25px 0; border: 1px solid #e6dfde; border-radius: 20px; background: #fff; }
.membership-plan.featured { border-color: #eb7769; background: #fff6f3; box-shadow: 0 0 0 1px #eb77691a; }
.plan-heading { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.plan-heading h2 { margin: 0; font-size: 27px; line-height: 1.3; font-weight: 750; }
.plan-recommendation { padding: 3px 11px; border-radius: 7px; background: #ffe2d9; color: #aa3f32; font-size: 12px; font-weight: 700; }
.plan-description { margin: 7px 0 16px; color: #79716f; font-size: 14px; }
.membership-price { display: flex; gap: 2px; align-items: baseline; margin: 0 0 20px; color: #ef5747; font-variant-numeric: tabular-nums; white-space: nowrap; }
.price-currency { font-size: 28px; font-weight: 700; }
.membership-price strong { font-size: clamp(35px, 3.2vw, 48px); letter-spacing: -.035em; line-height: 1.2; font-weight: 750; }
.price-period { margin-left: 9px; color: #595151; font-size: 14px; }
.membership button { min-height: 42px; border: 1px solid #d6cecc; border-radius: 24px; padding: 9px 18px; background: #fff; color: #423936; font: inherit; font-size: 13px; cursor: pointer; }
.billing-options { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; margin-bottom: 24px; }
.membership .billing-options button[aria-pressed=true] { border-color: #eb7769; background: #fff2ed; color: #aa3f32; font-weight: 700; }
.annual-unavailable { margin: -10px 0 20px; text-align: center; color: #766b67; font-size: 13px; }
.membership .subscribe-button { width: 100%; margin-bottom: 20px; font-size: 15px; font-weight: 700; border-color: #b5aaa7; transition: background .15s; }
.membership .subscribe-button:hover { background: #fff1ec; }
.featured .subscribe-button { border-color: #ef5747; background: #ef5747; color: #fff; }
.featured .subscribe-button:hover { background: #dc4538; }
.membership button:disabled { opacity: .55; cursor: wait; }
.membership button:focus-visible { outline: 3px solid #f2917d; outline-offset: 4px; }
.monthly-credits { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; padding: 12px 14px; margin: 0 -3px; border-radius: 10px; background: #faf7f6; font-size: 13px; }
.featured .monthly-credits { background: #ffebe4; }
.monthly-credits > span:first-child { color: #766b67; }
.monthly-credits strong { color: #ef5747; font-size: 30px; font-weight: 700; line-height: 1; vertical-align: baseline; }
.plan-benefits { display: grid; gap: 11px; list-style: none; padding: 0; margin: 23px 0; font-size: 13px; line-height: 1.6; }
.plan-benefits li { position: relative; padding-left: 25px; }
.plan-benefits li::before { content: '✓'; position: absolute; left: 1px; color: #e85b49; font-size: 18px; line-height: 1.2; }
.plan-validity { margin: auto -12px 0; padding: 13px 0 15px; border-top: 1px solid #eee6e3; color: #847a76; text-align: center; font-size: 12px; }
.renewal-note { display: flex; align-items: flex-start; gap: 9px; margin: 20px 4px 0; color: #766b67; font-size: 12px; }
.renewal-note svg { flex: none; width: 17px; height: 17px; margin-top: 2px; }
.membership-current { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 15px; padding: 22px 25px; margin-bottom: 22px; background: #fff3ed; border: 1px solid #f0d2c5; border-radius: 16px; }
.current-label { display: block; color: #88746d; font-size: 12px; margin-bottom: 4px; }
.membership-current strong { font-size: 20px; }
.membership-current strong span { margin-left: 12px; font-size: 13px; font-weight: 500; color: #816d65; }
.membership-current p { margin: 0; font-size: 13px; }
.pass-methods { margin: 16px 0; border: 1px solid #e6dfde; border-radius: 14px; padding: 12px 18px; }
.pass-methods label { cursor: pointer; padding: 8px; }
.pass-methods input { accent-color: #be4031; }
.gift-membership { padding: 18px 22px; margin: 16px 0; border: 1px solid #e6dfde; border-radius: 14px; }
.gift-membership p { margin: 8px 0 0; font-size: 13px; }
.member-benefits { padding: 24px; border: 1px solid #e6dfde; border-radius: 18px; }
.member-benefits h2 { font-size: 18px; margin: 0; }
.member-benefits ul { display: flex; flex-wrap: wrap; gap: 18px 36px; padding: 0; list-style: none; margin: 22px 0; }
.member-benefits li { display: flex; align-items: center; gap: 10px; }
.member-benefits svg { width: 21px; height: 21px; color: #e96550; }
.member-benefits p { color: #796e67; margin: 0; font-size: 13px; }
.membership-actions { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 18px; }
.membership [role=alert] { padding: 14px 17px; background: #fff0eb; color: #9c392c; border-radius: 10px; font-size: 13px; }
.membership-loading, .membership-unavailable { padding: 24px; text-align: center; color: #796e67; }
@media (prefers-reduced-motion: reduce) { .membership .subscribe-button { transition: none; } }
@media (max-width: 1000px) { .monthly-plans { gap: 12px; } .membership-plan { padding: 22px 18px 0; } .price-period { font-size: 12px; margin-left: 4px; } }
@media (max-width: 700px) {
  .monthly-plans { grid-template-columns: 1fr; gap: 18px; }
  .membership-plan { padding: 24px 23px 0; }
  .membership-price strong { font-size: 42px; }
  .plan-description { margin-bottom: 14px; }
  .plan-benefits { margin: 18px 0; }
  .membership-current { padding: 18px; }
}
</style>
