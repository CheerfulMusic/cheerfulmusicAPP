// @vitest-environment jsdom
// @vitest-environment-options {"url":"https://merchant.example.test/"}
import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import MonthlyMembership from '../src/modules/identity/pages/MonthlyMembership.vue'
import WeChatQuoteDialog from '../src/modules/identity/components/WeChatQuoteDialog.vue'
import { requestJson, currentCreatorId } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { validResponse } from '../src/shared/http/response-contracts'
import { orderAmount } from '../src/modules/identity/model/order-history'
import { supportsWeChatH5Browser } from '../src/modules/identity/model/wechat-h5'

vi.mock('../src/shared/http/api-client',()=>({requestJson:vi.fn(),currentCreatorId:vi.fn(()=> 'a')}))
const request=vi.mocked(requestJson)
const h5Url = 'https://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx_test'
const iPhone = 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_6 like Mac OS X) Mobile/15E148 Safari/604.1'
vi.mock('qrcode',()=>({default:{toDataURL:vi.fn(async()=> 'data:image/png;base64,cXJjb2Rl')}}))
const flush=async()=>{for(let i=0;i<5;i++){await Promise.resolve();await nextTick()}}
const quote={quoteId:'quote-a',kind:'MONTH',usdMinor:990,cnyMinor:7128,credits:100,exchangeRate:7.2,
  rateSource:'https://www.exchangerate-api.com',rateAt:'2026-12-04T00:00:00Z',expiresAt:'2099-01-01T00:00:00Z'}
beforeEach(()=>{
  setLocale('zh-CN')
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value:vi.fn()})
  Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value:vi.fn()})
})
afterEach(()=>{request.mockReset();vi.mocked(currentCreatorId).mockReturnValue('a');vi.restoreAllMocks()})

it('keeps the USD monthly price and requests a CNY quote instead of a recurring contract',async()=>{
  request.mockResolvedValueOnce({available:true,plans:[{code:'basic',priceMinor:990,credits:100}],
    paymentMethods:[{id:'card',enabled:true},{id:'wechat_pay',enabled:true}]})
  request.mockResolvedValueOnce(quote)
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await flush()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await flush()
  const radio=root.querySelector<HTMLInputElement>('input[value="wechat_pay"]')!
  radio.checked=true;radio.dispatchEvent(new Event('change',{bubbles:true}));await flush()
  expect(root.querySelector('.membership-price')?.textContent).toContain('9.90')
  expect(root.querySelector('.renewal-note')?.textContent).toContain('不自动续费')
  root.querySelector<HTMLButtonElement>('.payment-confirm')!.click();await flush()
  expect(request).toHaveBeenCalledWith('app/wechat/quote','POST',{kind:'MONTH',plan:'basic'},30000)
  expect(root.querySelector('.wechat-quote')?.textContent).toContain('¥71.28')
  expect(root.querySelector('.wechat-quote')?.textContent).toContain('US$9.90')
  expect(request.mock.calls.some(call=>call[0].endsWith('/membership/checkout'))).toBe(false)
  app.unmount()
})

