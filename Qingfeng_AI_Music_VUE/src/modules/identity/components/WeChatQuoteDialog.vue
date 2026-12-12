<script setup lang="ts">
import { computed, nextTick, ref, watch, onUnmounted } from 'vue'
import { locale } from '../../../shared/i18n'
import { currentCreatorId, requestJson } from '../../../shared/http/api-client'
import { trustedCheckoutUrl } from '../model/order-history'
import { platform } from '../../../platform'
import { supportsWeChatH5Browser, wechatH5MerchantOrigin, wechatH5PaymentUrl } from '../model/wechat-h5'

export interface WeChatSelection { kind: 'MONTH' | 'UPGRADE' | 'TOPUP'; plan?: string; packageId?: string; periodRef?: string }
interface Quote { quoteId: string; kind: string; usdMinor: number; cnyMinor: number; credits: number; exchangeRate: number; rateAt: string; expiresAt: string; startsAt?: string; endsAt?: string; mobileH5Available?: boolean; mobileH5Origin?: string; months?: number; giftConversion?: boolean }
export interface WeChatPayment { orderId: string; status?: import('../model/order-history').OrderStatus; checkoutUrl?: string; wechatQrData?: string; qrExpiresAt?: string; wechatH5Url?: string; mobileH5Origin?: string; amount?: number }
const emit = defineEmits<{ refresh: [] }>()
const en = computed(() => locale.value === 'en')
const dialog = ref<HTMLDialogElement>()
const opened = ref(false)
const quote = ref<Quote>()
const busy = ref(false)
const error = ref('')
const payment = ref<WeChatPayment>()
const qrImage = ref('')
const h5Url = ref('')
const h5Link = ref<HTMLAnchorElement>()
const mobileH5 = computed(() => quote.value?.mobileH5Available === true && supportsCashier(quote.value.mobileH5Origin))
const message = ref('')
let quoteOwner = ''
let run = 0
function supportsCashier(origin?: string) {
  return (origin === undefined || wechatH5MerchantOrigin(origin) === window.location.origin)
    && supportsWeChatH5Browser(platform.kind, navigator)
}
async function open(selection: WeChatSelection) {
  if (busy.value) return
  const attempt = ++run
  quoteOwner = currentCreatorId()
  if (!quoteOwner) return
  quote.value = undefined; payment.value = undefined; qrImage.value = ''; h5Url.value = ''; message.value = ''; error.value = ''; busy.value = true; opened.value = true
  await nextTick(); dialog.value?.showModal()
  try {
    const response = await requestJson<Quote>('app/wechat/quote', 'POST', selection, 30000)
    if (attempt !== run || quoteOwner !== currentCreatorId()) throw new Error('Account changed')
    if (!Number.isSafeInteger(response.cnyMinor) || response.cnyMinor <= 0 || !Number.isSafeInteger(response.usdMinor)
      || response.usdMinor <= 0 || !Number.isFinite(response.exchangeRate) || response.exchangeRate <= 0
      || !(Date.parse(response.expiresAt) > Date.now())) throw new Error('Invalid quote')
    quote.value = response
  } catch { error.value = en.value ? 'Unable to quote this purchase. Check your membership and pending orders, then try again.' : '暂时无法报价，请核对会员状态及待处理订单后重试。' }
  finally { busy.value = false }
}
async function pay() {
  if (!quote.value || busy.value) return
  if (quoteOwner !== currentCreatorId()) { quote.value = undefined; error.value = en.value ? 'Account changed. Reopen the quote.' : '账号已变更，请重新打开报价。'; return }
  const quoteId = quote.value.quoteId, owner = quoteOwner, attempt = run
  const useH5 = mobileH5.value
  busy.value = true
  try {
    const result = await requestJson<WeChatPayment>('app/wechat/checkout', 'POST',
      useH5 ? { quoteId, mobileH5: true } : { quoteId }, 30000)
    if (attempt !== run || !opened.value || owner !== currentCreatorId()) throw new Error('Account changed')
    if (result.wechatH5Url !== undefined && (!useH5 || result.orderId !== quoteId || result.checkoutUrl || result.wechatQrData))
      throw new Error('Payment order changed')
    if(result.status==='PAID') { dialog.value?.close();emit('refresh');return }
    if(result.orderId && !result.checkoutUrl) { await showPayment(result); return }
    if(!result.checkoutUrl)throw new Error('Checkout not ready')
    window.location.assign(trustedCheckoutUrl(result.checkoutUrl, 'stripe'))
  } catch {
    quote.value = undefined
    error.value = en.value ? 'Check the original order before paying again. An expired quote needs a new confirmation.' : '请先核对原订单，勿重复付款。报价过期需重新确认人民币金额。'
    emit('refresh')
  } finally { busy.value = false }
}
async function showPayment(result: WeChatPayment) {
  if (!currentCreatorId()) return
  const owner = currentCreatorId(), attempt = ++run
  if (!opened.value) {
    quote.value = undefined; quoteOwner = owner; opened.value = true
    await nextTick(); dialog.value?.showModal()
  }
  if (attempt !== run || quoteOwner !== owner || owner !== currentCreatorId() || !opened.value) return
  payment.value = result; qrImage.value = ''; h5Url.value = ''; error.value = ''; message.value = ''
  if (result.wechatH5Url !== undefined) {
    const url = wechatH5PaymentUrl(result.wechatH5Url)
    if (result.status !== 'PENDING' || !url || result.checkoutUrl || result.wechatQrData)
      throw new Error('Invalid WeChat payment action')
    if (supportsCashier(result.mobileH5Origin)) {
      h5Url.value = url
      await nextTick()
      if (attempt === run && owner === currentCreatorId() && opened.value) h5Link.value?.click()
    } else {
      const merchantOrigin = wechatH5MerchantOrigin(result.mobileH5Origin)
      message.value = merchantOrigin && merchantOrigin !== window.location.origin
        ? (en.value ? `Open this order on ${merchantOrigin} in your phone’s browser to continue paying.` : `请用手机浏览器在 ${merchantOrigin} 打开原订单，继续付款。`)
        : (en.value ? 'Open this order in your phone’s browser outside WeChat to continue paying.' : '请在微信外的手机浏览器打开原订单，继续付款。')
    }
  } else if (result.wechatQrData) {
    if (result.status !== 'PENDING' || result.wechatQrData.length > 2048 || !result.qrExpiresAt || Date.parse(result.qrExpiresAt) <= Date.now())
      throw new Error('Invalid or expired payment code')
    const { default: QRCode } = await import('qrcode')
    const image = await QRCode.toDataURL(result.wechatQrData, { width: 288, margin: 4, errorCorrectionLevel: 'M' })
    if (attempt !== run || owner !== currentCreatorId() || !opened.value) return
    qrImage.value = image
  } else message.value = en.value ? 'Payment is being checked. Do not pay again.' : '付款正在核对，请勿重复付款。'
}
function checkCashier(event: MouseEvent) {
  if (opened.value && h5Url.value && quoteOwner === currentCreatorId() && supportsCashier(payment.value?.mobileH5Origin)) return
  event.preventDefault()
  if (quoteOwner !== currentCreatorId()) {
    h5Url.value = ''
    error.value = en.value ? 'Account changed. Reopen this order.' : '账号已变更，请重新打开订单。'
  }
}

