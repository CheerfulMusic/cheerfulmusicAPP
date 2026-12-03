<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import MonthlyMembership from './MonthlyMembership.vue'
import { locale } from '../../../shared/i18n'
import { ApiError, currentCreatorId, ensureCreator, requestJson } from '../../../shared/http/api-client'
import { accountState, refreshAccountState } from '../../../shared/identity/account-state'
import { announceCreditsChanged } from '../../../shared/identity/credit-balance'
import { logtoState, refreshLogtoState } from '../../../shared/identity/logto-state'
import { readPendingOrders, savePendingOrders } from '../model/payment-orders'
import { preparePaypalCheckout, type PaypalCheckout, type PaypalSdkConfig } from '../api/paypal-sdk'
import { isPendingOrder, orderAmount, trustedCheckoutUrl, type Order, type OrderStatus } from '../model/order-history'
import { paymentCurrencySymbol, preferredCurrency, selectableCreditPack, stripeMethods, stripeOrderRequest, type CreditPack, type PaymentCatalog, type PaymentCurrency, type StripeCatalog } from '../model/stripe-payment-methods'
import { applePayGuidance, currentPaymentEnvironment, customMemberPack, exceedsCustomPaymentLimit, readRechargePreference, recommendedPayment, saveRechargePreference, type PaymentChoice } from '../model/recharge-experience'

const props = defineProps<{ embedded?: boolean }>()
const emit = defineEmits<{ login: []; orders: [] }>()

const en = computed(() => locale.value === 'en')
const signedIn = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const currency = ref<PaymentCurrency>('USD'), selected = ref(300), busy = ref(false), error = ref(''), paymentChoice = ref<PaymentChoice>('paypal')
const loading = ref(true), paypalAvailable = ref(false), paypalCatalog = ref<CreditPack[]>([]), stripeCatalog = ref<StripeCatalog>({ enabled:false, packages:[] }), blocked = ref(false), balance = ref<number|null>(null), musicCost = ref<number|null>(null)
const paypalQuote = ref<PaymentCatalog>()
const perAudioDownload = ref(false)
const lyricsRewriteCost = ref<number|null>(null), descriptionRewriteCost = ref<number|null>(null), downloadCost = ref<number|null>(null)
const sdk = shallowRef<PaypalCheckout|null>(null)
const paypalPreparing = ref(false)
let paypalSdkOwner = '', paypalAttemptOwner = '', paypalAttempt = 0
const environment = ref(currentPaymentEnvironment())
const loadedOwner = ref(''), recoveryMessage = ref('')
const pendingStripeOrders = ref<Order[]>([])
let initializedOwner = '', manualMethod = false
let refreshRun = 0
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
const amountInput = ref('1.00')
const customPackMode = computed(() => selectedQuote.value?.memberPacks === true
  && selectedQuote.value.customPackV1?.minCents === 100 && selectedQuote.value.customPackV1.centsPerCredit === 13)
const displayPackQuote = computed(() => [selectedQuote.value, stripeCatalog.value, paypalQuote.value]
  .find(quote => quote?.memberPacks && quote.packages.some(isMemberOffer)))