it('recovers from a WeChat monthly order opened while the Apple Pay dialog is already open', async () => {
  const membership = { available: true, plans: [{ code: 'basic', priceMinor: 990, credits: 100 }],
    paymentMethods: [{ id: 'card', enabled: true }, { id: 'apple_pay', enabled: true }] }
  request.mockResolvedValueOnce(membership)
    .mockRejectedValueOnce(new Error('Membership checkout conflict'))
    .mockResolvedValueOnce({ ...membership, wechatPendingOrderId: 'order-a' })
    .mockResolvedValueOnce({ orderId: 'order-a', status: 'PENDING' })
    .mockResolvedValueOnce({ orderId: 'order-a', status: 'CANCELLED' })
    .mockResolvedValueOnce(membership)
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root)
  const chooseApplePay = async () => {
    root.querySelector<HTMLButtonElement>('.subscribe-button')!.click()
    await flush()
    const radio = root.querySelector<HTMLInputElement>('input[value="apple_pay"]')!
    radio.checked = true
    radio.dispatchEvent(new Event('change', { bubbles: true }))
    await flush()
  }
  await flush()
  await chooseApplePay()
  root.querySelector<HTMLButtonElement>('.payment-confirm')!.click()
  await flush()
  expect(request).toHaveBeenCalledWith('app/stripe/membership/checkout', 'POST', { plan: 'basic', paymentMethod: 'apple_pay' }, 30000)
  expect(HTMLDialogElement.prototype.close).toHaveBeenCalled()
  const recovery = root.querySelector('[data-testid="wechat-membership-recovery"]')!
  expect(recovery).not.toBeNull()
  expect(recovery.textContent).toContain('有一笔微信会员订单待处理')
  expect(recovery.textContent).toContain('继续微信付款')
  const guidance = document.querySelector<HTMLElement>('[data-testid="payment-guidance"]')!
  expect(guidance.textContent).toContain('继续原订单付款')
  expect(root.textContent).not.toContain('暂时无法确认订阅状态')
  expect(root.textContent).not.toContain('会员订阅暂未开放')
  expect(root.querySelector('.subscribe-button')).toBeNull()
  const choose = (label: string) => [...guidance.querySelectorAll('button')].find(button => button.textContent?.trim().startsWith(label))!.click()
  choose('基础'); await flush()
  choose('Apple Pay'); await flush()
  choose('关闭原单')
  await flush()
  expect(request).toHaveBeenCalledWith('app/stripe/orders/order-a/cancel', 'POST', undefined, 30000)
  expect(root.textContent).toContain('本次购买已取消')
  expect(request.mock.calls.filter(([path]) => path.endsWith('/membership/checkout'))).toHaveLength(1)
  expect(document.querySelector('[data-testid="payment-guidance"]')).toBeNull()
  expect(root.querySelector<HTMLInputElement>('.payment-dialog input[value="apple_pay"]')?.checked).toBe(true)
  expect(root.querySelector<HTMLButtonElement>('.payment-confirm')!.disabled).toBe(false)
  app.unmount()
})

it('retains current paid rights, shows manual renewal and sends a one-off upgrade quote',async()=>{
  request.mockResolvedValueOnce({available:true,provider:'wechat',plan:'basic',status:'active',paidUntil:'2099-01-01T00:00:00Z',
    cancelAtEnd:true,canStop:false,wechatCanRenew:true,upgrade:{available:true,pending:false,offers:[
      {plan:'standard',fromPlan:'basic',periodRef:'period-a',amountMinor:1600,credits:200,monthlyMinor:2590,monthlyCredits:300,endsAt:'2099-01-01T00:00:00Z'}]}})
  request.mockResolvedValueOnce({...quote,kind:'UPGRADE',usdMinor:1600,cnyMinor:11520,credits:200})
  const root=document.createElement('div'),app=createApp(MonthlyMembership);app.mount(root);await flush()
  expect(root.textContent).toContain('微信续购一个月')
  expect(root.textContent).not.toContain('关闭自动续费')
  root.querySelector<HTMLButtonElement>('.member-choices button')!.click();await flush()
    root.querySelector<HTMLButtonElement>('.upgrade-options button')!.click();await flush()
  expect(request).toHaveBeenCalledWith('app/wechat/quote','POST',{kind:'UPGRADE',plan:'standard',periodRef:'period-a'},30000)
  expect(root.querySelector('.wechat-quote')?.textContent).toContain('115.20')
  app.unmount()
})

it('cannot submit a quote after the authenticated account changes',async()=>{
  request.mockResolvedValueOnce(quote)
  const root=document.createElement('div'),app=createApp(WeChatQuoteDialog),vm=app.mount(root) as unknown as {open:(s:unknown)=>Promise<void>}
  await vm.open({kind:'MONTH',plan:'basic'});await flush()
  vi.mocked(currentCreatorId).mockReturnValue('b')
  root.querySelector<HTMLButtonElement>('.quote-pay')!.click();await flush()
  expect(request.mock.calls).toHaveLength(1);expect(root.textContent).toContain('账号已变更')
  app.unmount()
})

