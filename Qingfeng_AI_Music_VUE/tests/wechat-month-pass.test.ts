// @vitest-environment jsdom
import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import MonthlyMembership from '../src/modules/identity/pages/MonthlyMembership.vue'
import WeChatQuoteDialog from '../src/modules/identity/components/WeChatQuoteDialog.vue'
import { requestJson, currentCreatorId } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { validResponse } from '../src/shared/http/response-contracts'
import { orderAmount } from '../src/modules/identity/model/order-history'

vi.mock('../src/shared/http/api-client',()=>({requestJson:vi.fn(),currentCreatorId:vi.fn(()=> 'a')}))
const request=vi.mocked(requestJson)
vi.mock('qrcode',()=>({default:{toDataURL:vi.fn(async()=> 'data:image/png;base64,cXJjb2Rl')}}))
const flush=async()=>{for(let i=0;i<5;i++){await Promise.resolve();await nextTick()}}
const quote={quoteId:'quote-a',kind:'MONTH',usdMinor:990,cnyMinor:7128,credits:100,exchangeRate:7.2,
  rateSource:'https://www.exchangerate-api.com',rateAt:'2026-12-04T00:00:00Z',expiresAt:'2099-01-01T00:00:00Z'}
beforeEach(()=>{
  setLocale('zh-CN')
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value:vi.fn()})
  Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value:vi.fn()})
})
afterEach(()=>{request.mockReset();vi.mocked(currentCreatorId).mockReturnValue('a')})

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

it('retains current paid rights, shows manual renewal and sends a one-off upgrade quote',async()=>{
  request.mockResolvedValueOnce({available:true,provider:'wechat',plan:'basic',status:'active',paidUntil:'2099-01-01T00:00:00Z',
    cancelAtEnd:true,canStop:false,wechatCanRenew:true,upgrade:{available:true,pending:false,offers:[
      {plan:'standard',fromPlan:'basic',periodRef:'period-a',amountMinor:1600,credits:200,monthlyMinor:2590,monthlyCredits:300,endsAt:'2099-01-01T00:00:00Z'}]}})
  request.mockResolvedValueOnce({...quote,kind:'UPGRADE',usdMinor:1600,cnyMinor:11520,credits:200})
  const root=document.createElement('div'),app=createApp(MonthlyMembership);app.mount(root);await flush()
  expect(root.textContent).toContain('微信续购一个月')
  expect(root.textContent).not.toContain('关闭自动续费')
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
