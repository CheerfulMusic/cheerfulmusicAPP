<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import MonthlyMembership from './MonthlyMembership.vue'
import WeChatQuoteDialog from '../components/WeChatQuoteDialog.vue'
import { usePaymentRefresh } from '../model/payment-refresh'
import { returnedWeChatOrderId } from '../model/wechat-h5'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import { locale } from '../../../shared/i18n'
import { ApiError, currentCreatorId, ensureCreator, requestJson } from '../../../shared/http/api-client'
import { accountState, refreshAccountState } from '../../../shared/identity/account-state'
import { announceCreditsChanged } from '../../../shared/identity/credit-balance'
import { logtoState, refreshLogtoState } from '../../../shared/identity/logto-state'
import { readPendingOrders, savePendingOrders } from '../model/payment-orders'
import { preparePaypalCheckout, type PaypalCheckout, type PaypalSdkConfig } from '../api/paypal-sdk'
import { isPendingOrder, orderAmount, trustedCheckoutUrl, type Order, type OrderStatus } from '../model/order-history'
import { paypalOrderAction } from '../api/paypal-order-actions'
import PaymentGuidanceDialog from '../components/PaymentGuidanceDialog.vue'
import { paymentCurrencySymbol, preferredCurrency, selectableCreditPack, stripeMethods, stripeOrderRequest, type CreditPack, type PaymentCatalog, type PaymentCurrency, type StripeCatalog } from '../model/stripe-payment-methods'
import { applePayGuidance, currentPaymentEnvironment, customMemberPack, exceedsCustomPaymentLimit, readRechargePreference, recommendedPayment, saveRechargePreference, type PaymentChoice } from '../model/recharge-experience'

const props = defineProps<{ embedded?: boolean }>()
const emit = defineEmits<{ login: []; orders: [] }>()

const en = computed(() => locale.value === 'en')
const signedIn = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const returnParams = new URLSearchParams(window.location.search)
let wechatReturnId = returnedWeChatOrderId(returnParams)
let wechatReturnOwner: string | undefined
const wechatReturnNotice = ref('')
const creditPaymentReturn = !returnParams.has('membership') && ['checkout_session_id', 'checkout_cancelled', 'stripe_session_id', 'stripe_cancelled'].some(key => returnParams.has(key))
const activeView = ref<'membership' | 'credits'>(creditPaymentReturn ? 'credits' : 'membership')
const membershipState = ref<{ planLabel: string; paidUntil?: string; status?: string; canUpgrade?: boolean; canPrepay?: boolean }>()
const monthlyMembership = ref<InstanceType<typeof MonthlyMembership>>()
const wechatDialog = ref<InstanceType<typeof WeChatQuoteDialog>>()
const displayName = computed(() => logtoState.value.name || accountState.value.name || (en.value ? 'Music creator' : '音乐创作者'))
const avatarInitial = computed(() => [...displayName.value.trim()].slice(0, 2).join(''))
const membershipLabel = computed(() => !membershipState.value ? (en.value ? 'Membership status unconfirmed' : '会员状态待确认')
  : membershipState.value.paidUntil && Date.parse(membershipState.value.paidUntil) > quoteNow.value
    ? membershipState.value.planLabel + (en.value ? ' member' : '会员')
    : ['processing', 'incomplete'].includes(membershipState.value.status ?? '')
      ? (en.value ? 'Verifying payment' : '付款核对中') : (en.value ? 'Free account' : '普通用户'))
const currency = ref<PaymentCurrency>('USD'), selected = ref(300), busy = ref(false), error = ref(''), paymentChoice = ref<PaymentChoice>('paypal')
const loading = ref(true), paypalAvailable = ref(false), paypalCatalog = ref<CreditPack[]>([]), stripeCatalog = ref<StripeCatalog>({ enabled:false, packages:[] }), blocked = ref(false), balance = ref<number|null>(null), musicCost = ref<number|null>(null)
const paypalQuote = ref<PaymentCatalog>()
const quoteReadFailed = ref({ paypal: false, stripe: false })
const perAudioDownload = ref(false)
const lyricsRewriteCost = ref<number|null>(null), descriptionRewriteCost = ref<number|null>(null), downloadCost = ref<number|null>(null)
const sdk = shallowRef<PaypalCheckout|null>(null)
const paypalPreparing = ref(false)
let paypalSdkOwner = '', paypalAttemptOwner = '', paypalAttempt = 0
const environment = ref(currentPaymentEnvironment())
const loadedOwner = ref(''), recoveryMessage = ref('')
const pendingStripeOrders = ref<Order[]>([])
const otherPendingOrders = ref<Order[]>([])
const guidance = ref<InstanceType<typeof PaymentGuidanceDialog>>()
const approvedPayPalOrder = ref('')
const recoveryOrders = computed(() => [...pendingStripeOrders.value, ...otherPendingOrders.value])
let initializedOwner = '', manualMethod = false
let refreshRun = 0
let backgroundCheck: Promise<void> | undefined
let checkoutWaiting = false
const methods = computed(() => stripeMethods(stripeCatalog.value))
const recommendation = computed(() => recommendedPayment(environment.value, methods.value, paypalAvailable.value, paypalCatalog.value))
const paymentOptions = computed(() => [
  { id: 'paypal' as PaymentChoice, enabled: paypalAvailable.value },
  ...methods.value.map(method => ({ id: method.id as PaymentChoice, enabled: method.enabled })),
].sort((left, right) => Number(right.id === recommendation.value) - Number(left.id === recommendation.value)))
const appleGuide = computed(() => applePayGuidance(environment.value, en.value))
const alternatives = computed(() => methods.value.filter(method => method.id !== 'apple_pay' && method.enabled && method.packages.some(pack => selectableCreditPack(pack))))
const currentMethod = computed(() => methods.value.find(method => method.id === paymentChoice.value))
const provider = computed(() => paymentChoice.value === 'paypal' ? 'paypal' : 'stripe')
const memberPackMode = computed(() => stripeCatalog.value.memberPacks === true || paypalQuote.value?.memberPacks === true)
const isMemberOffer = (pack: CreditPack) => pack.currency === 'USD' && pack.id.startsWith('member-pack-')
const selectedQuote = computed(() => provider.value === 'paypal' ? paypalQuote.value : stripeCatalog.value)
const packUnits = ref(1)
const amountInput = computed(() => (packUnits.value * 13).toFixed(2))
const customPackMode = computed(() => selectedQuote.value?.memberPacks === true
  && [100, 1300].includes(selectedQuote.value.customPackV1?.minCents ?? 0) && selectedQuote.value.customPackV1?.centsPerCredit === 13)
const displayPackQuote = computed(() => [selectedQuote.value, stripeCatalog.value, paypalQuote.value]
  .find(quote => quote?.memberPacks && quote.packages.some(isMemberOffer)))
const packSchemaUnavailable = computed(() => (selectedQuote.value?.memberPacks ? selectedQuote.value : displayPackQuote.value)?.memberPackSchemaReady === false)
const topupPeriod = computed(() => selectedQuote.value?.topupPeriod)
const periodDate = computed(() => topupPeriod.value ? new Date(topupPeriod.value.endsAt).toLocaleString(en.value ? 'en-US' : 'zh-CN', {dateStyle:'medium',timeStyle:'long'}) : '')
const available = computed(() => {
  if (quoteReadFailed.value[provider.value]) return false
  const ready = provider.value === 'paypal' ? paypalAvailable.value : !!currentMethod.value?.enabled
  if (!memberPackMode.value) return ready
  const period = topupPeriod.value
  return ready && selectedQuote.value?.memberPacks === true && !packSchemaUnavailable.value && !!period?.canBuy && quoteNow.value < Date.parse(period.salesUntil)
})
const catalog = computed(() => provider.value === 'paypal' ? paypalCatalog.value : currentMethod.value?.packages ?? [])
const quoteNow = ref(Date.now())
let quoteTimer: ReturnType<typeof setInterval> | undefined
const acceptancePack = computed(() => catalog.value.find(pack => pack.currency === currency.value && pack.acceptance === true))
const acceptanceExpired = computed(() => !!acceptancePack.value && !selectableCreditPack(acceptancePack.value, quoteNow.value))
const chosen = computed(() => catalog.value.find(pack => (!memberPackMode.value || isMemberOffer(pack)) && pack.currency === currency.value && pack.credits === selected.value && selectableCreditPack(pack, quoteNow.value)))
const standardTiers = [
  { credits: 100, zh: '灵感起步', en: 'STARTER' },
  { credits: 300, zh: '创作畅享', en: 'CREATOR' },
  { credits: 700, zh: '灵感满满', en: 'STUDIO' },
]
const miniTier = { credits: 35, zh: '轻量套餐', en: 'MINI' }
const miniAvailable = computed(() => paymentChoice.value === 'wechat_pay' && currency.value === 'CNY'
  && catalog.value.some(pack => pack.currency === 'CNY' && pack.credits === miniTier.credits))
const tiers = computed(() => {
  if (memberPackMode.value) {
    const current = catalog.value.filter(isMemberOffer)
    const offers = current.length ? current : (displayPackQuote.value?.packages ?? []).filter(isMemberOffer)
    return offers.map(pack => ({credits:pack.credits, zh:'会员增量包', en:'Member credit pack', amount:pack.amount, real:true}))
  }
  return (miniAvailable.value ? [miniTier, ...standardTiers] : standardTiers).map(tier => {
  const real = catalog.value.find(pack => pack.currency === currency.value && pack.credits === tier.credits)
  return { ...tier, amount: real?.amount ?? null, real: !!real }
  })
})
const currencyOptions = computed(() => provider.value === 'paypal'
  ? [{ currency:'USD' as const, enabled:true, reason:'' }]
  : currentMethod.value?.currencyOptions ?? [])