async function checkPayment() {
  if (!payment.value || busy.value) return
  if (quoteOwner !== currentCreatorId()) { qrImage.value = ''; h5Url.value = ''; error.value = en.value ? 'Account changed. Reopen this order.' : '账号已变更，请重新打开订单。'; return }
  busy.value = true; error.value = ''
  try {
    const result = await requestJson<WeChatPayment>(`app/stripe/orders/${encodeURIComponent(payment.value.orderId)}`)
    if (quoteOwner !== currentCreatorId() || result.orderId !== payment.value.orderId) throw new Error('Order changed')
    if (['PAID','CANCELLED','FAILED'].includes(result.status ?? '')) {
      qrImage.value = ''; h5Url.value = ''; payment.value = result; emit('refresh')
      message.value = result.status === 'PAID' ? (en.value ? 'Payment confirmed.' : '付款已确认。')
        : (en.value ? 'This payment is closed. Refresh before placing a new order.' : '该支付已关闭，请刷新状态后再下单。')
    } else if (payment.value.qrExpiresAt && Date.parse(payment.value.qrExpiresAt) <= Date.now()) {
      qrImage.value = ''; message.value = en.value ? 'The code expired. Check the original order before paying again.' : '二维码已过期，请先核对原订单，勿重复付款。'
    } else message.value = en.value ? 'Payment has not been confirmed yet. Do not pay again.' : '暂未确认付款，请勿重复付款。'
  } catch { error.value = en.value ? 'Unable to check payment. Retry on this order.' : '暂时无法核对，请在原订单重试。' }
  finally { busy.value = false }
}
function closed() {
  const pending = payment.value?.status === 'PENDING' && quoteOwner === currentCreatorId()
  opened.value = false
  qrImage.value = ''
  h5Url.value = ''
  payment.value = undefined
  ++run
  if (pending) emit('refresh')
}
watch(() => opened.value ? currentCreatorId() : '', owner => { if (opened.value && owner !== quoteOwner) { dialog.value?.close(); closed() } })
const expiryTimer = window.setInterval(() => {
  if (qrImage.value && payment.value?.qrExpiresAt && Date.parse(payment.value.qrExpiresAt) <= Date.now()) {
    qrImage.value = ''; message.value = en.value ? 'The code expired. Check the original order before paying again.' : '二维码已过期，请先核对原订单，勿重复付款。'
  }
}, 5000)
onUnmounted(() => { window.clearInterval(expiryTimer); ++run })
defineExpose({ open, showPayment })
</script>