it('validates the real HTTP quote contract and keeps both order currencies',()=>{
  expect(validResponse('app/wechat/quote','POST',quote,200)).toBe(true)
  expect(validResponse('app/wechat/quote','POST',{...quote,cnyMinor:-1},200)).toBe(false)
  expect(validResponse('app/wechat/quote','POST',{...quote,exchangeRate:'7.2'},200)).toBe(false)
  expect(orderAmount({orderId:'a',provider:'stripe',status:'PAID',amount:71.28,currency:'CNY',originalUsdMinor:990})).toBe('CNY ¥71.28 (US$9.90)')
})

it('refreshes the pending order on QR close so the original payment can be resumed', async () => {
  request.mockResolvedValueOnce(quote).mockResolvedValueOnce({
    orderId:'order-a', status:'PENDING', credits:100,
    wechatQrData:'weixin://fixture/order-a', qrExpiresAt:quote.expiresAt,
  })
  const refreshed=vi.fn(), root=document.createElement('div')
  const app=createApp(WeChatQuoteDialog,{onRefresh:refreshed})
  const vm=app.mount(root) as unknown as {open:(s:unknown)=>Promise<void>}
  await vm.open({kind:'MONTH',plan:'basic',packageId:'gift-conversion'})
  root.querySelector<HTMLButtonElement>('.quote-pay')!.click()
  await vi.waitFor(()=>expect(root.querySelector('.recharge-wechat-qr img')).not.toBeNull())
  root.querySelector('dialog')!.dispatchEvent(new Event('close'))
  await flush()
  expect(refreshed).toHaveBeenCalledOnce()
  expect(request).toHaveBeenCalledTimes(2)
  app.unmount()
})

it('displays the original order QR code without a hosted billing form and checks real payment status',async()=>{
  request.mockResolvedValueOnce(quote).mockResolvedValueOnce({orderId:'order-a',status:'PENDING',credits:100,
    wechatQrData:'weixin://fixture/order-a',qrExpiresAt:'2099-01-01T00:00:00Z'})
    .mockResolvedValueOnce({orderId:'order-a',status:'PAID',credits:100})
  const refreshed=vi.fn(),root=document.createElement('div'),app=createApp(WeChatQuoteDialog,{onRefresh:refreshed})
  const vm=app.mount(root) as unknown as {open:(s:unknown)=>Promise<void>}
  await vm.open({kind:'MONTH',plan:'basic'});await flush()
  root.querySelector<HTMLButtonElement>('.quote-pay')!.click();await flush();await flush()
  expect(root.querySelector('.recharge-wechat-qr img')?.getAttribute('src')).toContain('data:image/png')
  expect(root.textContent).toContain('order-a');expect(root.querySelector('input')).toBeNull()
  root.querySelector<HTMLButtonElement>('.quote-pay')!.click();await flush()
  expect(request).toHaveBeenLastCalledWith('app/stripe/orders/order-a')
  expect(root.querySelector('.recharge-wechat-qr')).toBeNull();expect(root.textContent).toContain('付款已确认')
  expect(refreshed).toHaveBeenCalledOnce();app.unmount()
})

it('accepts only bounded native QR responses in the checkout HTTP contract',()=>{
  const order={orderId:'a',status:'PENDING',credits:100,wechatQrData:'weixin://fixture',qrExpiresAt:'2099-01-01T00:00:00Z'}
  expect(validResponse('app/wechat/checkout','POST',order,200)).toBe(true)
  expect(validResponse('app/wechat/checkout','POST',{...order,wechatQrData:'a'.repeat(2049)},200)).toBe(false)
  expect(validResponse('app/wechat/checkout','POST',{...order,status:'CANCELLED'},200)).toBe(false)
})