const symbol = computed(() => paymentCurrencySymbol(currency.value))
const songCount = (credits:number) => musicCost.value !== null && musicCost.value > 0 ? Math.floor(credits / musicCost.value) : null
const validCost = (value: unknown): number|null => typeof value === 'number' && Number.isSafeInteger(value) && value > 0 ? value : null
const costLabel = (value: number|null) => value === null ? (en.value ? 'Price unavailable' : '价格暂不可用') : (en.value ? `${value} ${value === 1 ? 'credit' : 'credits'}` : `${value} 积分`)
const customQuote = computed(() => customPackMode.value ? customMemberPack(amountInput.value, paymentChoice.value, topupPeriod.value?.remainderCents) : undefined)
const exceedsPaymentLimit = computed(() => {
  const max = selectedQuote.value?.customPackChannelMaxCents
  return !!customQuote.value && exceedsCustomPaymentLimit(customQuote.value.cents,max)
})
const purchase = computed(() => {
  if (customPackMode.value) return exceedsPaymentLimit.value ? undefined : customQuote.value
  const offer = chosen.value
  return offer ? { id: offer.id, amount: offer.amount.toFixed(2), credits: String(offer.credits) } : undefined
})
function updateSelectedTier() {
  if (memberPackMode.value) {
    if (!tiers.value.some(tier => tier.credits === selected.value)) selected.value = tiers.value[0]?.credits ?? 100
    return
  }
  if (acceptancePack.value) selected.value = 1
  else if (selected.value === 1 || (selected.value === miniTier.credits && !miniAvailable.value)) selected.value = 300
}
function selectPayment(choice: PaymentChoice, manual = true) {
  if (busy.value) return
  if (manual) manualMethod = true
  paymentChoice.value = choice
  currency.value = choice === 'paypal' ? 'USD' : preferredCurrency(methods.value.find(method => method.id === choice), currency.value)
  updateSelectedTier()
  if (manual && blocked.value && !loading.value) openGuidance()
}
function selectCurrency(value: PaymentCurrency) {
  if (!busy.value && currencyOptions.value.some(option => option.currency === value && option.enabled)) {
    currency.value = value
    updateSelectedTier()
  }
}
function methodName(id: PaymentChoice) {
  return id === 'paypal' ? 'PayPal' : id === 'apple_pay' ? 'Apple Pay' : id === 'wechat_pay' ? (en.value ? 'WeChat Pay' : '微信支付') : (en.value ? 'International credit / debit card' : '国际信用卡 / 借记卡')
}
function methodDescription(id: PaymentChoice) {
  if (id === 'paypal') return en.value ? 'Pay securely with your PayPal account' : '使用 PayPal 账户安全支付'
  if (id === 'apple_pay') return appleGuide.value.title
  if (id === 'wechat_pay') return memberPackMode.value ? (en.value ? 'Priced in USD. Confirm your CNY total before paying in WeChat.' : '美元统一定价，付款前确认人民币金额，再使用微信支付。') : (en.value ? 'Scan or authorize in WeChat. The displayed currency is the order currency.' : '在微信扫码或授权付款，以下价格为实际订单币种报价。')
  return en.value ? 'Pay with a credit or debit card' : '使用信用卡或借记卡付款'
}
function methodStatus(id: PaymentChoice) {
  const source = id === 'paypal' ? 'paypal' : 'stripe'
  if (quoteReadFailed.value[source]) return 'quote-error'
  const quote = source === 'paypal' ? paypalQuote.value : stripeCatalog.value
  if (memberPackMode.value) {
    if (!quote?.memberPacks) return 'quote-error'
    if (quote.memberPackSchemaReady === false) return 'schema-unavailable'
    if (!quote.topupPeriod) return 'membership-required'
    if (!quote.topupPeriod.canBuy || !(quoteNow.value < Date.parse(quote.topupPeriod.salesUntil))) return 'window-closed'
  }
  const ready = id === 'paypal' ? paypalAvailable.value : methods.value.some(method => method.id === id && method.enabled)
  return ready ? 'available' : 'disabled'
}
const selectedStatus = computed(() => methodStatus(paymentChoice.value))
function methodStatusLabel(id: PaymentChoice) {
  if (loading.value) return en.value ? 'Checking…' : '正在核对…'
  switch (methodStatus(id)) {
    case 'quote-error': return en.value ? 'Quote unavailable' : '报价暂不可用'
    case 'schema-unavailable': return en.value ? 'Purchases unavailable' : '暂不可购买'
    case 'membership-required': return en.value ? 'Active membership required' : '需有效会员'
    case 'window-closed': return en.value ? 'Purchase window closed' : '本期购买已结束'
    case 'available': return en.value ? 'Available' : '可用'
    default: return en.value ? 'Not available yet' : '暂未开通'
  }
}
function availabilityMessage(reason?: string) {
  if (selectedStatus.value === 'quote-error') return en.value ? 'The quote for this payment method is temporarily unavailable. Refresh and try again.' : '当前支付方式的报价暂不可用，请刷新后重试。'
  if (selectedStatus.value === 'schema-unavailable') return en.value ? 'Member pack purchases are temporarily unavailable. Prices are shown below.' : '增量包暂未开放购买，可先查看下方价格。'
  if (selectedStatus.value === 'membership-required') return en.value ? 'Extra credits require an active paid membership period. Gift and trial access do not include top-ups.' : '仅有效付费会员可加购积分。赠送或试用会员可在开通付费订阅后加购。'
  if (selectedStatus.value === 'window-closed') return en.value ? 'This payment method’s purchase window has closed. Refresh after renewal.' : '此支付方式的本期购买时间已结束，续订后可刷新加购。'
  if (reason === 'METHOD_DISABLED') return en.value ? 'This payment method is awaiting activation.' : '此支付方式待开通，当前可查看报价。'
  if (reason === 'ACCOUNT_COUNTRY_UNSUPPORTED') return en.value ? 'This payment method is not supported for the merchant account location.' : '当前商户账户地区暂不支持此支付方式。'
  if (reason === 'METHOD_METADATA_UNAVAILABLE') return en.value ? 'This payment method has not been confirmed available.' : '服务端尚未确认此支付方式可用。'
  return en.value ? 'Payments are not open yet. Server prices are shown for reference.' : '支付暂未开通，以下显示服务端报价。'
}
async function refreshMembershipBalance() {
  announceCreditsChanged()
  if (memberPackMode.value && !loading.value && !busy.value && !backgroundCheck) { await refreshInBackground(); return }
  try {
    const credits = await requestJson<{ enabled: boolean; balance: number }>('app/credits')
    if (credits.enabled) balance.value = credits.balance
  } catch { balance.value = null }
}
function applyInitialSelection(owner: string) {
  if (initializedOwner === owner) return
  approvedPayPalOrder.value = ''
  if (initializedOwner) { manualMethod = false; selected.value = 300 }
  initializedOwner = owner
  if (manualMethod) return
  let preference
  try { preference = readRechargePreference(sessionStorage, owner) } catch { /* Storage is optional. */ }
  const usable = preference && (preference.method === 'paypal'
    ? paypalAvailable.value && preference.currency === 'USD' && paypalCatalog.value.some(pack => pack.credits === preference.credits && selectableCreditPack(pack))
    : methods.value.some(method => method.id === preference.method && method.enabled && method.packages.some(pack => pack.currency === preference.currency && pack.credits === preference.credits && selectableCreditPack(pack))))
  const choice = usable ? preference!.method : recommendation.value
  if (choice) selectPayment(choice, false)
  if (usable && preference) {
    selectCurrency(preference.currency)
    selected.value = preference.credits
  }
}
watch([paymentChoice, currency, selected], () => {
  const owner = currentCreatorId()
  if (loading.value || !owner || owner !== loadedOwner.value) return
  try { saveRechargePreference(sessionStorage, owner, { method: paymentChoice.value, currency: currency.value, credits: selected.value }) } catch { /* Keep checkout usable without storage. */ }
})
function assertOwner(owner: string | null | undefined) {
  if (!owner || currentCreatorId() !== owner) throw new Error('Payment identity changed')
}
function rememberOrder(owner: string, orderId: string, provider: 'stripe' | 'paypal' | 'paypal-approved', finished = false) {
  try {
    const ids=readPendingOrders(localStorage,owner,provider)
    savePendingOrders(localStorage,owner,finished?ids.filter(id=>id!==orderId):[...ids,orderId],provider)
  } catch { /* Server order history remains authoritative when browser storage is unavailable. */ }
}
function refreshInBackground() {
  if (loading.value || busy.value) return Promise.resolve()
  if (!backgroundCheck) {
    const check = refresh(true).finally(() => { if (backgroundCheck === check) backgroundCheck = undefined })
    backgroundCheck = check
  }
  return backgroundCheck
}
async function refresh(silent = false) {
  if (!silent) backgroundCheck = undefined
  const run=++refreshRun
  const previousOwner=loadedOwner.value
  let keepVisible=silent && !!previousOwner && previousOwner===currentCreatorId()
  function resetVisible() {
    loading.value=true; error.value=''
    pendingStripeOrders.value=[]; otherPendingOrders.value=[]; balance.value=null
    musicCost.value=null; lyricsRewriteCost.value=null; descriptionRewriteCost.value=null; downloadCost.value=null
  }
  if (!keepVisible) resetVisible()
  try {
    await ensureCreator(); await Promise.all([refreshAccountState().catch(() => undefined), refreshLogtoState().catch(() => undefined)])
    if(run!==refreshRun) return
    const owner = currentCreatorId()
    if (keepVisible && (owner!==previousOwner || !signedIn.value)) { keepVisible=false; resetVisible() }
    const [p,s,b] = await Promise.allSettled([
      requestJson<PaymentCatalog>('app/paypal/catalog'),requestJson<StripeCatalog>('app/stripe/catalog'),requestJson<{enabled:boolean;balance:number;musicCost:number;lyricsCost?:number;rewriteCost?:number;downloadCost?:number;perAudioDownload?:boolean}>('app/credits')
    ])
    if(run!==refreshRun) return
    assertOwner(owner)
    if (loadedOwner.value!==owner) sdk.value=null
    loadedOwner.value=owner!
    quoteReadFailed.value={paypal:p.status==='rejected',stripe:s.status==='rejected'}
    if (p.status==='fulfilled' || !keepVisible) {
      paypalQuote.value=p.status==='fulfilled'?p.value:undefined
      paypalAvailable.value=p.status==='fulfilled'&&p.value.enabled
      paypalCatalog.value=p.status==='fulfilled'?p.value.packages.filter(pack=>pack.currency==='USD'):[]
    }
    if (s.status==='fulfilled' || !keepVisible) stripeCatalog.value=s.status==='fulfilled'?s.value:{enabled:false,packages:[]}
    quoteNow.value=Date.now()
    applyInitialSelection(owner!)
    if(!paypalAvailable.value && paymentChoice.value==='paypal' && !manualMethod) {
      const first = methods.value.find(method => method.enabled) ?? methods.value.find(method => method.id==='card')
      if(first)selectPayment(first.id, false)
    }
    updateSelectedTier()
    let confirmedBalance = keepVisible ? balance.value : null
    if(b.status==='fulfilled') {
      musicCost.value=validCost(b.value.musicCost)
      lyricsRewriteCost.value=validCost(b.value.lyricsCost)
      descriptionRewriteCost.value=validCost(b.value.rewriteCost)
      downloadCost.value=validCost(b.value.downloadCost)
      perAudioDownload.value=b.value.perAudioDownload === true
      confirmedBalance=b.value.enabled?b.value.balance:null
    }
    let returned: Omit<Order, 'provider'> | undefined
    if (wechatReturnOwner && wechatReturnOwner !== owner) {
      wechatReturnId = undefined
      wechatReturnOwner = undefined
      wechatReturnNotice.value = ''
    }
    const returnedId = wechatReturnId
    if (signedIn.value && returnedId) {
      try {
        const order = await requestJson<Omit<Order, 'provider'>>('app/stripe/orders/' + returnedId)
        if (run !== refreshRun) return
        assertOwner(owner)
        if (order.orderId !== returnedId || order.paymentMethod !== 'wechat_pay') throw new Error('Payment order changed')
        returned = order
        wechatReturnOwner = owner!
        if (!isPendingOrder(order.status)) wechatReturnId = undefined
        const cleanUrl = new URL(window.location.href)
        if (returnedWeChatOrderId(cleanUrl.searchParams) === returnedId) {
          cleanUrl.searchParams.delete('wechat_order')
          window.history.replaceState(window.history.state, '', cleanUrl.pathname + cleanUrl.search + cleanUrl.hash)
          if (order.purchaseKind === 'TOPUP') activeView.value = 'credits'
        }
        if (order.status === 'PAID') wechatReturnNotice.value = en.value ? 'WeChat payment confirmed.' : '微信付款已确认。'
        else if (isPendingOrder(order.status)) wechatReturnNotice.value = en.value ? 'WeChat payment is pending confirmation. Check the original order before paying again.' : '微信付款待确认，请先核对原订单，勿重复付款。'
        else wechatReturnNotice.value = en.value ? 'The original WeChat order is closed. Check its details in your orders.' : '原微信订单已关闭，可在订单管理中查看详情。'
      } catch {
        if (run !== refreshRun) return
        assertOwner(owner)
        wechatReturnNotice.value = en.value ? 'Could not verify this WeChat payment. Check the original order.' : '暂时无法核对微信付款，请查看原订单。'
      }
    }
    if(signedIn.value && (returned||memberPackMode.value||paypalAvailable.value||methods.value.some(method => method.enabled)||keepVisible&&blocked.value)) {
      const endpoints=['app/paypal/orders','app/stripe/orders','app/payments/orders']
      const histories=await Promise.allSettled(endpoints.map(url=>requestJson<{orders:(Omit<Order,'provider'> & {legacyReadOnly?:boolean})[]}>(url)))
      if(run!==refreshRun) return
      assertOwner(owner)
      const stripePaid = returned?.status === 'PAID'
      let hasUnresolved = false, otherStripePaid = false
      const unresolvedStripe: Order[] = []
      const unresolvedOther: Order[] = []
      if (returned && isPendingOrder(returned.status)) {
        unresolvedStripe.push({ ...returned, provider: 'stripe' })
        hasUnresolved = true
      }
      for(let i=0;i<histories.length;i++) {
        const history=histories[i]
        if(history.status==='rejected') {
          hasUnresolved=true
          if (keepVisible && i===1) unresolvedStripe.push(...pendingStripeOrders.value.filter(order=>order.orderId!==returned?.orderId))
          if (keepVisible && i!==1) unresolvedOther.push(...otherPendingOrders.value.filter(order=>order.provider===(i===0?'paypal':'airwallex')))
          continue
        }
        for(const order of history.value.orders.filter(order=>isPendingOrder(order.status as OrderStatus))) {
          // Only an explicit server-side old-channel isolation decision releases this block.
          // A new Stripe order still needs its own authoritative status, regardless of other channels.
          if(endpoints[i]!=='app/stripe/orders' && order.legacyReadOnly===true)continue
          if(endpoints[i]==='app/stripe/orders') {
            if (returned?.orderId === order.orderId) continue
            try {
              const current=await requestJson<Omit<Order,'provider'>>(`app/stripe/orders/${encodeURIComponent(order.orderId)}`)
              if(run!==refreshRun) return
              assertOwner(owner)
              if(current.orderId!==order.orderId) throw new Error('Payment order changed')
              if(current.status==='PAID') otherStripePaid=true
              else if(isPendingOrder(current.status)) { hasUnresolved=true; unresolvedStripe.push({...order,...current,provider:'stripe'}) }
            } catch {
              hasUnresolved=true
              const previous = keepVisible && pendingStripeOrders.value.find(item=>item.orderId===order.orderId)
              unresolvedStripe.push(previous || {...order,status:'UNKNOWN',provider:'stripe'})
            }
          } else {
            hasUnresolved=true
            unresolvedOther.push({...order, provider: i===0 ? 'paypal' : 'airwallex'})
          }
        }
      }
      assertOwner(owner)
      // Read the balance again after verification, which may have just settled the order.
      try {
        const fresh=await requestJson<{enabled:boolean;balance:number}>('app/credits')
        if(fresh.enabled)confirmedBalance=fresh.balance
      } catch { /* Keep the last confirmed balance if the follow-up read fails. */ }
      if(run!==refreshRun) return
      assertOwner(owner)
      pendingStripeOrders.value=unresolvedStripe
      otherPendingOrders.value=unresolvedOther
      blocked.value=hasUnresolved
      balance.value=confirmedBalance
      if(stripePaid || otherStripePaid) announceCreditsChanged()
      if(run===refreshRun) await monthlyMembership.value?.refresh()
    } else {
      blocked.value=keepVisible && signedIn.value && blocked.value
      balance.value=confirmedBalance
    }
  } catch {
    if(run===refreshRun) {
      blocked.value=true
      if (!keepVisible || currentCreatorId()!==previousOwner || !signedIn.value) {
        pendingStripeOrders.value=[]; otherPendingOrders.value=[]; balance.value=null
      }
      quoteReadFailed.value={paypal:true,stripe:true}
    }
  }
  finally {
    if(run===refreshRun){
      loading.value=false
      if(paymentChoice.value==='paypal' && paypalAvailable.value && !blocked.value) void prepareSelectedPaypal()
    }
  }
}
async function prepareSelectedPaypal() {
  const owner=loadedOwner.value
  if(!owner || currentCreatorId()!==owner || !paypalAvailable.value || paymentChoice.value!=='paypal' || blocked.value) return
  if((sdk.value && paypalSdkOwner===owner) || (paypalPreparing.value && paypalAttemptOwner===owner)) return
  const attempt=++paypalAttempt
  paypalAttemptOwner=owner; paypalPreparing.value=true
  try {
    const config=await requestJson<PaypalSdkConfig>('app/paypal/sdk-config')
    assertOwner(owner)
    const checkout=await preparePaypalCheckout(config, {
          onApproved: async id => {
            try {
              assertOwner(owner)
              const result = await requestJson<{orderId:string;status:string}>(`app/paypal/orders/${encodeURIComponent(id)}/capture`,'POST',undefined,30000)
              assertOwner(owner)
              if (result.orderId !== id || !['PAID','CANCELLED'].includes(result.status)) throw new Error('PayPal payment needs review')
              rememberOrder(owner,id,'paypal',true)
              rememberOrder(owner,id,'paypal-approved',true)
              if (result.status === 'PAID') announceCreditsChanged()
              await refresh()
              assertOwner(owner)
              if (result.status === 'CANCELLED') recoveryMessage.value=en.value?'This order was closed without a charge.':'订单已关闭，本次未扣款。'
            }
            catch (failure) {
              if (currentCreatorId()!==owner) { if(loadedOwner.value===owner) blocked.value=true; return }
              await refresh()
              if (currentCreatorId()!==owner) return
              blocked.value=true
              error.value=failure instanceof ApiError && failure.code==='PAYPAL_AMOUNT_LIMIT'
                ? (en.value?'PayPal declined this amount. Check or close this order before changing your selection.':'PayPal 拒绝了本次金额。请先核对或关闭原订单，再调整付款选择。')
                : (en.value?'Payment is being checked. Please do not pay again.':'付款正在核对，请勿重复支付。')
              if (blocked.value) guidance.value?.open()
            }
          },
          onCancel: async id => {
            try {
              await paypalOrderAction(owner, id, 'close')
              await refresh()
              if (currentCreatorId()===owner && blocked.value) openGuidance()
            } catch { if (currentCreatorId()===owner) { blocked.value=true; openGuidance() } }
          },
          onError: () => { if (currentCreatorId()===owner) { blocked.value=true; openGuidance() } },
    })
    if(attempt===paypalAttempt && currentCreatorId()===owner) { sdk.value=checkout; paypalSdkOwner=owner }
  } catch { if(attempt===paypalAttempt) sdk.value=null }
  finally { if(attempt===paypalAttempt) paypalPreparing.value=false }
}
watch(paymentChoice, choice => { if(choice==='paypal' && !loading.value) void prepareSelectedPaypal() })
function openGuidance() {
  recoveryMessage.value=''
  error.value=''
  guidance.value?.open()
}
function recoverable(order: Order) {
  return order.status==='PENDING' && order.provider!=='airwallex' && !order.legacyReadOnly && !order.cancellationRequested
}
function recoveryMethod(order: Order) {
  return order.provider==='airwallex' ? 'Airwallex' : methodName(order.provider==='paypal' ? 'paypal' : order.paymentMethod ?? 'card')
}
async function recheckOrders() {
  const owner = loadedOwner.value
  await refresh()
  if (owner && loadedOwner.value===owner && currentCreatorId()===owner && !blocked.value) guidance.value?.close()
}
async function recoverOrder(order: Order, action: 'resume' | 'cancel' | 'check' | 'capture') {
  if (busy.value || loading.value) return
  const owner=currentCreatorId()
  if (!owner || owner!==loadedOwner.value) { blocked.value=true; pendingStripeOrders.value=[]; balance.value=null; error.value=en.value?'Your account changed. Refresh order status to continue.':'账号已变更，请刷新订单状态后继续。'; return }
  ++refreshRun
  backgroundCheck=undefined
  busy.value=true; error.value=''; recoveryMessage.value=''
  try {
    if (order.provider==='airwallex') { await recheckOrders(); return }
    if (action!=='check' && !recoverable(order)) return
    if (action==='capture' && (order.provider!=='paypal' || approvedPayPalOrder.value!==order.orderId || order.paymentReviewRequired)) return
    const path=`app/stripe/orders/${encodeURIComponent(order.orderId)}`
    const stripeResult = order.provider==='stripe'
      ? await requestJson<import('../components/WeChatQuoteDialog.vue').WeChatPayment>(action==='check'?path:`${path}/${action}`,action==='check'?'GET':'POST',undefined,30000)
      : undefined
    const result = stripeResult ?? await paypalOrderAction(owner,order.orderId,action==='cancel'?'close':action)
    assertOwner(owner)
    if (result.orderId!==order.orderId) throw new Error('Payment order changed')
    const terminal=result.status==='PAID' || result.status==='CANCELLED' || result.status==='FAILED'
    if (action==='resume' && (stripeResult?.wechatQrData || stripeResult?.wechatH5Url) && !terminal) {
      if (stripeResult.wechatH5Url) rememberOrder(owner, order.orderId, 'stripe')
      guidance.value?.close()
      await wechatDialog.value?.showPayment(stripeResult)
      return
    }
    if (action==='resume' && result.checkoutUrl && !terminal) {
      const url=trustedCheckoutUrl(result.checkoutUrl,order.provider)
      rememberOrder(owner,order.orderId,order.provider)
      window.location.assign(url)
      return
    }
    if (order.provider==='paypal' && result.status==='APPROVED') {
      approvedPayPalOrder.value=order.orderId
      rememberOrder(owner,order.orderId,'paypal-approved')
      recoveryMessage.value=en.value?'PayPal has authorized this order. Confirm to complete the original payment.':'PayPal 已授权这笔订单，请确认完成原付款。'
      return
    }
    if (terminal) {
      rememberOrder(owner,order.orderId,order.provider,true)
      if (order.provider==='paypal') rememberOrder(owner,order.orderId,'paypal-approved',true)
      approvedPayPalOrder.value=''
      if (result.status==='PAID') announceCreditsChanged()
    }
    await refresh()
    assertOwner(owner)
    recoveryMessage.value=result.status==='FAILED'
      ? (en.value?'Payment for the original order failed.':'原订单支付失败。')
      : result.status==='PAID'
      ? (en.value?'Payment confirmed. Check your current credit balance above.':'已确认付款，可查看上方当前积分余额。')
      : result.status==='CANCELLED'
        ? (en.value?'This unpaid order is closed. Review your selection below.':'此未付款订单已关闭，套餐选择已保留，请核对后继续。')
        : (en.value?'The original order is still being checked. Please do not pay again.':'原订单仍在核对中，请勿重复付款。')
    if (result.status==='CANCELLED' && !blocked.value) guidance.value?.close()
  } catch { blocked.value=true; error.value=en.value?'The order still needs checking. Refresh its status before paying again.':'订单仍需核对，请刷新状态后再继续付款。' }
  finally { busy.value=false }
}
async function checkout() {
  if(loading.value || busy.value || checkoutWaiting || !signedIn.value) return
  if(blocked.value) { openGuidance(); return }
  if(backgroundCheck) {
    const owner=currentCreatorId(), method=paymentChoice.value, pack=purchase.value
    const period=topupPeriod.value?.reference
    checkoutWaiting=true
    try { await backgroundCheck } finally { checkoutWaiting=false }
    if(loading.value || busy.value || !signedIn.value || currentCreatorId()!==owner || paymentChoice.value!==method
      || purchase.value?.id!==pack?.id || purchase.value?.amount!==pack?.amount || topupPeriod.value?.reference!==period) return
    if(blocked.value) { openGuidance(); return }
  }
  if((provider.value==='paypal' && paypalPreparing.value) || !available.value || !purchase.value) return
  if(paymentChoice.value==='wechat_pay' && memberPackMode.value) {
    await wechatDialog.value?.open({kind:'TOPUP',packageId:purchase.value.id,periodRef:topupPeriod.value?.reference})
    return
  }
  busy.value=true; error.value=''; recoveryMessage.value=''
  try {
    const owner=currentCreatorId(), pack=purchase.value
    const periodRef = memberPackMode.value ? topupPeriod.value?.reference : undefined
    const confirmation = customQuote.value ? (en.value
      ? `Pay USD ${pack.amount}? Estimated credits: ${pack.credits}. When payment is confirmed, we recalculate using any leftover cents from this subscription period. Unused credits and leftover cents expire on ${periodDate.value}.`
      : `确认支付 ${pack.amount} 美元？预计到账 ${pack.credits} 积分。付款确认时，将结合本期尚未折算为积分的金额重新计算。未使用积分和未折算金额将于 ${periodDate.value} 随本期会员到期清零。`)
      : (en.value
        ? `Pay USD ${pack.amount} for ${pack.credits} credits? Unused credits expire on ${periodDate.value}.`
        : `确认支付 ${pack.amount} 美元购买 ${pack.credits} 积分？未使用积分将于 ${periodDate.value} 随本期会员到期清零。`)
    if (memberPackMode.value && (!periodRef || !pack.id.startsWith('member-pack-') ||
      !window.confirm(confirmation))) return
    assertOwner(loadedOwner.value)
    if(provider.value==='stripe') {
      const selection = customPackMode.value
        ? {packageId:pack.id,paymentMethod:currentMethod.value!.id}
        : stripeOrderRequest(currentMethod.value,chosen.value,currency.value)
      const order=await requestJson<{orderId:string;checkoutUrl:string}>('app/stripe/orders','POST',{...selection,periodRef},30000)
      if(!owner || owner!==currentCreatorId()) throw new Error('identity changed')
      rememberOrder(owner,order.orderId,'stripe')
      window.location.assign(trustedCheckoutUrl(order.checkoutUrl,'stripe'))
      return
    }
    const createOrder=async () => {
      const order=await requestJson<{orderId:string;checkoutUrl:string;paypalOrderId:string}>('app/paypal/orders','POST',{packageId:pack.id,periodRef},30000)
      if(!owner || owner!==currentCreatorId()) throw new Error('identity changed')
      rememberOrder(owner,order.orderId,'paypal')
      return order
    }
    // Do not allow another order while the PayPal session is awaiting approval.
    if (provider.value==='paypal'&&sdk.value) { blocked.value=true; await sdk.value.start(createOrder); return }
    const order=await createOrder()
    const url=new URL(order.checkoutUrl)
    if(url.protocol!=='https:' || !['www.paypal.com','www.sandbox.paypal.com'].includes(url.hostname) || url.username || url.password || url.port) throw new Error('invalid url')
    window.location.assign(url.href)
  } catch (failure) {
    if (failure instanceof ApiError && failure.code==='PAYPAL_AMOUNT_LIMIT') {
      await refresh()
      error.value=en.value?'PayPal declined this amount. Choose a lower amount or another payment method.':'金额超过 PayPal 本次交易限额，请调低金额或更换支付方式。'
    } else if (memberPackMode.value && failure instanceof ApiError && [403,409].includes(failure.status)) {
      await refresh()
      if (blocked.value) openGuidance()
      else error.value=en.value?'Membership and orders refreshed. Review the current period before checking out again.':'已刷新会员周期和订单。请核对当前到期时间及待支付订单后再购买。'
    } else {
      await refresh()
      blocked.value=true
      openGuidance()
      error.value=en.value?'We could not confirm the order. Check its status to avoid paying twice.':'订单状态暂时无法确认，请先核对，避免重复付款。'
    }
  }
  finally { busy.value=false }
}
function restoredPage(event: PageTransitionEvent) { if(event.persisted) void refreshInBackground() }
usePaymentRefresh({ enabled: () => signedIn.value, busy: () => busy.value || loading.value || !!monthlyMembership.value?.isBusy,
  pending: () => blocked.value || ['open','creating','processing','incomplete'].includes(membershipState.value?.status ?? ''),
  refresh: refreshInBackground,
})
onMounted(() => { quoteTimer=setInterval(() => {quoteNow.value=Date.now()},1000); window.addEventListener('pageshow',restoredPage); void refresh() })
onUnmounted(() => { ++refreshRun; ++paypalAttempt; if(quoteTimer !== undefined)clearInterval(quoteTimer); window.removeEventListener('pageshow',restoredPage) })
</script>
<template>
  <div class="recharge">
    <WeChatQuoteDialog ref="wechatDialog" @refresh="refresh" />
    <PaymentGuidanceDialog ref="guidance" :busy="busy || loading"
      :title="en ? 'Check your payment before continuing' : '请先核对付款状态'" :close-label="en ? 'Back' : '返回'">
      <p v-if="error || recoveryMessage" role="status">{{ error || recoveryMessage }}</p>
      <p v-if="blocked && !recoveryOrders.length && !loading">{{ en ? 'We could not confirm your order status. Check again before paying.' : '暂时无法确认订单状态，请重新查询后再付款。' }}</p>
      <p v-if="blocked && purchase">{{ en ? 'Your current selection' : '你当前选择' }} · {{ methodName(paymentChoice) }} · {{ purchase.credits }} {{ en ? 'credits' : '积分' }}</p>
      <template v-for="order in recoveryOrders" :key="`${order.provider}:${order.orderId}`">
        <p>{{ recoveryMethod(order) }} · {{ orderAmount(order) }}<template v-if="order.credits"> · {{ order.creditsExact ?? order.credits }} {{ en ? 'credits' : '积分' }}</template><br>
          {{ recoverable(order) && !order.paymentReviewRequired ? (en ? 'Awaiting payment' : '待付款') : (en ? 'Awaiting verification' : '待核对') }} · {{ order.orderId }}
        </p>
        <button v-if="recoverable(order) && !order.paymentReviewRequired" type="button" class="primary" :disabled="busy || loading"
          @click="recoverOrder(order, approvedPayPalOrder === order.orderId && order.provider === 'paypal' ? 'capture' : 'resume')">
          {{ approvedPayPalOrder === order.orderId && order.provider === 'paypal' ? (en ? 'Confirm PayPal payment' : '确认原 PayPal 付款') : (en ? 'Continue original payment' : '继续原订单付款') }}
        </button>
        <button v-if="recoverable(order)" type="button" :disabled="busy || loading" @click="recoverOrder(order, 'cancel')">
          {{ en ? 'Close this order and keep my selection' : '关闭原单，保留当前选择' }}
        </button>
        <button v-else type="button" :disabled="busy || loading" @click="recoverOrder(order, 'check')">{{ en ? 'Check this order' : '核对这笔订单' }}</button>
      </template>
      <button v-if="blocked && !recoveryOrders.length" type="button" class="primary" :disabled="busy || loading" @click="recheckOrders">{{ en ? 'Check again' : '重新查询' }}</button>
    </PaymentGuidanceDialog>
    <p v-if="wechatReturnNotice" class="recovery-message" role="status">{{ wechatReturnNotice }}</p>
    <div class="recharge-account">
      <div class="creator-identity">
        <span class="creator-avatar" aria-hidden="true">{{ signedIn ? avatarInitial : '♪' }}</span>
        <div class="creator-name"><strong>{{ signedIn ? displayName : (en ? 'Welcome to create' : '欢迎开启创作') }}</strong><span class="membership-badge">{{ signedIn ? membershipLabel : (en ? 'Guest' : '访客') }}</span></div>
      </div>
      <div class="account-credits"><span>{{ en ? 'Available credits' : '当前积分' }}</span><strong>{{ balance === null ? '—' : balance }}</strong></div>
      <div class="recharge-shortcuts">
        <button v-if="membershipState?.canUpgrade" type="button" class="topup-shortcut" @click="activeView = 'membership'; monthlyMembership?.openUpgrade()">{{ en ? 'Upgrade by paying the difference' : '补差价升级会员' }}</button>
        <button v-if="membershipState?.canPrepay" type="button" class="topup-shortcut" @click="activeView = 'membership'; monthlyMembership?.openPrepay()">{{ en ? 'One-time pass · Next period' : '一次性会员套餐 · 次月生效' }}</button>
        <button type="button" class="topup-shortcut" @click="activeView = 'credits'"><span aria-hidden="true">＋</span>{{ en ? 'Buy extra credits' : '单独购买积分' }}</button>
        <button v-if="props.embedded" class="order-management" type="button" @click="emit('orders')"><NavIcon name="orders" />{{ en ? 'My orders' : '订单管理' }}</button>
        <RouterLink v-else class="order-management" to="/account/orders"><NavIcon name="orders" />{{ en ? 'My orders' : '订单管理' }}</RouterLink>
      </div>
    </div>
    <div class="recharge-heading">
      <h1>{{ activeView === 'membership' ? (en ? 'Find your creative rhythm' : '选择适合你的创作节奏') : (en ? 'More credits for your next idea' : '为本期创作，加一点灵感') }}</h1>
      <p>{{ activeView === 'membership' ? (en ? 'From your first song to your next collection' : '从第一首歌，到持续创作') : (memberPackMode ? (en ? 'One-time credit purchases for your current paid period' : '按需加购，积分在当前付费周期内有效') : (en ? 'Choose the credits you need for your music' : '选择适合你的创作积分套餐')) }}</p>
      <div class="recharge-tabs" role="group" :aria-label="en ? 'Membership and credits' : '会员与积分'">
        <button type="button" :aria-pressed="activeView === 'membership'" @click="activeView = 'membership'">{{ en ? 'Membership' : '会员订阅' }}</button>
        <button type="button" :aria-pressed="activeView === 'credits'" @click="activeView = 'credits'">{{ en ? 'Extra credits' : '积分加购' }}</button>
      </div>
    </div>
    <section v-show="activeView === 'membership'" class="subscription-view">
      <p class="billing-cycle"><NavIcon name="repeat" />{{ en ? 'Membership · USD pricing · applicable taxes included' : '会员订阅 · 美元定价 · 已含适用税费' }}</p>
      <MonthlyMembership v-if="signedIn" ref="monthlyMembership" :key="currentCreatorId() ?? undefined" :download-cost="downloadCost" @state="membershipState = $event" @paid="refreshMembershipBalance" />
      <div v-else class="membership-signin">
        <NavIcon name="music" />
        <h2>{{ en ? 'Your next song starts here' : '让下一个灵感，成为一首歌' }}</h2>
        <p>{{ en ? 'Sign in to choose a plan and manage your membership.' : '登录后即可查看会员方案，管理订阅与创作积分。' }}</p>
        <button v-if="props.embedded" type="button" class="pay-button" @click="emit('login')">{{ en ? 'Sign in to view plans' : '登录查看会员方案' }}</button>
        <RouterLink v-else class="pay-button" to="/account">{{ en ? 'Sign in to view plans' : '登录查看会员方案' }}</RouterLink>
      </div>
      <div class="free-benefits"><NavIcon name="headphones" /><p>{{ en ? 'Every creator can preview songs for free, finalize a version and publish it to Discover.' : '所有用户均可免费试听、确认定稿，并将歌曲发布到广场。' }}</p></div>
      <p class="credit-action-note">{{ en ? 'Creation, adjustments and downloads use credits. Each action shows its cost before you continue.' : '创作、调整和下载按对应功能消耗积分，具体费用在操作前显示。' }}<template v-if="perAudioDownload">{{ en ? ' Once a recording is unlocked, repeat downloads are free during your active membership.' : '会员有效期内，同一音频版本解锁后重复下载免费。' }}</template></p>
    </section>
    <div v-show="activeView === 'credits'" class="credit-purchase">
      <p v-if="memberPackMode" class="notice" data-testid="member-pack-period">
        <template v-if="packSchemaUnavailable">{{ en ? 'Member pack purchases are temporarily unavailable. Prices are shown below.' : '增量包暂未开放购买，可先查看下方价格。' }}</template>
        <template v-else-if="selectedStatus === 'quote-error'">{{ availabilityMessage() }}</template>
        <template v-else-if="!selectedQuote?.memberPacks">{{ en ? 'The quote for this payment method is unavailable. You can still view pack prices.' : '当前支付方式的报价暂不可用，可先查看下方套餐价格。' }}</template>
        <template v-else-if="topupPeriod">
          {{ en ? `Credits expire on ${periodDate} with your current paid period. Unused credits do not roll over. This is a one-time purchase.` : `增量包仅在本期有效，未使用积分将于 ${periodDate} 清零。增量包为单次付款，不会自动续购。` }}
          <span v-if="!topupPeriod.canBuy || !(quoteNow < Date.parse(topupPeriod.salesUntil))">{{ en ? 'This checkout window has closed. Refresh after renewal.' : '此支付方式的本期购买时间已结束，续订后可刷新加购。' }}</span>
        </template>
        <template v-else>{{ availabilityMessage() }}</template>
      </p>
      <div class="recharge-body">
        <div class="main-column">
          <section class="section methods">
            <div class="section-head"><div><h2>{{ en?'Payment method':'支付方式' }}</h2><p>{{ en?'Choose a payment method to view prices.':'选择付款方式，查看对应价格。' }}</p></div></div>
            <button v-for="method in paymentOptions" :key="method.id" type="button" class="method" :data-method="method.id" :class="{selected:paymentChoice===method.id,muted:!method.enabled}" :aria-pressed="paymentChoice===method.id" :disabled="busy" @click="selectPayment(method.id)">
              <span class="method-logo" :class="method.id==='paypal'?'paypal':method.id==='wechat_pay'?'wechat':method.id==='apple_pay'?'apple':'card'">{{ method.id==='paypal'?'P':method.id==='wechat_pay'?'●':method.id==='apple_pay'?'Pay':'▤' }}</span>
              <div><strong>{{ methodName(method.id) }}</strong><small>{{ methodDescription(method.id) }}</small></div><span class="method-status"><span v-if="recommendation===method.id" class="recommendation" data-testid="payment-recommendation">{{ en?'Recommended':'推荐' }}</span>{{ methodStatusLabel(method.id) }}</span>
            </button>
          </section>
          <section class="section">
            <div class="section-head">
              <div><h2>{{ customPackMode ? (en ? 'Choose an amount' : '选择充值金额') : (en ? 'Choose a credit pack' : '选择积分套餐') }}</h2><p v-if="!customPackMode">{{ en ? 'Credits and the amount to pay are shown for each pack.' : '选择所需积分，按显示金额付款。' }}</p></div>
              <div class="currency-switch" :aria-label="en?'Payment currency':'支付币种'">
                <button v-for="option in currencyOptions" :key="option.currency" type="button" :data-currency="option.currency" :aria-pressed="currency===option.currency" :disabled="busy||!option.enabled" @click="selectCurrency(option.currency)">{{ option.currency }} {{ paymentCurrencySymbol(option.currency) }}</button>
              </div>
            </div>
            <p v-if="paymentChoice==='wechat_pay' && currencyOptions.some(option=>option.currency==='USD'&&!option.enabled)" class="currency-note" data-testid="wechat-usd-unavailable">{{ memberPackMode ? (en?'WeChat Pay cannot process these USD packs for this merchant. Choose another available method.':'当前商户不支持微信美元付款，请选择其他已开放的方式。') : (en?'WeChat Pay in USD is not supported for this merchant account. Choose an available CNY or GBP quote instead.':'当前商户账户不支持微信美元付款，可选择已开放的人民币或英镑报价；美元套餐仍可使用银行卡或 Apple Pay。') }}</p>
            <div v-if="!available" class="notice">{{ loading ? (en?'Checking payment availability…':'正在检查支付状态…') : availabilityMessage(currentMethod?.reason) }}
              <button v-if="!loading && selectedStatus === 'quote-error'" type="button" class="refresh-payment" data-testid="quote-retry" :disabled="busy" @click="refresh()">{{ en ? 'Refresh quote' : '刷新报价' }}</button>
            </div>
            <div v-if="acceptancePack" class="notice" data-testid="acceptance-offer">
              <strong>{{ en?'Temporary payment verification':'临时收款验收套餐' }}</strong>
              <p>{{ en?'Only available to this account: 1 credit, one purchase per payment method.':'仅当前账号可用：1 积分，每个支付渠道限购一次。' }}</p>
              <p>{{ en?'Expires at':'到期时间' }} {{ acceptancePack.expiresAt }}</p>
              <button type="button" data-testid="select-acceptance-offer" :disabled="busy||acceptanceExpired||!available" :aria-pressed="selected===1" @click="selected=1">{{ acceptanceExpired?(en?'Offer expired':'报价已过期'):symbol+acceptancePack.amount.toFixed(2) }}</button>
            </div>
            <div class="credit-usage" data-testid="credit-usage-rules">
              <h3>{{ en ? 'How credits are used' : '积分如何扣除' }}</h3>
              <ul>
                <li>{{ en ? 'The first lyric generation for each song is free. Each successful music generation gives that song one more free lyric generation.' : '每首歌首次生成歌词免费；每成功生成一次音乐，该歌曲可再免费生成一次歌词。' }}</li>
                <li>{{ en ? 'Rewrite the whole song’s lyrics: ' : '整首歌词重写：' }}{{ costLabel(lyricsRewriteCost) }}{{ en ? ' each' : ' / 次' }}</li>
                <li>{{ en ? 'Generate music: ' : '生成音乐：' }}{{ costLabel(musicCost) }}{{ en ? ' each' : ' / 次' }}</li>
                <li v-if="perAudioDownload">{{ en ? 'First download of each recording costs ' : '每个音频版本首次下载扣 ' }}{{ costLabel(downloadCost) }}{{ en ? '. Repeat downloads are free during an active membership.' : '；会员有效期内重复下载该版本免费。' }}</li>
                <li v-else>{{ en ? 'First download of each work: ' : '每首作品首次下载：' }}{{ costLabel(downloadCost) }}{{ en ? '; later downloads of the same work are free.' : '；同一作品后续下载免费。' }}</li>
                <li>{{ en ? 'AI description rewrites: the first 5 each day are free, then ' : 'AI 改写描述：每天前 5 次免费，之后每次 ' }}{{ costLabel(descriptionRewriteCost) }}{{ en ? ' each. Selected lyric rewrites share this daily free allowance.' : '；歌词选段改写共用这 5 次免费额度。' }}</li>
              </ul>
            </div>
            <div v-if="customPackMode" class="custom-pack">
              <label for="member-pack-usd">{{ en ? 'Choose your credit pack' : '选择加购金额' }}</label>
              <div class="pack-selection" aria-live="polite"><strong>$ {{ amountInput }}</strong><span>{{ en ? 'Receive' : '到账' }} <b>{{ packUnits * 100 }}</b> {{ en ? 'credits' : '积分' }}</span><small>$0.13 / {{ en ? 'credit' : '积分' }}</small></div>
              <input id="member-pack-usd" v-model.number="packUnits" type="range" min="1" max="10" step="1" :disabled="busy" :aria-valuetext="en ? '$' + amountInput + ', ' + packUnits * 100 + ' credits' : amountInput + ' 美元，' + packUnits * 100 + ' 积分'" aria-describedby="member-pack-hint" />
              <div class="pack-ticks" aria-hidden="true"><span v-for="unit in 10" :key="unit" :class="{active: unit === packUnits}">$ {{ unit * 13 }}</span></div>
              <div class="pack-endpoints"><span>100 {{ en ? 'credits' : '积分' }}</span><span>1,000 {{ en ? 'credits' : '积分' }}</span></div>
              <p id="member-pack-hint">{{ en ? 'Each step adds $13 and 100 credits. Extra credits keep your current membership tier and expiry date.' : '每向右一档增加 $13，增加 100 积分。加购不改变会员等级及订阅到期日。' }}</p>
              <p v-if="exceedsPaymentLimit" role="status">{{ en ? 'This amount exceeds the payment method limit. Choose another method.' : '金额超过当前支付方式的限额，请更换付款方式。' }}</p>
            </div>
            <div v-else class="plans" :class="{ 'plans-four': miniAvailable || memberPackMode }">
              <button v-for="tier in tiers" :key="tier.credits" type="button" class="plan" :class="{selected:selected===tier.credits}" :aria-pressed="selected===tier.credits" :disabled="busy||!tier.real||!!acceptancePack" @click="selected=tier.credits; if (blocked && !loading) openGuidance()">
                <span v-if="tier.credits === 300" class="badge">{{ en?'POPULAR':'热门选择' }}</span><span class="plan-name">{{ en ? tier.en : tier.zh }}</span><strong>{{ tier.credits }} <small>{{ en?'credits':'积分' }}</small></strong>
                <span class="plan-price">{{ tier.amount===null?'—':(memberPackMode?'$':symbol)+tier.amount.toFixed(2) }}</span><span v-if="tier.amount===null" class="quote-unavailable">{{ en?'No server quote':'暂无服务端报价' }}</span><span v-if="songCount(tier.credits) !== null" class="plan-info">{{ en?`About ${songCount(tier.credits)} song generations`:`约可生成 ${songCount(tier.credits)} 次歌曲` }}</span><span class="radio" aria-hidden="true"></span>
              </button>
            </div>
          </section>
        </div>
        <aside class="summary">
          <h2>{{ en?'Your selection':'订单概览' }}</h2>
          <div v-if="memberPackMode" class="pack-expiry-notice" role="note">
            <h3>{{ en ? 'Credit expiry reminder' : '积分有效期提醒' }}</h3>
            <p>{{ en ? 'Additional credits are valid only during your current subscription period. All unused credits expire at the end of the billing cycle and do not roll over.' : '额外购买的积分仅在当前订阅周期内有效，到期未使用的积分将自动清零，不结转至下一订阅周期。' }}</p>
            <p v-if="selectedStatus === 'membership-required'">{{ en ? 'An active paid subscription is required to purchase extra credits.' : '增量包仅限有效付费订阅会员购买，请先开通会员。' }}</p>
            <button v-if="selectedStatus === 'membership-required'" type="button" class="subscribe-from-pack" @click="activeView = 'membership'">{{ en ? 'View memberships' : '去订阅' }}</button>
          </div>
          <div class="summary-line"><span>{{ en?'Credit pack':'积分套餐' }}</span><strong>{{ purchase?.credits ?? '—' }} {{ en?'credits':'积分' }}</strong></div><div class="summary-line"><span>{{ en?'Payment method':'支付方式' }}</span><strong>{{ paymentChoice==='paypal'?'PayPal':methodName(paymentChoice) }}</strong></div><div class="summary-line"><span>{{ en?'Currency':'支付币种' }}</span><strong>{{ paymentChoice==='wechat_pay' && memberPackMode ? 'CNY' : currency }}</strong></div>
          <div class="summary-total"><span>{{ paymentChoice==='wechat_pay' && memberPackMode ? (en?'Catalog price (USD)':'商品美元价格') : (en?'Total due (tax included)':'实付金额（含税）') }}</span><strong>{{ purchase ? symbol + purchase.amount : '—' }}</strong></div>
          <p v-if="paymentChoice==='wechat_pay' && memberPackMode" class="explain" data-testid="inclusive-price-notice">{{ en ? 'Priced in USD. Your fixed CNY payment total and exchange rate are shown for confirmation before checkout.' : '美元统一定价，下一步会显示汇率和本订单固定的人民币实付金额，确认后再付款。' }}</p>
          <p v-else class="explain" data-testid="inclusive-price-notice">{{ en ? 'The displayed price is your total payment, including applicable taxes. We cover payment processing fees.' : '页面标价即实付总额，已含适用税费，支付渠道手续费由我们承担。' }}</p><p class="explain">{{ en?'Credits are added after payment is confirmed.':'付款确认后，积分将添加到你的账号。' }}</p>
          <section v-if="paymentChoice==='apple_pay'" class="apple-guidance" data-testid="apple-pay-compatibility" role="note" :aria-label="en?'Apple Pay instructions':'Apple Pay 付款说明'">
            <h3>{{ appleGuide.title }}</h3><p>{{ appleGuide.detail }}</p>
            <p v-if="appleGuide.scan" class="apple-region">{{ en?'This cross-device flow is unavailable in China mainland. Choose another available payment method there.':'中国大陆不支持此跨设备扫码流程，请选择其他已开通的支付方式。' }}</p>
            <p class="explain">{{ en?'Apple Pay appears only on supported devices with an eligible wallet; you can also pay by card.':'Apple Pay 仅在兼容设备且钱包可用时显示，也可使用银行卡付款。' }}</p>
            <div v-if="alternatives.length" class="payment-alternatives"><button v-for="method in alternatives" :key="method.id" type="button" :data-alternative="method.id" :disabled="busy" @click="selectPayment(method.id)">{{ en?'Use '+methodName(method.id):'改用'+methodName(method.id) }}</button></div>
          </section>
          <section v-if="pendingStripeOrders.length" class="pending-payments" data-testid="recharge-pending-orders" :aria-label="en?'Unfinished payments':'未完成的付款'">
            <h3>{{ en?'Continue your unfinished payment':'继续未完成的付款' }}</h3>
            <p>{{ en?'Continue the original order or close it before choosing another payment method.':'可继续原订单；如需更换支付方式，请先关闭未付款订单。' }}</p>
            <div v-for="order in pendingStripeOrders" :key="order.orderId" class="pending-payment">
              <strong>{{ en?'Original order':'原订单' }}<template v-if="order.credits"> · {{ order.creditsExact ?? order.credits }} {{ en?'credits':'积分' }}</template></strong><span v-if="orderAmount(order)" class="pending-amount">{{ orderAmount(order) }}</span>
              <div v-if="order.status==='PENDING'" class="pending-actions"><button type="button" class="resume-payment" :disabled="busy||loading" @click="recoverOrder(order,'resume')">{{ en?'Continue original payment':'继续原订单付款' }}</button><button type="button" class="close-payment" :disabled="busy||loading" @click="recoverOrder(order,'cancel')">{{ en?'Close this unpaid order':'关闭此未付款订单' }}</button></div>
              <button v-else type="button" class="check-payment" :disabled="busy||loading" @click="recoverOrder(order,'check')">{{ en?'Check payment status':'核对付款状态' }}</button>
            </div>
          </section>
          <p v-if="recoveryMessage" class="recovery-message" role="status">{{ recoveryMessage }}</p>
          <button v-if="props.embedded && available && !signedIn" type="button" class="pay-button" @click="emit('login')">{{ en?'Sign in to continue':'登录后继续' }}</button>
          <RouterLink v-else-if="available && !signedIn" class="pay-button" to="/account">{{ en?'Sign in to continue':'登录后继续' }}</RouterLink>
          <button v-else v-show="!blocked" type="button" class="pay-button" :disabled="!available || !purchase || loading || busy || blocked || provider==='paypal'&&paypalPreparing" @click="checkout">{{ busy||loading?(en?'Checking payment…':'正在核对支付…'):provider==='paypal'&&paypalPreparing?(en?'Preparing PayPal…':'正在准备 PayPal…'):!available?methodStatusLabel(paymentChoice):paymentChoice==='paypal'?(en?'Continue with PayPal':'使用 PayPal 支付'):paymentChoice==='apple_pay'?(en?'Continue to Apple Pay checkout':'前往 Apple Pay 收银台'):paymentChoice==='wechat_pay'?(en?'Continue with WeChat Pay':'使用微信支付'):(en?'Pay by card':'使用银行卡支付') }}</button>
          <button v-if="signedIn && blocked" type="button" class="resolve-payment" :disabled="busy || loading" @click="openGuidance">{{ en?'Resolve payment and continue':'处理付款后继续' }}</button>
          <p v-if="blocked" class="warning">{{ recoveryOrders.length ? (en?'An order needs checking before you can pay again.':'有订单需要核对，处理完成后可继续付款。') : (en?'Order status could not be confirmed.':'暂时无法确认订单状态。') }} <button type="button" class="refresh-payment" :disabled="busy||loading" @click="refresh()">{{ en?'Refresh order status':'刷新订单状态' }}</button> <button v-if="props.embedded" type="button" class="order-entry" @click="emit('orders')">{{ en?'View pending orders':'查看待处理订单' }}</button><RouterLink v-else class="order-entry" to="/account/orders">{{ en?'View pending orders':'查看待处理订单' }}</RouterLink></p>
          <p v-if="error" class="warning" role="alert">{{ error }}</p>
        </aside>
      </div>
    </div>
    <footer class="recharge-footer"><p>{{ memberPackMode
      ? (en ? 'Extra credits are a one-time purchase and expire with the current paid period.' : '会员加购积分为单次购买，随当前付费周期到期清零。')
      : (en ? 'Review the credit and refund rules before payment.' : '付款前请阅读积分使用与退款规则。') }}</p><nav :aria-label="en ? 'Membership information' : '会员服务说明'"><RouterLink to="/legal/terms" target="_blank" rel="noopener">{{ en ? 'Membership terms' : '会员服务协议' }}</RouterLink><a href="/legal/terms.html#section-9" target="_blank" rel="noopener">{{ en ? 'Credit rules' : '积分使用规则' }}</a><RouterLink to="/help#faq">{{ en ? 'FAQ' : '常见问题' }}</RouterLink></nav></footer>
  </div>