<template>
  <dialog v-if="opened" ref="dialog" class="wechat-quote" :aria-label="en ? 'Confirm WeChat payment' : '确认微信付款'" @cancel.prevent="!busy && dialog?.close()" @close="closed">
    <h2>{{ en ? 'Pay with WeChat' : '微信支付' }}</h2>
    <p v-if="busy && !quote" role="status">{{ en ? 'Preparing your CNY quote…' : '正在获取人民币报价…' }}</p>
    <template v-if="quote">
      <p class="quote-usd">{{ en ? 'Catalog price' : '商品美元价格' }} <strong>US${{ (quote.usdMinor / 100).toFixed(2) }}</strong></p>
      <p class="quote-cny">{{ en ? 'You pay in CNY' : '微信实付人民币' }} <strong>¥{{ (quote.cnyMinor / 100).toFixed(2) }}</strong></p>
      <p>{{ quote.months === 3 ? (en ? 'Credits per month' : '每月积分') : (en ? 'Credits' : '获得积分') }}：{{ quote.credits }}</p>
      <p>1 USD = {{ quote.exchangeRate }} CNY · {{ new Date(quote.rateAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p><a href="https://www.exchangerate-api.com" target="_blank" rel="noopener noreferrer">Rates By Exchange Rate API</a> · {{ en ? 'Daily reference rate; rounded to CNY cents. No extra payment processing fee.' : '采用日参考汇率，人民币四舍五入至分，不另收支付渠道手续费。' }}</p>
      <p v-if="quote.giftConversion">{{ en ? 'Credits are granted after payment. Your current expiry date stays the same.' : '付款后发放全额积分，当前会员到期日不变。' }}</p>
      <p v-if="quote.kind === 'MONTH'">{{ en ? 'One-time payment. No automatic renewal or future debit authorization.' : '本次为一次性付款，不自动续费，也不会授权后续自动扣款。' }}</p>
      <p v-if="quote.startsAt">{{ en ? 'Starts on ' : '生效时间：' }}{{ new Date(quote.startsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p v-if="quote.endsAt">{{ en ? 'Expires on ' : '到期时间：' }}{{ new Date(quote.endsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p>{{ en ? 'Unused credits expire with their paid membership period and do not roll over. The CNY payment amount is fixed for this order.' : '积分仅限所属付费周期内使用，到期清零，不结转。本订单人民币付款金额固定。' }}</p>
      <small>{{ en ? 'Pay by ' : '订单付款截止：' }}{{ new Date(quote.expiresAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</small>
    </template>
    <figure v-if="qrImage" class="recharge-wechat-qr">
      <img :src="qrImage" width="288" height="288" :alt="en ? 'WeChat Pay QR code for this order' : '本订单的微信支付二维码'">
      <figcaption>{{ en ? 'Scan with WeChat to pay. No billing form is required. On the same phone, open this order on another screen and scan it.' : '请用微信扫一扫付款，无需填写银行卡或账单信息。同一手机操作时，可在另一块屏幕打开此订单后扫码。' }}</figcaption>
    </figure>
    <p v-if="payment" class="quote-order-id">{{ en ? 'Order' : '订单号' }}：{{ payment.orderId }}<span v-if="!quote && payment.amount"> · ¥{{ payment.amount.toFixed(2) }}</span></p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="quote-actions">
      <button type="button" :disabled="busy" @click="dialog?.close()">{{ en ? 'Close' : '关闭' }}</button>
      <a v-if="h5Url" ref="h5Link" class="quote-pay" :href="h5Url" referrerpolicy="origin" @click="checkCashier">{{ en ? 'Open WeChat Pay' : '打开微信付款' }}</a>
      <button v-if="payment" type="button" :class="{ 'quote-pay': !h5Url }" :disabled="busy" @click="checkPayment">{{ en ? 'Check payment' : '我已付款，核对结果' }}</button>
      <button v-else-if="quote" type="button" class="quote-pay" :disabled="busy" @click="pay">{{ mobileH5 ? (en ? 'Open WeChat to pay ' : '打开微信支付 ') : (en ? 'Pay ' : '微信支付 ') }}¥{{ (quote.cnyMinor / 100).toFixed(2) }}</button>
    </div>
  </dialog>
</template>

<style scoped>
.wechat-quote{width:min(520px,calc(100vw - 36px));border:1px solid #eadfdb;border-radius:22px;padding:28px;color:#2c2522;max-height:85vh;overflow:auto;box-sizing:border-box}
.wechat-quote::backdrop{background:#251d1866}.wechat-quote h2{margin-top:0}.wechat-quote p{line-height:1.65}.quote-usd,.quote-cny{display:flex;justify-content:space-between;align-items:center;gap:12px}.quote-cny strong{font-size:30px;color:#23894b}.wechat-quote a{color:#71625b}.wechat-quote small{color:#776b65}.quote-actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:12px;margin-top:24px}.quote-actions button,.quote-actions a{padding:11px 18px;border:1px solid #d9cdc6;border-radius:12px;background:white;cursor:pointer}.quote-actions a{text-decoration:none}.quote-actions .quote-pay{background:#23894b;border-color:#23894b;color:white}.quote-actions button:disabled{opacity:.55;cursor:wait}
.recharge-wechat-qr{margin:20px 0;text-align:center}.recharge-wechat-qr img{max-width:100%;height:auto}.recharge-wechat-qr figcaption{font-size:13px;line-height:1.7;color:#71625b}.quote-order-id{overflow-wrap:anywhere;font-size:12px}
</style>