it('opts into H5 after the mobile quote, opens the original checkout and supports retry without a second order', async () => {
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(iPhone)
  const navigation = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  request.mockResolvedValueOnce({ ...quote, mobileH5Available: true, mobileH5Origin: 'https://Merchant.Example.Test:443/' })
    .mockResolvedValueOnce({ orderId: quote.quoteId, status: 'PENDING', wechatH5Url: h5Url, mobileH5Origin: 'https://merchant.example.test' })
    .mockResolvedValueOnce({ orderId: quote.quoteId, status: 'PAID', credits: 100 })
  const root = document.createElement('div'), app = createApp(WeChatQuoteDialog)
  const vm = app.mount(root) as unknown as { open: (selection: unknown) => Promise<void> }
  await vm.open({ kind: 'MONTH', plan: 'basic' })
  await flush()
  root.querySelector<HTMLButtonElement>('.quote-pay')!.click()
  await flush()
  expect(request).toHaveBeenLastCalledWith('app/wechat/checkout', 'POST', { quoteId: quote.quoteId, mobileH5: true }, 30000)
  const link = root.querySelector<HTMLAnchorElement>('a.quote-pay')!
  expect(link.href).toBe(h5Url)
  expect(link.getAttribute('referrerpolicy')).toBe('origin')
  expect(navigation).toHaveBeenCalledOnce()
  expect(navigation.mock.contexts[0]).toBe(link)
  expect(root.querySelector('.recharge-wechat-qr')).toBeNull()
  expect(root.textContent).toContain(quote.quoteId)
  const click = new MouseEvent('click', { bubbles: true, cancelable: true })
  link.addEventListener('click', event => event.preventDefault(), { once: true })
  link.dispatchEvent(click)
  await flush()
  expect(request).toHaveBeenCalledTimes(2)
  Array.from(root.querySelectorAll<HTMLButtonElement>('button')).find(button => button.textContent?.includes('核对结果'))!.click()
  await flush()
  expect(request).toHaveBeenLastCalledWith('app/stripe/orders/' + quote.quoteId)
  expect(root.textContent).toContain('付款已确认')
  expect(root.textContent).not.toContain('打开微信付款')
  app.unmount()
})

it.each([
  ['desktop', 'Mozilla/5.0 Windows', {}],
  ['WeChat', iPhone + ' MicroMessenger/8.0', {}],
  ['an unapproved merchant origin', iPhone, { mobileH5Origin: 'https://www.merchant.example.test' }],
  ['a mobile browser without the capability', iPhone, { mobileH5Available: false }],
])(
  'keeps the existing QR checkout on %s',
  async (_environment, userAgent, capability) => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(userAgent)
    request.mockResolvedValueOnce({ ...quote, mobileH5Available: true, ...capability })
      .mockResolvedValueOnce({ orderId: quote.quoteId, status: 'PENDING', wechatQrData: 'weixin://fixture', qrExpiresAt: quote.expiresAt })
    const root = document.createElement('div'), app = createApp(WeChatQuoteDialog)
    const vm = app.mount(root) as unknown as { open: (selection: unknown) => Promise<void> }
    await vm.open({ kind: 'MONTH', plan: 'basic' })
    root.querySelector<HTMLButtonElement>('.quote-pay')!.click()
    await flush()
    await flush()
    expect(request).toHaveBeenLastCalledWith('app/wechat/checkout', 'POST', { quoteId: quote.quoteId }, 30000)
    expect(root.querySelector('a.quote-pay')).toBeNull()
    expect(root.querySelector('.recharge-wechat-qr img')).not.toBeNull()
    app.unmount()
  },
)

it('does not open an existing H5 cashier from an unapproved merchant origin', async () => {
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(iPhone)
  const root = document.createElement('div'), app = createApp(WeChatQuoteDialog)
  const vm = app.mount(root) as unknown as { showPayment: (payment: unknown) => Promise<void> }
  await vm.showPayment({ orderId: quote.quoteId, status: 'PENDING', wechatH5Url: h5Url, mobileH5Origin: 'https://unapproved.example.test' })
  expect(root.querySelector('a.quote-pay')).toBeNull()
  expect(root.textContent).toContain('https://unapproved.example.test')
  expect(request).not.toHaveBeenCalled()
  app.unmount()
})

it('does not offer H5 in the native app even when the device is an iPhone', () => {
  expect(supportsWeChatH5Browser('ios', { userAgent: iPhone, platform: 'iPhone', maxTouchPoints: 5 })).toBe(false)
  expect(supportsWeChatH5Browser('web', { userAgent: 'Mozilla/5.0 (Linux; Android 15)', platform: 'Linux', maxTouchPoints: 5 })).toBe(true)
})