</template>
<style scoped>
.pack-selection { display:flex; align-items:baseline; flex-wrap:wrap; gap:16px; margin:18px 0 24px; }
.pack-selection > strong { font-size:32px; color:#ec5946; }
.pack-selection b { font-size:26px; color:#ec5946; }
.pack-selection small { margin-left:auto; color:#87736a; }
.custom-pack input[type=range] { width:100%; max-width:none; padding:0; border:0; accent-color:#ef5747; cursor:pointer; min-height:32px; }
.pack-ticks { display:grid; grid-template-columns:repeat(10,minmax(0,1fr)); gap:2px; font-size:10px; color:#8b7d77; text-align:center; }
.pack-ticks .active { color:#dc483a; font-weight:700; }
.pack-endpoints { display:flex; justify-content:space-between; margin:10px 0 18px; font-size:12px; }
.pack-expiry-notice { background:#fff1ea; padding:15px; margin-bottom:18px; border-radius:12px; }
.pack-expiry-notice h3 { margin:0 0 8px; font-size:13px; color:#b84230; }
.pack-expiry-notice p { margin:8px 0 0; color:#70544a; font-size:12px; line-height:1.8; }
.subscribe-from-pack { margin-top:12px; padding:8px 16px; border:1px solid #ef5747; border-radius:20px; color:#c64736; background:white; cursor:pointer; }
@media(max-width:600px) { .pack-ticks { font-size:8px; } .pack-selection { gap:10px; } .pack-selection > strong { font-size:27px; } }
.custom-pack{display:grid;gap:.55rem}.custom-pack label{font-weight:650}.custom-pack input{max-width:18rem;border:1px solid #b7b0a8;border-radius:.6rem;padding:.65rem .8rem;font:inherit}.custom-pack p{margin:0;font-size:.9rem}
.method-status{display:grid;justify-items:end;gap:5px;max-width:94px}.recommendation{color:#ad4b36;background:#fff0e7;padding:3px 7px;border-radius:6px;font-weight:700}.apple-guidance,.pending-payments{padding:15px;margin:16px 0;border:1px solid #f0d7c8;border-radius:12px;background:#fff8f2}.apple-guidance h3,.pending-payments h3{font-size:14px;margin:0 0 8px}.apple-guidance p,.pending-payments p{font-size:12px;line-height:1.7;margin:7px 0;color:#786354}.apple-region{font-weight:600}.payment-alternatives,.pending-actions{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}.payment-alternatives button,.pending-actions button,.check-payment,.refresh-payment{border:1px solid #dbc4b5;border-radius:8px;background:#fff;padding:10px 12px;min-height:44px;color:#74513d;cursor:pointer;font-size:12px}.pending-actions button:first-child{background:#f2634d;color:white;border-color:#f2634d}.pending-payment{display:grid;gap:6px;padding:12px 0;border-top:1px solid #eddfd5;font-size:13px}.pending-amount{font-variant-numeric:tabular-nums;color:#74513d}.recovery-message{color:#327454;font-size:12px;line-height:1.7}.payment-alternatives button:disabled,.pending-actions button:disabled,.check-payment:disabled,.refresh-payment:disabled{opacity:.55;cursor:not-allowed}.refresh-payment{margin-top:10px}
.currency-switch{display:flex;gap:4px;padding:4px;border-radius:20px;background:#f8f3f0}.currency-switch button{border:0;background:transparent;border-radius:16px;padding:7px 11px;cursor:pointer;color:#897c73}.currency-switch button[aria-pressed=true]{background:#fff;color:#d8755c}.currency-switch button:disabled{opacity:.45;cursor:not-allowed}.currency-note{font-size:12px;line-height:1.7;color:#897c73}.apple{background:#f0eeed;color:#292420}.plan:disabled{cursor:not-allowed}.method{border:0}.plan-price{font-variant-numeric:tabular-nums}
.order-entry{display:inline-flex;align-items:center;min-height:44px;padding:10px 16px;margin-top:10px;background:#f2634d;border-radius:10px;color:white!important;font-weight:700;text-decoration:none}
.credit-usage{margin-bottom:22px;padding:17px 20px;border:1px solid #f4dfd5;border-radius:14px;background:#fff9f5}.credit-usage h3{margin:0 0 11px;font-size:15px;color:#594438}.credit-usage ul{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 22px;margin:0;padding-left:18px}.credit-usage li{font-size:12px;line-height:1.65;color:#78675d}.credit-usage li:first-child{grid-column:1/-1}
.recharge {
  max-width: 1364px;
  margin: 24px auto 60px;
  padding: 24px 30px 20px;
  border: 1px solid #f1e5e5;
  border-radius: 25px;
  background: #fffdfd;
  box-shadow: 0 8px 32px #70434008;
  color: #292323;
  font-family: var(--font-sans, "Microsoft YaHei", "PingFang SC", sans-serif);
}
.recharge h1, .recharge h2, .recharge h3 { font-family: inherit; }
.recharge-account { display: flex; align-items: center; flex-wrap: wrap; gap: 18px 26px; padding: 22px 6px; border-bottom: 1px solid #eee7e5; }
.creator-identity { display: flex; align-items: center; gap: 13px; min-width: 0; }
.creator-avatar { display: grid; place-items: center; flex: none; width: 44px; height: 44px; border-radius: 50%; background: #ef8b78; color: #fff; font-size: 16px; }
.creator-name { display: flex; align-items: center; flex-wrap: wrap; gap: 9px; min-width: 0; }
.creator-name > strong { font-size: 15px; max-width: 150px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.membership-badge { border-radius: 5px; background: #f3f0ef; padding: 3px 9px; color: #7b706b; font-size: 11px; }
.account-credits { display: flex; align-items: center; gap: 13px; padding-left: 26px; border-left: 1px solid #e8dedb; font-size: 13px; color: #847670; }
.account-credits strong { color: #ed604d; font-size: 28px; line-height: 1.2; font-variant-numeric: tabular-nums; font-weight: 700; }
.recharge-shortcuts { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; margin-left: auto; }
.recharge-shortcuts button, .recharge-shortcuts a { display: inline-flex; align-items: center; justify-content: center; gap: 8px; min-height: 38px; padding: 7px 17px; border: 1px solid #ddd5d2; border-radius: 22px; background: #fff; color: #5f534d; font-size: 12px; font-weight: 650; text-decoration: none; cursor: pointer; }
.recharge-shortcuts .topup-shortcut { color: #cd4b3c; border-color: #ea8e7d; }
.recharge-shortcuts .topup-shortcut > span { font-size: 19px; line-height: 1; }
.recharge-shortcuts svg { width: 16px; height: 16px; }
.recharge-heading { text-align: center; padding: 32px 0 0; }
.recharge-heading h1 { margin: 0; color: #292323; font-size: clamp(25px, 2.5vw, 32px); font-weight: 750; line-height: 1.35; letter-spacing: -.025em; }
.recharge-heading > p { margin: 8px 0 21px; color: #857975; font-size: 14px; line-height: 1.6; }
.recharge-tabs { display: inline-flex; max-width: 100%; gap: 5px; padding: 4px; border-radius: 30px; background: #f6eeee; }
.recharge-tabs button { min-height: 38px; min-width: 155px; padding: 8px 28px; border: 0; border-radius: 24px; background: transparent; color: #88736c; font: inherit; font-size: 13px; font-weight: 650; cursor: pointer; }
.recharge-tabs button[aria-pressed=true] { background: #fff; color: #d84c3d; box-shadow: 0 2px 7px #62443b14; }
.subscription-view { margin-top: 12px; }
.billing-cycle { display: flex; align-items: center; justify-content: center; gap: 6px; margin: 0 0 22px; color: #8a7871; font-size: 11px; }
.billing-cycle svg { width: 13px; height: 13px; }
.free-benefits { display: flex; justify-content: center; align-items: center; gap: 9px; margin-top: 22px; padding: 15px 18px; border-radius: 10px; background: #faf7f6; }
.free-benefits svg { flex: none; width: 20px; height: 20px; color: #c96d59; }
.free-benefits p { margin: 0; color: #695b55; font-size: 12px; line-height: 1.6; }
.credit-action-note { margin: 10px 0 0; text-align: center; color: #8d7d76; font-size: 11px; }
.membership-signin { padding: 32px; border: 1px solid #e6dfde; border-radius: 20px; text-align: center; }
.membership-signin > svg { width: 38px; height: 38px; color: #ed7058; }
.membership-signin h2 { margin: 15px 0 5px; font-size: 23px; font-weight: 650; }
.membership-signin p { color: #7d6c65; font-size: 14px; }
.membership-signin .pay-button { max-width: 270px; margin: 20px auto 0; }
.credit-purchase { margin-top: 28px; }
.recharge-body { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 22px; align-items: start; }
.main-column { display: grid; gap: 20px; min-width: 0; }
.section, .summary { background: #fff; border: 1px solid #e9e1de; border-radius: 16px; padding: 24px; min-width: 0; }
.section-head { display: flex; justify-content: space-between; align-items: center; gap: 16px; margin-bottom: 20px; }
.section-head h2 { font-size: 18px; font-weight: 650; margin: 0; }
.section-head p { color: #8a7972; font-size: 12px; margin: 7px 0 0; }
.notice { background: #fff5ee; border: 1px solid #f2d6c6; border-radius: 10px; color: #8c5b45; font-size: 12px; line-height: 1.8; padding: 11px 14px; margin: 0 0 16px; }
.plans { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.plans-four { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.plan { display: flex; flex-direction: column; position: relative; min-width: 0; text-align: left; min-height: 170px; padding: 18px; border: 1px solid #e8ddda; border-radius: 12px; background: #fff; color: inherit; cursor: pointer; }
.plan.selected { border-color: #ec755d; background: #fff5ef; box-shadow: inset 0 0 0 1px #ec755d; }
.plan-name { margin-bottom: 13px; color: #8b7468; font-size: 12px; font-weight: 650; }
.plan strong { font-size: 25px; line-height: 1.4; }
.plan strong small { font-size: 12px; font-weight: 500; }
.plan-price { margin-top: 10px; font-size: 17px; font-weight: 700; font-variant-numeric: tabular-nums; }
.plan-info { margin-top: 7px; padding-right: 15px; color: #8d7f77; font-size: 11px; }
.badge { position: absolute; right: 10px; top: -10px; padding: 3px 8px; border-radius: 6px; background: #e86850; color: #fff; font-size: 10px; }
.radio { position: absolute; right: 15px; bottom: 16px; width: 15px; height: 15px; border: 1px solid #d7c9bf; border-radius: 50%; }
.selected .radio { border: 5px solid #e66b52; }
.method { display: flex; align-items: center; gap: 12px; padding: 13px 10px; border: 0; border-bottom: 1px solid #f1eae7; width: 100%; text-align: left; color: inherit; background: transparent; cursor: pointer; border-radius: 9px; }
.method.selected { background: #fff5ef; }
.method-logo { flex: none; width: 36px; height: 36px; border-radius: 10px; display: grid; place-items: center; font-size: 19px; font-weight: 800; }
.paypal { color: #1556a2; background: #e9f2fb; }
.card { color: #b65c48; background: #fff0e9; }
.wechat { color: #23894b; background: #e9f8ef; }
.method > div { display: grid; gap: 4px; flex: 1; min-width: 0; }
.method strong { font-size: 13px; }
.method small { color: #8c7e76; font-size: 11px; line-height: 1.6; }
.method-status { font-size: 10px; color: #8f7768; }
.muted { opacity: .7; }
.summary { position: sticky; top: 100px; }
.summary h2 { font-size: 20px; font-weight: 650; margin: 0 0 20px; }
.summary-line { display: flex; justify-content: space-between; gap: 10px; padding: 10px 0; color: #84736a; font-size: 12px; }
.summary-line strong { color: #3f332c; text-align: right; overflow-wrap: anywhere; }
.summary-total { display: flex; justify-content: space-between; flex-wrap: wrap; align-items: baseline; gap: 8px; border-top: 1px solid #eee2dc; margin-top: 14px; padding-top: 18px; font-size: 13px; }
.summary-total strong { color: #e75841; font-size: 27px; }
.explain { font-size: 12px; color: #8d7b70; line-height: 1.8; }
.pay-button, .resolve-payment { display: block; width: 100%; text-align: center; border: 0; border-radius: 24px; background: #ef5747; color: #fff; font-weight: 700; padding: 13px 16px; margin: 20px 0 10px; text-decoration: none; cursor: pointer; }
.pay-button:disabled, .resolve-payment:disabled { background: #d8ccc6; color: #675950; cursor: not-allowed; }
.warning { font-size: 12px; color: #a34d34; }
.warning a { color: #bf4b37; }
.recharge-footer { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 15px; max-width: none; margin-top: 22px; padding: 18px 2px 0; border-top: 1px solid #eee6e3; }
.recharge-footer p { max-width: 540px; margin: 0; color: #95817a; font-size: 11px; line-height: 1.7; }
.recharge-footer nav { display: flex; flex-wrap: wrap; gap: 18px; font-size: 11px; color: #79645c; }
.recharge-footer a:hover { color: #c54a37; text-decoration: underline; }
.recharge button:focus-visible, .recharge a:focus-visible { outline: 3px solid #ed9c84; outline-offset: 4px; }
@media (max-width: 1000px) {
  .recharge { padding: 20px; }
  .recharge-account { column-gap: 18px; }
  .account-credits { padding-left: 18px; }
  .recharge-shortcuts { gap: 8px; }
  .recharge-shortcuts button, .recharge-shortcuts a { padding-inline: 12px; }
  .recharge-body { grid-template-columns: minmax(0, 1fr) 260px; gap: 15px; }
  .section, .summary { padding: 20px; }
}
@media (max-width: 800px) {
  .recharge-account { column-gap: 14px; }
  .recharge-shortcuts { flex-basis: 100%; margin: 0; justify-content: flex-end; }
  .recharge-body { grid-template-columns: 1fr; }
  .summary { position: static; }
  .section-head { align-items: start; flex-wrap: wrap; }
  .plans { grid-template-columns: 1fr; }
  .plan { min-height: 0; display: grid; grid-template-columns: 1fr auto; gap: 5px 10px; }
  .plan-name { margin: 0; }
  .plan strong { grid-row: 2; }
  .plan-price { margin: 0; grid-column: 2; grid-row: 2; }
  .plan-info { grid-column: 1/-1; }
  .credit-usage ul { grid-template-columns: 1fr; }
  .credit-usage li:first-child { grid-column: auto; }
}
@media (max-width: 600px) {
  .recharge { margin: 12px 0 30px; padding: 14px; border-radius: 18px; }
  .recharge-account { padding: 18px 0; }
  .creator-identity { gap: 9px; }
  .creator-avatar { width: 36px; height: 36px; font-size: 13px; }
  .creator-name { flex-direction: column; align-items: flex-start; gap: 3px; }
  .creator-name > strong { max-width: 120px; font-size: 13px; }
  .membership-badge { font-size: 10px; padding: 1px 6px; }
  .account-credits { margin-left: auto; flex-direction: column; gap: 4px; border: 0; padding: 0; font-size: 11px; }
  .account-credits strong { font-size: 23px; }
  .recharge-shortcuts { justify-content: stretch; }
  .recharge-shortcuts button, .recharge-shortcuts a { flex: 1; padding: 7px 10px; font-size: 11px; }
  .recharge-heading { padding-top: 25px; }
  .recharge-heading h1 { font-size: 24px; }
  .recharge-heading > p { font-size: 12px; }
  .recharge-tabs { display: flex; }
  .recharge-tabs button { min-width: 0; flex: 1; padding-inline: 20px; }
  .free-benefits { align-items: flex-start; padding: 13px; }
  .free-benefits p { font-size: 11px; }
  .credit-action-note { font-size: 10px; line-height: 1.7; }
  .membership-signin { padding: 25px 18px; }
  .membership-signin h2 { font-size: 20px; }
  .recharge-footer { padding-top: 15px; }
  .recharge-footer nav { gap: 15px; }
}
</style>