const packSchemaUnavailable = computed(() => (selectedQuote.value?.memberPacks ? selectedQuote.value : displayPackQuote.value)?.memberPackSchemaReady === false)
const topupPeriod = computed(() => selectedQuote.value?.topupPeriod)
const needsMembership = computed(() => selectedQuote.value?.memberPacks === true && !packSchemaUnavailable.value && !topupPeriod.value)
const periodDate = computed(() => topupPeriod.value ? new Date(topupPeriod.value.endsAt).toLocaleString(en.value ? 'en-US' : 'zh-CN', {dateStyle:'medium',timeStyle:'long'}) : '')
const available = computed(() => {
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
  if (id === 'wechat_pay') return en.value ? 'Scan or authorize in WeChat. The displayed currency is the order currency.' : '在微信扫码或授权付款，以下价格为实际订单币种报价。'
  return en.value ? 'Pay with a credit or debit card' : '使用信用卡或借记卡付款'
}
function availabilityMessage(reason?: string) {
  if (reason === 'METHOD_DISABLED') return en.value ? 'This payment method is awaiting activation.' : '此支付方式待开通，当前可查看报价。'
  if (reason === 'ACCOUNT_COUNTRY_UNSUPPORTED') return en.value ? 'This payment method is not supported for the merchant account location.' : '当前商户账户地区暂不支持此支付方式。'
  if (reason === 'METHOD_METADATA_UNAVAILABLE') return en.value ? 'This payment method has not been confirmed available.' : '服务端尚未确认此支付方式可用。'
  return en.value ? 'Payments are not open yet. Server prices are shown for reference.' : '支付暂未开通，以下显示服务端报价。'
}
async function refreshMembershipBalance() {
  announceCreditsChanged()
  if (memberPackMode.value) { await refresh(); return }
  try {
    const credits = await requestJson<{ enabled: boolean; balance: number }>('app/credits')
    if (credits.enabled) balance.value = credits.balance
  } catch { balance.value = null }
}
function applyInitialSelection(owner: string) {
  if (initializedOwner === owner) return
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
async function refresh() {
  const run=++refreshRun
  loading.value=true; error.value=''; blocked.value=false
  pendingStripeOrders.value=[]; balance.value=null
  musicCost.value=null; lyricsRewriteCost.value=null; descriptionRewriteCost.value=null; downloadCost.value=null
  try {
    await ensureCreator(); await Promise.all([refreshAccountState().catch(() => undefined), refreshLogtoState().catch(() => undefined)])
    const owner = currentCreatorId()
    const [p,s,b] = await Promise.allSettled([
      requestJson<PaymentCatalog>('app/paypal/catalog'),requestJson<StripeCatalog>('app/stripe/catalog'),requestJson<{enabled:boolean;balance:number;musicCost:number;lyricsCost?:number;rewriteCost?:number;downloadCost?:number;perAudioDownload?:boolean}>('app/credits')
    ])
    if(run!==refreshRun) return
    assertOwner(owner)
    if (loadedOwner.value!==owner) sdk.value=null
    loadedOwner.value=owner!
    paypalQuote.value=p.status==='fulfilled'?p.value:undefined
    paypalAvailable.value=p.status==='fulfilled'&&p.value.enabled
    paypalCatalog.value=p.status==='fulfilled'?p.value.packages.filter(pack=>pack.currency==='USD'):[]
    stripeCatalog.value=s.status==='fulfilled'?s.value:{enabled:false,packages:[]}
    quoteNow.value=Date.now()
    applyInitialSelection(owner!)
    if(!paypalAvailable.value && paymentChoice.value==='paypal' && !manualMethod) {
      const first = methods.value.find(method => method.enabled) ?? methods.value.find(method => method.id==='card')
      if(first)selectPayment(first.id, false)
    }
    updateSelectedTier()
    if(b.status==='fulfilled') {
      musicCost.value=validCost(b.value.musicCost)
      lyricsRewriteCost.value=validCost(b.value.lyricsCost)
      descriptionRewriteCost.value=validCost(b.value.rewriteCost)
      downloadCost.value=validCost(b.value.downloadCost)
      perAudioDownload.value=b.value.perAudioDownload === true
      if(b.value.enabled) balance.value=b.value.balance
    }
    if(signedIn.value && (memberPackMode.value||paypalAvailable.value||methods.value.some(method => method.enabled))) {
      const endpoints=['app/paypal/orders','app/stripe/orders','app/payments/orders']
      const histories=await Promise.allSettled(endpoints.map(url=>requestJson<{orders:(Omit<Order,'provider'> & {legacyReadOnly?:boolean})[]}>(url)))
      if(run!==refreshRun) return
      assertOwner(owner)
      let hasUnresolved=false, stripePaid=false
      const unresolvedStripe: Order[] = []
      for(let i=0;i<histories.length;i++) {
        const history=histories[i]
        if(history.status==='rejected'){hasUnresolved=true;continue}
        for(const order of history.value.orders.filter(order=>isPendingOrder(order.status as OrderStatus))) {
          // Only an explicit server-side old-channel isolation decision releases this block.
          // A new Stripe order still needs its own authoritative status, regardless of other channels.
          if(endpoints[i]!=='app/stripe/orders' && order.legacyReadOnly===true)continue
          if(endpoints[i]==='app/stripe/orders') {
            try {
              const current=await requestJson<Omit<Order,'provider'>>(`app/stripe/orders/${encodeURIComponent(order.orderId)}`)
              if(run!==refreshRun) return
              assertOwner(owner)
              if(current.orderId!==order.orderId) throw new Error('Payment order changed')
              if(current.status==='PAID') stripePaid=true
              else if(isPendingOrder(current.status)) { hasUnresolved=true; unresolvedStripe.push({...order,...current,provider:'stripe'}) }
            } catch { hasUnresolved=true; unresolvedStripe.push({...order,status:'UNKNOWN',provider:'stripe'}) }
          } else hasUnresolved=true
        }
      }
      assertOwner(owner)
      pendingStripeOrders.value=unresolvedStripe
      blocked.value=hasUnresolved
      if(stripePaid){announceCreditsChanged();try{const fresh=await requestJson<{enabled:boolean;balance:number}>('app/credits');if(run!==refreshRun)return;assertOwner(owner);if(fresh.enabled)balance.value=fresh.balance}catch{assertOwner(owner)}}
    }
  } catch { if(run===refreshRun){blocked.value=true; pendingStripeOrders.value=[]; balance.value=null} }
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
              blocked.value=true
              error.value=failure instanceof ApiError && failure.code==='PAYPAL_AMOUNT_LIMIT'
                ? (en.value?'PayPal declined this amount. Check or close this order in your account before changing the amount or payment method.':'PayPal 拒绝了本次金额。请先到账号页核对或关闭原订单，再调整金额或更换支付方式。')
                : (en.value?'Payment is being checked. Visit your account before trying again.':'付款正在核对，请前往账号页查看，避免重复支付。')
            }
          },
          onCancel: async id => {
            try { assertOwner(owner); await requestJson(`app/paypal/orders/${encodeURIComponent(id)}/close`,'POST',undefined,30000); assertOwner(owner); await refresh() }
            catch { blocked.value=true; error.value=en.value?'The order needs checking. Visit your account before trying again.':'订单仍待核对，请先前往账号页查看。' }
          },
          onError: () => { blocked.value=true; error.value=en.value?'The payment status needs checking. Visit your account.':'支付状态需要核对，请前往账号页查看。' },
    })
    if(attempt===paypalAttempt && currentCreatorId()===owner) { sdk.value=checkout; paypalSdkOwner=owner }
  } catch { if(attempt===paypalAttempt) sdk.value=null }
  finally { if(attempt===paypalAttempt) paypalPreparing.value=false }
}
watch(paymentChoice, choice => { if(choice==='paypal' && !loading.value) void prepareSelectedPaypal() })
async function recoverOrder(order: Order, action: 'resume' | 'cancel' | 'check') {
  if (busy.value || loading.value) return
  const owner=currentCreatorId()
  if (!owner || owner!==loadedOwner.value) { blocked.value=true; pendingStripeOrders.value=[]; balance.value=null; error.value=en.value?'Your account changed. Refresh order status to continue.':'账号已变更，请刷新订单状态后继续。'; return }
  busy.value=true; error.value=''; recoveryMessage.value=''
  try {
    const path=`app/stripe/orders/${encodeURIComponent(order.orderId)}`
    const result=await requestJson<{orderId:string;status?:OrderStatus;checkoutUrl?:string}>(action==='check'?path:`${path}/${action}`,action==='check'?'GET':'POST',undefined,30000)
    assertOwner(owner)
    if (result.orderId!==order.orderId) throw new Error('Payment order changed')
    const terminal=result.status==='PAID' || result.status==='CANCELLED' || result.status==='FAILED'
    if (action==='resume' && result.checkoutUrl && !terminal) {
      const url=trustedCheckoutUrl(result.checkoutUrl,'stripe')
      rememberOrder(owner,order.orderId,'stripe')
      window.location.assign(url)
      return
    }
    if (action==='resume' && result.status && isPendingOrder(result.status)) {
      recoveryMessage.value=en.value?'We are still checking the original order. Please do not pay again.':'原订单仍在核对中，请勿重复付款。'
      return
    }
    if (terminal) {
      rememberOrder(owner,order.orderId,'stripe',true)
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
        : (en.value?'Order status refreshed.':'订单状态已刷新。')
  } catch { blocked.value=true; error.value=en.value?'The order still needs checking. Refresh its status before paying again.':'订单仍需核对，请刷新状态后再继续付款。' }
  finally { busy.value=false }
}
async function checkout() {
  if(loading.value || busy.value || (provider.value==='paypal' && paypalPreparing.value) || !available.value || !purchase.value || blocked.value || !signedIn.value) return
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
      error.value=en.value?'Membership and orders refreshed. Review the current period before checking out again.':'已刷新会员周期和订单。请核对当前到期时间及待支付订单后再购买。'
    } else {
      blocked.value=true
      error.value=en.value?'We could not confirm the order. Check your account before trying again.':'订单状态暂时无法确认，请先到账号页核对，避免重复付款。'
    }
  }
  finally { busy.value=false }
}
function restoredPage(event: PageTransitionEvent) { if(event.persisted && !busy.value && !loading.value) void refresh() }
onMounted(() => { quoteTimer=setInterval(() => {quoteNow.value=Date.now()},1000); window.addEventListener('pageshow',restoredPage); void refresh() })
onUnmounted(() => { ++refreshRun; ++paypalAttempt; if(quoteTimer !== undefined)clearInterval(quoteTimer); window.removeEventListener('pageshow',restoredPage) })
</script>
<template>
  <div class="recharge">
    <div class="recharge-intro">
      <div><p class="eyebrow">{{ en ? 'CREDITS FOR YOUR CREATIVITY' : '为每一个灵感，留一首歌' }}</p><h1>{{ memberPackMode ? (en ? 'Member credit packs' : '会员增量包') : (en ? 'Recharge credits' : '充值创作积分') }}</h1><p v-if="customPackMode">{{ en ? 'Add credits for the rest of your current paid subscription period.' : '按需加购本期付费订阅内可用的创作积分。' }}</p><p v-else>{{ en ? 'Choose a credit pack and turn your stories into songs.' : '选择适合你的积分套餐，让每个故事都有自己的旋律。' }}</p></div>
      <div class="balance"><span>{{ en ? 'Available credits' : '当前可用积分' }}</span><strong>{{ balance === null ? '—' : balance }}</strong><small v-if="musicCost !== null">{{ en ? `${musicCost} credits per song generation` : `每次生成歌曲消耗 ${musicCost} 积分` }}</small></div>
    </div>
    <MonthlyMembership v-if="signedIn" :key="currentCreatorId() ?? undefined" @paid="refreshMembershipBalance" />
    <p v-if="memberPackMode" class="notice" data-testid="member-pack-period">
      <template v-if="packSchemaUnavailable">{{ en ? 'Member pack purchases are temporarily unavailable. Prices are shown below.' : '增量包暂未开放购买，可先查看下方价格。' }}</template>
      <template v-else-if="!selectedQuote?.memberPacks">{{ en ? 'The quote for this payment method is unavailable. You can still view pack prices.' : '当前支付方式的报价暂不可用，可先查看下方套餐价格。' }}</template>
      <template v-else-if="topupPeriod">
        {{ en ? `Credits expire on ${periodDate} with your current paid period. Unused credits do not roll over. This is a one-time purchase.` : `增量包仅在本期有效，未使用积分将于 ${periodDate} 清零。增量包为单次付款，不会自动续购。` }}
        <span v-if="quoteNow >= Date.parse(topupPeriod.salesUntil)">{{ en ? 'This checkout window has closed. Refresh after renewal.' : '此支付方式的本期购买时间已结束，续订后可刷新加购。' }}</span>
      </template>
      <template v-else>{{ en ? 'You can buy extra credits during a paid subscription period. Gift and trial access do not include top-ups.' : '仅有效月会员的付费周期可加购积分。赠送或试用会员可在开通付费订阅后加购。' }}</template>
    </p>
    <div class="recharge-body">
      <div class="main-column">
        <section class="section methods">
          <div class="section-head"><div><span class="step">01</span><h2>{{ en?'Payment method':'支付方式' }}</h2><p>{{ en?'Choose a method to view its available currencies and prices.':'先选择支付方式，查看对应币种与报价。' }}</p></div></div>
          <button v-for="method in paymentOptions" :key="method.id" type="button" class="method" :data-method="method.id" :class="{selected:paymentChoice===method.id,muted:!method.enabled}" :aria-pressed="paymentChoice===method.id" :disabled="busy" @click="selectPayment(method.id)">
            <span class="method-logo" :class="method.id==='paypal'?'paypal':method.id==='wechat_pay'?'wechat':method.id==='apple_pay'?'apple':'card'">{{ method.id==='paypal'?'P':method.id==='wechat_pay'?'●':method.id==='apple_pay'?'Pay':'▤' }}</span>
            <div><strong>{{ methodName(method.id) }}</strong><small>{{ methodDescription(method.id) }}</small></div><span class="method-status"><span v-if="recommendation===method.id" class="recommendation" data-testid="payment-recommendation">{{ en?'Recommended':'推荐' }}</span>{{ method.enabled?(en?'Available':'可用'):(en?'Not available yet':'暂未开通') }}</span>
          </button>
        </section>
        <section class="section">
          <div class="section-head">
            <div><span class="step">02</span><h2>{{ customPackMode ? (en ? 'Choose an amount' : '选择充值金额') : (en ? 'Choose a credit pack' : '选择积分套餐') }}</h2><p v-if="!customPackMode">{{ en ? 'The order amount comes from the server. No currency conversion is applied here.' : '套餐按服务端固定报价下单，此处不自动换汇。' }}</p></div>
            <div class="currency-switch" :aria-label="en?'Payment currency':'支付币种'">
              <button v-for="option in currencyOptions" :key="option.currency" type="button" :data-currency="option.currency" :aria-pressed="currency===option.currency" :disabled="busy||!option.enabled" @click="selectCurrency(option.currency)">{{ option.currency }} {{ paymentCurrencySymbol(option.currency) }}</button>
            </div>
          </div>
          <p v-if="paymentChoice==='wechat_pay' && currencyOptions.some(option=>option.currency==='USD'&&!option.enabled)" class="currency-note" data-testid="wechat-usd-unavailable">{{ memberPackMode ? (en?'WeChat Pay cannot process these USD packs for this merchant. Choose another available method.':'当前商户不支持微信美元付款，请选择其他已开放的方式。') : (en?'WeChat Pay in USD is not supported for this merchant account. Choose an available CNY or GBP quote instead.':'当前商户账户不支持微信美元付款，可选择已开放的人民币或英镑报价；美元套餐仍可使用银行卡或 Apple Pay。') }}</p>
          <div v-if="!available" class="notice">{{ loading ? (en?'Checking payment availability…':'正在检查支付状态…') : availabilityMessage(currentMethod?.reason) }}</div>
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
            <label for="member-pack-usd">{{ en ? 'Top-up amount (USD)' : '充值金额（美元）' }}</label>
            <input id="member-pack-usd" v-model="amountInput" type="text" inputmode="decimal" :disabled="busy" aria-describedby="member-pack-hint" />
            <p id="member-pack-hint">{{ en ? 'Minimum top-up: $1.00. Credits are calculated automatically. Amounts below one whole credit accumulate within this subscription period and expire with it.' : '最低充值 1 美元，到账积分自动计算。不足 1 积分的金额将在本订阅周期内累计，到期清零。' }}</p>
            <p v-if="purchase && customQuote" aria-live="polite">{{ en
              ? `Estimated credits: ${purchase.credits}`
              : `预计到账 ${purchase.credits} 积分` }}</p>
            <p v-else-if="exceedsPaymentLimit" role="status">{{ en ? 'This amount exceeds the limit for this payment method. Choose another method or lower the amount.' : '金额超过当前支付方式的单笔限额，请更换支付方式或调整金额。' }}</p>
            <p v-else-if="/^\d{17,}/.test(amountInput.trim())" role="status">{{ en ? 'This amount cannot be processed. Enter a smaller amount.' : '此金额超出可处理范围，请调低金额。' }}</p>
            <p v-else role="status">{{ en ? 'Enter at least $1.00 with up to two decimal places.' : '请输入至少 1 美元的金额，最多保留两位小数。' }}</p>
          </div>
          <div v-else class="plans" :class="{ 'plans-four': miniAvailable || memberPackMode }">
            <button v-for="tier in tiers" :key="tier.credits" type="button" class="plan" :class="{selected:selected===tier.credits}" :aria-pressed="selected===tier.credits" :disabled="busy||!tier.real||!!acceptancePack" @click="selected=tier.credits">
              <span v-if="tier.credits === 300" class="badge">{{ en?'POPULAR':'热门选择' }}</span><span class="plan-name">{{ en ? tier.en : tier.zh }}</span><strong>{{ tier.credits }} <small>{{ en?'credits':'积分' }}</small></strong>
              <span class="plan-price">{{ tier.amount===null?'—':(memberPackMode?'$':symbol)+tier.amount.toFixed(2) }}</span><span v-if="tier.amount===null" class="quote-unavailable">{{ en?'No server quote':'暂无服务端报价' }}</span><span v-if="songCount(tier.credits) !== null" class="plan-info">{{ en?`About ${songCount(tier.credits)} song generations`:`约可生成 ${songCount(tier.credits)} 次歌曲` }}</span><span class="radio" aria-hidden="true"></span>
            </button>
          </div>
        </section>
      </div>
      <aside class="summary">
        <p class="explain"><RouterLink to="/legal/terms" target="_blank" rel="noopener">积分充值、使用与退款规则</RouterLink></p><p class="summary-label">{{ en?'ORDER SUMMARY':'订单概览' }}</p><h2>{{ en?'Your selection':'你的选择' }}</h2>
        <div class="summary-line"><span>{{ en?'Credit pack':'积分套餐' }}</span><strong>{{ purchase?.credits ?? '—' }} {{ en?'credits':'积分' }}</strong></div><div class="summary-line"><span>{{ en?'Payment method':'支付方式' }}</span><strong>{{ paymentChoice==='paypal'?'PayPal':methodName(paymentChoice) }}</strong></div><div class="summary-line"><span>{{ en?'Currency':'支付币种' }}</span><strong>{{ currency }}</strong></div>
        <div class="summary-total"><span>{{ en?'Total':'合计' }}</span><strong>{{ purchase ? symbol + purchase.amount : '—' }}</strong></div><p class="explain">{{ en?'Credits are added after payment is confirmed.':'付款确认后，积分将添加到你的账号。' }}</p>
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
        <button v-else type="button" class="pay-button" :disabled="!available || !purchase || loading || busy || blocked || provider==='paypal'&&paypalPreparing" @click="checkout">{{ busy||loading?(en?'Checking payment…':'正在核对支付…'):provider==='paypal'&&paypalPreparing?(en?'Preparing PayPal…':'正在准备 PayPal…'):!available?(needsMembership?(en?'Active membership required':'需有效会员'):(en?'Payment coming soon':'支付暂未开通')):paymentChoice==='paypal'?(en?'Continue with PayPal':'使用 PayPal 支付'):paymentChoice==='apple_pay'?(en?'Continue to Apple Pay checkout':'前往 Apple Pay 收银台'):paymentChoice==='wechat_pay'?(en?'Continue with WeChat Pay':'使用微信支付'):(en?'Pay by card':'使用银行卡支付') }}</button>
        <p v-if="blocked" class="warning">{{ en?'An order needs checking. Resolve it before purchasing again.':'有订单需要核对，处理完成后可继续付款。' }} <button type="button" class="refresh-payment" :disabled="busy||loading" @click="refresh">{{ en?'Refresh order status':'刷新订单状态' }}</button> <button v-if="props.embedded" type="button" class="order-entry" @click="emit('orders')">{{ en?'View pending orders':'查看待处理订单' }}</button><RouterLink v-else class="order-entry" to="/account/orders">{{ en?'View pending orders':'查看待处理订单' }}</RouterLink></p>
        <p v-if="error" class="warning" role="alert">{{ error }}</p>
      </aside>
    </div>
    <div class="footnote">{{ en?'Find recharge records and check payment status.':'查看充值记录和付款状态。' }} <button v-if="props.embedded" type="button" @click="emit('orders')">{{ en?'View my orders':'查看我的订单' }}</button><RouterLink v-else to="/account/orders">{{ en?'View my orders':'查看我的订单' }}</RouterLink></div>
  </div>
