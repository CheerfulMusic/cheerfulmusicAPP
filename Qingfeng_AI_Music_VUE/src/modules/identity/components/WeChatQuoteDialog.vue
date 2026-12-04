<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { locale } from '../../../shared/i18n'
import { currentCreatorId, requestJson } from '../../../shared/http/api-client'
import { trustedCheckoutUrl } from '../model/order-history'

export interface WeChatSelection { kind: 'MONTH' | 'UPGRADE' | 'TOPUP'; plan?: string; packageId?: string; periodRef?: string }
interface Quote { quoteId: string; kind: string; usdMinor: number; cnyMinor: number; credits: number; exchangeRate: number; rateAt: string; expiresAt: string; startsAt?: string; endsAt?: string }
const emit = defineEmits<{ refresh: [] }>()
const en = computed(() => locale.value === 'en')
const dialog = ref<HTMLDialogElement>()
const opened = ref(false)
const quote = ref<Quote>()
const busy = ref(false)
const error = ref('')
let quoteOwner = ''
let run = 0
async function open(selection: WeChatSelection) {
  if (busy.value) return
  const attempt = ++run
  quoteOwner = currentCreatorId()
  if (!quoteOwner) return
  quote.value = undefined; error.value = ''; busy.value = true; opened.value = true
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
  busy.value = true
  try {
    const result = await requestJson<{checkoutUrl?: string; status?: string}>('app/wechat/checkout', 'POST', {quoteId: quote.value.quoteId}, 30000)
    if (quoteOwner !== currentCreatorId()) throw new Error('Account changed')
    if(result.status==='PAID') { dialog.value?.close();emit('refresh');return }
    if(!result.checkoutUrl)throw new Error('Checkout not ready')
    window.location.assign(trustedCheckoutUrl(result.checkoutUrl, 'stripe'))
  } catch {
    quote.value = undefined
    error.value = en.value ? 'Check the original order before paying again. An expired quote needs a new confirmation.' : '请先核对原订单，勿重复付款。报价过期需重新确认人民币金额。'
    emit('refresh')
  } finally { busy.value = false }
}
defineExpose({ open })
</script>

<template>
  <dialog v-if="opened" ref="dialog" class="wechat-quote" :aria-label="en ? 'Confirm WeChat payment' : '确认微信付款'" @cancel.prevent="!busy && dialog?.close()" @close="opened=false">
    <h2>{{ en ? 'Pay with WeChat' : '微信支付' }}</h2>
    <p v-if="busy && !quote" role="status">{{ en ? 'Preparing your CNY quote…' : '正在获取人民币报价…' }}</p>
    <template v-if="quote">
      <p class="quote-usd">{{ en ? 'Catalog price' : '商品美元价格' }} <strong>US${{ (quote.usdMinor / 100).toFixed(2) }}</strong></p>
      <p class="quote-cny">{{ en ? 'You pay in CNY' : '微信实付人民币' }} <strong>¥{{ (quote.cnyMinor / 100).toFixed(2) }}</strong></p>
      <p>{{ en ? 'Credits' : '获得积分' }}：{{ quote.credits }}</p>
      <p>1 USD = {{ quote.exchangeRate }} CNY · {{ new Date(quote.rateAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p><a href="https://www.exchangerate-api.com" target="_blank" rel="noopener noreferrer">Rates By Exchange Rate API</a> · {{ en ? 'Daily reference rate; rounded to CNY cents. No extra payment processing fee.' : '采用日参考汇率，人民币四舍五入至分，不另收支付渠道手续费。' }}</p>
      <p v-if="quote.kind === 'MONTH'">{{ en ? 'One month per purchase. No automatic renewal or future debit authorization.' : '本次购买一个月，不自动续费，也不会授权后续自动扣款。' }}</p>
      <p v-if="quote.startsAt">{{ en ? 'Starts on ' : '生效时间：' }}{{ new Date(quote.startsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p v-if="quote.endsAt">{{ en ? 'Expires on ' : '到期时间：' }}{{ new Date(quote.endsAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</p>
      <p>{{ en ? 'Unused credits expire with their paid membership period and do not roll over. The CNY payment amount is fixed for this order.' : '积分仅限所属付费周期内使用，到期清零，不结转。本订单人民币付款金额固定。' }}</p>
      <small>{{ en ? 'Pay by ' : '订单付款截止：' }}{{ new Date(quote.expiresAt).toLocaleString(en ? 'en-US' : 'zh-CN') }}</small>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="quote-actions">
      <button type="button" :disabled="busy" @click="dialog?.close()">{{ en ? 'Close' : '关闭' }}</button>
      <button v-if="quote" type="button" class="quote-pay" :disabled="busy" @click="pay">{{ en ? 'Pay ' : '微信支付 ' }}¥{{ (quote.cnyMinor / 100).toFixed(2) }}</button>
    </div>
  </dialog>
</template>

<style scoped>
.wechat-quote{width:min(520px,calc(100vw - 36px));border:1px solid #eadfdb;border-radius:22px;padding:28px;color:#2c2522;max-height:85vh;overflow:auto;box-sizing:border-box}
.wechat-quote::backdrop{background:#251d1866}.wechat-quote h2{margin-top:0}.wechat-quote p{line-height:1.65}.quote-usd,.quote-cny{display:flex;justify-content:space-between;align-items:center;gap:12px}.quote-cny strong{font-size:30px;color:#23894b}.wechat-quote a{color:#71625b}.wechat-quote small{color:#776b65}.quote-actions{display:flex;justify-content:flex-end;gap:12px;margin-top:24px}.quote-actions button{padding:11px 18px;border:1px solid #d9cdc6;border-radius:12px;background:white;cursor:pointer}.quote-actions .quote-pay{background:#23894b;border-color:#23894b;color:white}.quote-actions button:disabled{opacity:.55;cursor:wait}
</style>