it('rejects unsafe, conflicting and terminal H5 actions for both checkout and resume', () => {
  expect(validResponse('app/wechat/quote', 'POST', { ...quote, mobileH5Available: true }, 200)).toBe(true)
  expect(validResponse('app/wechat/quote', 'POST', { ...quote, mobileH5Available: 'true' }, 200)).toBe(false)
  for (const mobileH5Origin of ['http://merchant.example.test', 'https://fake.com@merchant.example.test', 'https://merchant.example.test/recharge']) {
    expect(validResponse('app/wechat/quote', 'POST', { ...quote, mobileH5Available: true, mobileH5Origin }, 200)).toBe(false)
  }
  const pending = { orderId: quote.quoteId, status: 'PENDING', wechatH5Url: h5Url }
  for (const path of ['app/wechat/checkout', 'app/stripe/orders/quote-a/resume']) {
    expect(validResponse(path, 'POST', pending, 200)).toBe(true)
    expect(validResponse(path, 'POST', { ...pending, mobileH5Origin: 'https://merchant.example.test' }, 200)).toBe(true)
    expect(validResponse(path, 'POST', { ...pending, mobileH5Origin: 'https://merchant.example.test\r\n' }, 200)).toBe(false)
    expect(validResponse(path, 'POST', { ...pending, status: 'PAID' }, 200)).toBe(false)
    expect(validResponse(path, 'POST', { ...pending, checkoutUrl: 'https://checkout.stripe.com/' }, 200)).toBe(false)
    expect(validResponse(path, 'POST', { ...pending, wechatQrData: 'weixin://pay' }, 200)).toBe(false)
    for (const invalid of [
      h5Url.replace('https://', 'http://'), h5Url.replace('wx.tenpay.com', 'wx.tenpay.com.evil.test'),
      h5Url.replace('wx.tenpay.com', 'foo@wx.tenpay.com'), h5Url.replace('wx.tenpay.com', 'wx.tenpay.com:444'),
      h5Url.replace('checkmweb', 'elsewhere'), h5Url + '#different',
    ]) expect(validResponse(path, 'POST', { ...pending, wechatH5Url: invalid }, 200)).toBe(false)
  }
})

it.each(['card','apple_pay','paypal'])('sends the confirmed one-time quarter and boundary through %s',async method=>{
  const boundary='2027-01-01T00:00:00Z'
  request.mockResolvedValueOnce({available:true,passMethods:['wechat_pay','card','apple_pay','paypal'],
    paidUntil:boundary,passBoundary:boundary,wechatQuarterlyPlans:[{code:'basic-quarterly',priceMinor:2822,credits:100}]})
    .mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await flush()
  expect(root.querySelector('.pass-methods')).toBeNull()
  root.querySelector<HTMLButtonElement>('.member-choices button')!.click();await flush()
  root.querySelector<HTMLButtonElement>('.upgrade-options button')!.click();await flush()
  const radio=root.querySelector<HTMLInputElement>('.pass-methods input[value="'+method+'"]')!
  radio.checked=true
  radio.dispatchEvent(new Event('change',{bubbles:true}))
  await flush()
  const button=root.querySelector<HTMLButtonElement>('[data-testid=confirm-pass]')!
  button.click();button.click();await flush()
  expect(request).toHaveBeenCalledTimes(2)
  expect(request).toHaveBeenLastCalledWith('app/membership/passes','POST',{
    plan:'basic-quarterly',paymentMethod:method,giftConversion:false,amountMinor:2822,expectedBoundary:boundary,
  },30000)
  app.unmount()
})

it('quotes quarterly passes in USD before showing payment channels', async()=>{
  request.mockResolvedValueOnce({available:true,plans:[{code:'basic',priceMinor:990,credits:100}],
    passMethods:['card','apple_pay','paypal','wechat_pay'],
    wechatQuarterlyPlans:[{code:'basic-quarterly',priceMinor:2822,credits:100}]})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await flush()
  expect(root.textContent).not.toContain('一次性会员套餐')
  root.querySelectorAll<HTMLButtonElement>('.billing-options button')[1]!.click();await flush()
  expect(root.querySelector('.membership-price')?.textContent).toContain('28.22')
  expect(root.querySelector('.pass-methods')).toBeNull()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await flush()
  expect(root.querySelectorAll('.pass-methods input')).toHaveLength(4)
  expect(request).toHaveBeenCalledTimes(1)
  app.unmount()
})