</template>
<style scoped>
.custom-pack{display:grid;gap:.55rem}.custom-pack label{font-weight:650}.custom-pack input{max-width:18rem;border:1px solid #b7b0a8;border-radius:.6rem;padding:.65rem .8rem;font:inherit}.custom-pack p{margin:0;font-size:.9rem}
.method-status{display:grid;justify-items:end;gap:5px;max-width:94px}.recommendation{color:#ad4b36;background:#fff0e7;padding:3px 7px;border-radius:6px;font-weight:700}.apple-guidance,.pending-payments{padding:15px;margin:16px 0;border:1px solid #f0d7c8;border-radius:12px;background:#fff8f2}.apple-guidance h3,.pending-payments h3{font-size:14px;margin:0 0 8px}.apple-guidance p,.pending-payments p{font-size:12px;line-height:1.7;margin:7px 0;color:#786354}.apple-region{font-weight:600}.payment-alternatives,.pending-actions{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}.payment-alternatives button,.pending-actions button,.check-payment,.refresh-payment{border:1px solid #dbc4b5;border-radius:8px;background:#fff;padding:10px 12px;min-height:44px;color:#74513d;cursor:pointer;font-size:12px}.pending-actions button:first-child{background:#f2634d;color:white;border-color:#f2634d}.pending-payment{display:grid;gap:6px;padding:12px 0;border-top:1px solid #eddfd5;font-size:13px}.pending-amount{font-variant-numeric:tabular-nums;color:#74513d}.recovery-message{color:#327454;font-size:12px;line-height:1.7}.payment-alternatives button:disabled,.pending-actions button:disabled,.check-payment:disabled,.refresh-payment:disabled{opacity:.55;cursor:not-allowed}.refresh-payment{margin-top:10px}
.currency-switch{display:flex;gap:4px;padding:4px;border-radius:20px;background:#f8f3f0}.currency-switch button{border:0;background:transparent;border-radius:16px;padding:7px 11px;cursor:pointer;color:#897c73}.currency-switch button[aria-pressed=true]{background:#fff;color:#d8755c}.currency-switch button:disabled{opacity:.45;cursor:not-allowed}.currency-note{font-size:12px;line-height:1.7;color:#897c73}.apple{background:#f0eeed;color:#292420}.plan:disabled{cursor:not-allowed}.method{border:0}.plan-price{font-variant-numeric:tabular-nums}
.order-entry{display:inline-flex;align-items:center;min-height:44px;padding:10px 16px;margin-top:10px;background:#f2634d;border-radius:10px;color:white!important;font-weight:700;text-decoration:none}
.credit-usage{margin-bottom:22px;padding:17px 20px;border:1px solid #f4dfd5;border-radius:14px;background:#fff9f5}.credit-usage h3{margin:0 0 11px;font-size:15px;color:#594438}.credit-usage ul{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 22px;margin:0;padding-left:18px}.credit-usage li{font-size:12px;line-height:1.65;color:#78675d}.credit-usage li:first-child{grid-column:1/-1}

.recharge{max-width:1180px;margin:0 auto;padding:56px 24px 100px;color:#292420}.recharge-intro{display:flex;justify-content:space-between;gap:30px;align-items:end;margin-bottom:38px}.eyebrow,.summary-label{font-size:11px;letter-spacing:.16em;font-weight:700;color:#d8755c}.recharge h1{font-size:clamp(30px,4vw,44px);letter-spacing:-.04em;margin:10px 0}.recharge-intro p:not(.eyebrow),.section-head p{color:#887d76;font-size:14px}.balance{display:flex;align-items:baseline;gap:12px;flex-wrap:wrap;background:#fff;border:1px solid #efe5df;border-radius:18px;padding:17px 22px;min-width:235px}.balance span,.balance small{color:#897c73;font-size:12px}.balance strong{color:#f05a45;font-size:28px}.balance small{flex-basis:100%}.recharge-body{display:grid;grid-template-columns:minmax(0,1fr) 310px;gap:24px;align-items:start}.main-column{display:grid;gap:20px}.section,.summary{background:#fff;border:1px solid #f0e6df;border-radius:20px;padding:27px;box-shadow:0 14px 40px #8b59470a}.section-head{display:flex;justify-content:space-between;align-items:center;gap:16px;margin-bottom:24px}.section-head h2{display:inline;font-size:19px;margin:0}.section-head p{margin:9px 0 0}.step{font-size:12px;color:#ed8067;font-weight:700;margin-right:10px}.switch{display:flex;padding:4px;background:#f8f3f0;border-radius:99px}.switch button{border:0;background:none;padding:8px 13px;border-radius:99px;color:#8a7d75;font-size:12px;font-weight:700;cursor:pointer}.switch button[aria-pressed=true]{background:#fff;color:#f04e39;box-shadow:0 2px 10px #47352a14}.notice{background:#fff8f2;border-radius:10px;color:#a26f56;font-size:12px;padding:11px 14px;margin-bottom:16px}.plans{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px}.plans-four{grid-template-columns:repeat(2,minmax(0,1fr))}.plan{text-align:left;cursor:pointer;position:relative;min-height:185px;padding:20px;border:1px solid #efe5df;border-radius:15px;background:#fff;display:flex;flex-direction:column;color:inherit}.plan.selected{border:2px solid #f2634d;background:#fff8f5;padding:19px}.plan-name{font-size:12px;color:#a18e82;font-weight:700;margin-bottom:15px}.plan strong{font-size:25px}.plan strong small{font-size:12px;font-weight:500}.plan-price{font-size:17px;font-weight:700;margin-top:12px}.plan-info{color:#a29891;font-size:11px;margin-top:7px}.badge{position:absolute;right:10px;top:-10px;color:#fff;background:#f16b51;padding:4px 8px;border-radius:8px;font-size:10px}.radio{position:absolute;right:15px;bottom:16px;width:15px;height:15px;border:1px solid #d7c9bf;border-radius:50%}.selected .radio{border:5px solid #ef654e}.method{display:flex;align-items:center;gap:13px;padding:15px 0;border-top:1px solid #f4eeea;width:100%;text-align:left;color:inherit;background:transparent;cursor:pointer}.method:disabled{cursor:not-allowed}.method.selected{background:#fff8f5}.method-logo{width:37px;height:37px;border-radius:11px;display:grid;place-items:center;font-size:20px;font-weight:800}.paypal{color:#1556a2;background:#e9f2fb}.card{color:#e2674e;background:#fff0e9}.wechat{color:#2b9f5a;background:#e9f8ef}.method div{display:grid;gap:5px;flex:1}.method strong{font-size:13px}.method small{color:#a0958e;font-size:11px}.method-status{font-size:11px;color:#a19084}.muted{opacity:.72}.summary{position:sticky;top:100px}.summary h2{font-size:20px;margin:8px 0 24px}.summary-line{display:flex;justify-content:space-between;padding:10px 0;color:#8c8078;font-size:13px}.summary-line strong{color:#37302b}.summary-total{display:flex;justify-content:space-between;align-items:baseline;border-top:1px solid #f0e7e1;margin-top:17px;padding-top:20px;font-size:13px}.summary-total strong{font-size:27px;color:#f05b45}.explain,.footnote{font-size:12px;color:#a09288;line-height:1.8}.pay-button{display:block;width:100%;text-align:center;border:0;border-radius:12px;background:#f5533f;color:#fff;font-weight:700;padding:14px;margin:20px 0 10px;text-decoration:none;cursor:pointer}.pay-button:disabled{background:#e3d9d3;cursor:not-allowed}.warning{font-size:12px;color:#b65d43}.footnote{margin-top:28px;text-align:center}.footnote a,.warning a{color:#df604c}.recharge button:focus-visible,.recharge a:focus-visible{outline:3px solid #ffb4a3;outline-offset:3px}@media(max-width:800px){.recharge{padding:35px 16px 70px}.recharge-intro{align-items:start;flex-direction:column}.balance{width:100%}.recharge-body{grid-template-columns:1fr}.summary{position:static}.section,.summary{padding:21px}.section-head{align-items:start;flex-direction:column}.credit-usage ul{grid-template-columns:1fr}.credit-usage li:first-child{grid-column:auto}.plans{grid-template-columns:1fr}.plan{min-height:0;display:grid;grid-template-columns:1fr auto;gap:5px 10px}.plan-name{margin:0}.plan strong{grid-row:2}.plan-price{margin:0;grid-column:2;grid-row:2}.plan-info{grid-column:1/-1}.radio{right:15px;bottom:15px}}
</style>
