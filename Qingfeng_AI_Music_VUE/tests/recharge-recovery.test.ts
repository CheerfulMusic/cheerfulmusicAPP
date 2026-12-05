// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createApp, defineComponent, h, nextTick, type App } from 'vue'
import RechargePage from '../src/modules/identity/pages/RechargePage.vue'
import { ensureCreator, resetCreatorSession } from '../src/shared/http/api-client'
import { announceCreditsChanged } from '../src/shared/identity/credit-balance'
import { setLocale } from '../src/shared/i18n'
import { readPendingOrders, savePendingOrders } from '../src/modules/identity/model/payment-orders'
import { saveRechargePreference } from '../src/modules/identity/model/recharge-experience'
import { preparePaypalCheckout } from '../src/modules/identity/api/paypal-sdk'

vi.mock('../src/shared/identity/account-state',async()=>({accountState:(await import('vue')).ref({authenticated:true}),refreshAccountState:vi.fn(async()=>{})}))
vi.mock('../src/shared/identity/logto-state',async()=>({logtoState:(await import('vue')).ref({authenticated:false}),refreshLogtoState:vi.fn(async()=>{})}))
vi.mock('../src/modules/identity/api/paypal-sdk',()=>({preparePaypalCheckout:vi.fn(async()=>null)}))
vi.mock('../src/shared/identity/credit-balance',()=>({announceCreditsChanged:vi.fn()}))

const id='55555555-5555-4555-8555-555555555555'
const usd=[100,300,700].map((credits,i)=>({id:['starter','standard','plus'][i]+'-USD',title:credits+' Credits',amount:[9.9,25.9,49.9][i]!,currency:'USD',credits}))
let app: App | undefined
let state:string, verified:string|undefined, cancelResult:string, resumeResult:Record<string,unknown>, otherPending:boolean, offline:boolean, owner:string, balance:number
let calls:string[], submitted:unknown[]
let packMode: 'off' | 'member' | 'expired'
let customPacks = false
let paypalEnabled:boolean, verifiedId:string
let captureStatus:string, captureEffect:(()=>Promise<void>)|undefined
const response=(value:unknown)=>new Response(JSON.stringify(value),{status:200})
const drain=async()=>{for(let i=0;i<10;i++){await new Promise(resolve=>setTimeout(resolve,0));await nextTick()}}
beforeEach(()=>{
  resetCreatorSession();localStorage.clear();sessionStorage.clear();setLocale('zh-CN')
  packMode='off'
  customPacks=false
  state='';verified=undefined;cancelResult='CANCELLED';resumeResult={orderId:id,status:'CHECKOUT',checkoutUrl:'https://untrusted.example/pay'};otherPending=false;offline=false;owner='recovery-owner';balance=100;calls=[];submitted=[]
  paypalEnabled=false;verifiedId=id;vi.mocked(preparePaypalCheckout).mockResolvedValue(null)
  captureStatus='PAID';captureEffect=undefined
  vi.stubGlobal('fetch',vi.fn(async(input:string,init:RequestInit={})=>{
    const path=input.replace('/api/',''),method=init.method??'GET';calls.push(method+' '+path)
    if(path==='public/csrf')return response({token:'csrf'})
    if(path==='public/session')return response({creatorId:owner})
    if(path==='app/credits')return response({enabled:true,balance,musicCost:5})
    if(path==='app/stripe/membership')return response({available:false,plans:[]})
    if((path==='app/stripe/catalog' || path==='app/paypal/catalog') && packMode!=='off') {
      const offers=customPacks ? [{id:'member-pack-v1-1300-r0-USD',title:'100 membership credits',amount:13,currency:'USD',credits:100}]
        : [100,200].map(credits=>({id:`member-pack-${credits}-USD`,title:'Member credit pack',amount:credits*0.13,currency:'USD',credits}))
      const enabled=packMode==='member'
      if(path==='app/paypal/catalog')return response({enabled:enabled&&paypalEnabled,memberPacks:true,packages:offers,
        customPackV1:customPacks?{minCents:100,centsPerCredit:13}:undefined,customPackChannelMaxCents:'99999999999999999',
        topupPeriod:enabled?{reference:'original-invoice',endsAt:'2099-04-10T10:00:00Z',salesUntil:'2099-04-10T10:00:00Z',canBuy:true}:undefined})
      return response({enabled,memberPacks:true,customPackV1:customPacks?{minCents:100,centsPerCredit:13}:undefined,customPackChannelMaxCents:99999999,packages:offers,topupPeriod:enabled?{
        reference:'original-invoice',endsAt:'2099-04-10T10:00:00Z',salesUntil:'2099-04-10T09:29:00Z',canBuy:true
      }:undefined,paymentMethods:(['card','apple_pay','wechat_pay'] as const).map(kind=>({
        id:kind,enabled:enabled&&kind==='card',reason:'',currencies:['USD'],currencyOptions:[{currency:'USD',enabled:true,reason:''}],
        packages:offers,requiresCompatibleDevice:kind==='apple_pay'
      }))})
    }
    if(path==='app/stripe/catalog')return response({enabled:true,packages:usd,paymentMethods:(['card','apple_pay','wechat_pay'] as const).map(kind=>({id:kind,enabled:kind!=='wechat_pay',reason:kind==='wechat_pay'?'METHOD_DISABLED':'',currencies:['USD'],currencyOptions:[{currency:'USD',enabled:true,reason:''}],packages:usd,requiresCompatibleDevice:kind==='apple_pay'}))})
    if(path==='app/paypal/catalog')return response({enabled:paypalEnabled,packages:paypalEnabled?usd:[]})
    if(path==='app/paypal/sdk-config')return response({enabled:true,clientId:'public-client-id',environment:'production'})
    if(path===`app/paypal/orders/${id}/capture`){await captureEffect?.();return response({orderId:id,status:captureStatus,credits:300})}
    if(path.endsWith('/catalog'))return response({enabled:false,packages:[]})
    const order={orderId:id,status:state,credits:300,amount:25.9,currency:'USD',paymentMethod:'apple_pay',createdAt:'2026-11-29T10:00:00Z'}
    if(path==='app/stripe/orders'&&method==='POST'){submitted.push(JSON.parse(String(init.body)));return response({orderId:id,checkoutUrl:'https://untrusted.example/pay'})}
    if(path==='app/stripe/orders')return response({orders:state?[order]:[]})
    if(path==='app/paypal/orders')return response({orders:otherPending?[{...order,orderId:'66666666-6666-4666-8666-666666666666',status:'CREATION_UNKNOWN'}]:[]})
    if(path==='app/payments/orders')return response({orders:[]})
    if(path===`app/stripe/orders/${id}/cancel`){if(offline)throw new Error('offline');state=cancelResult;if(state==='PAID')balance=400;return response({...order,status:state})}
    if(path===`app/stripe/orders/${id}/resume`){
      if(resumeResult.status==='PAID'){state='PAID';balance=400}
      if(resumeResult.status==='FAILED') state='FAILED'
      return response(resumeResult)
    }
    if(path===`app/stripe/orders/${id}`){if(offline)throw new Error('offline');if(verified)state=verified;return response({...order,orderId:verifiedId,status:state})}
    throw new Error('Unexpected recharge request '+method+' '+path)
  }))
})
afterEach(()=>{app?.unmount();app=undefined;window.history.replaceState(null, '', '/');vi.restoreAllMocks();vi.unstubAllGlobals();vi.clearAllMocks();resetCreatorSession();setLocale('zh-CN')})
async function mount(){
  const root=document.createElement('div');app=createApp(RechargePage)
  app.component('RouterLink',defineComponent({props:['to'],setup(props,{slots}){return()=>h('a',{href:props.to},slots.default?.())}}))
  app.mount(root);await drain();return root
}
async function choose(root:HTMLElement,method:string){root.querySelector<HTMLButtonElement>(`[data-method="${method}"]`)!.click();await nextTick()}

function overrideRead(path: string, value: unknown, status = 200) {
  const original = globalThis.fetch
  vi.stubGlobal('fetch', (input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).endsWith('/' + path) && (!init?.method || init.method === 'GET')) {
      return Promise.resolve(new Response(JSON.stringify(value), { status }))
    }
    return original(input, init)
  })
}

it('labels a missing paid period as an eligibility requirement instead of an unopened payment channel', async () => {
  packMode = 'expired'
  const root = await mount()
  expect(root.querySelector('[data-method="card"] .method-status')?.textContent).toContain('需有效会员')
  expect(root.querySelector('.credit-purchase .notice')?.textContent).not.toContain('支付暂未开通')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(submitted).toEqual([])
})

it('keeps failed catalog reads distinct from disabled channels and allows a read-only retry', async () => {
  let unavailable = true
  const original = globalThis.fetch
  vi.stubGlobal('fetch', (input: RequestInfo | URL, init?: RequestInit) => {
    if (unavailable && /\/app\/(stripe|paypal)\/catalog$/.test(String(input))) {
      return Promise.resolve(new Response('{}', { status: 503 }))
    }
    return original(input, init)
  })
  const root = await mount()
  expect(root.querySelector('.credit-purchase .notice')?.textContent).toContain('报价暂不可用')
  expect(root.querySelector('.credit-purchase .notice')?.textContent).not.toContain('支付暂未开通')
  expect(root.querySelector('.pay-button')?.textContent).toContain('报价暂不可用')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  unavailable = false
  root.querySelector<HTMLButtonElement>('[data-testid="quote-retry"]')!.click()
  await drain()
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(false)
  expect(root.querySelector('[data-testid="quote-retry"]')).toBeNull()
  expect(submitted).toEqual([])
})

it('does not label an unconfirmed membership lookup as a free account', async () => {
  overrideRead('app/stripe/membership', {}, 503)
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('会员状态待确认')
  expect(root.querySelector('.membership-badge')?.textContent).not.toContain('普通用户')
  expect(root.querySelector('.membership [role="alert"]')?.textContent).toContain('无法确认订阅状态')
  expect(submitted).toEqual([])
})

it.each(['processing', 'incomplete'])('labels %s payments as being verified rather than free accounts', async status => {
  overrideRead('app/stripe/membership', { available: true, plan: 'basic', status, cancelAtEnd: true })
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('付款核对中')
  expect(root.querySelector('.membership-badge')?.textContent).not.toContain('普通用户')
  setLocale('en'); await nextTick()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('Verifying payment')
  expect(submitted).toEqual([])
})

it('retains the membership badge and paid end date after automatic renewal is stopped', async () => {
  overrideRead('app/stripe/membership', { available: true, plan: 'basic', status: 'active', cancelAtEnd: true, paidUntil: '2099-04-10T10:00:00Z' })
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('基础会员')
  expect(root.querySelector('.membership-current')?.textContent).toContain('2099')
  expect(root.querySelector('.membership')?.textContent).toContain('已关闭自动续费')
  expect(root.querySelector('.membership-badge')?.textContent).not.toContain('普通用户')
})

it('continues to distinguish confirmed free and active memberships', async () => {
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('普通用户')
  app!.unmount()
  overrideRead('app/stripe/membership', { available: true, plan: 'standard', status: 'active', paidUntil: '2099-04-10T10:00:00Z' })
  app = undefined
  const member = await mount()
  expect(member.querySelector('.membership-badge')?.textContent).toContain('创作会员')
  expect(submitted).toEqual([])
})

it('keeps a healthy card quote usable when only the PayPal quote fails', async () => {
  overrideRead('app/paypal/catalog', {}, 503)
  const root = await mount()
  expect(root.querySelector('[data-method="paypal"] .method-status')?.textContent).toContain('报价暂不可用')
  expect(root.querySelector('[data-method="card"] .method-status')?.textContent).toContain('可用')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(false)
  await choose(root, 'paypal')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(root.querySelector('.pay-button')?.textContent).toContain('报价暂不可用')
  expect(submitted).toEqual([])
})

it('preserves the disabled-channel state for a paid member with PayPal explicitly unavailable', async () => {
  packMode = 'member'
  const root = await mount()
  await choose(root, 'paypal')
  expect(root.querySelector('[data-method="paypal"] .method-status')?.textContent).toContain('暂未开通')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  await choose(root, 'card')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(false)
  expect(submitted).toEqual([])
})

it('reports the closed member purchase window without claiming the channel is unopened', async () => {
  packMode = 'member'
  const original = globalThis.fetch
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const result = await original(input, init)
    if (String(input).endsWith('/app/stripe/catalog')) {
      const quote = await result.json()
      return response({ ...quote, topupPeriod: { ...quote.topupPeriod, salesUntil: '2000-01-01T00:00:00Z' } })
    }
    return result
  })
  const root = await mount()
  expect(root.querySelector('.pay-button')?.textContent).toContain('本期购买已结束')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(submitted).toEqual([])
})

it('invalidates a previously confirmed member badge when status refresh fails and recovers on the next read', async () => {
  let unavailable = false
  const original = globalThis.fetch
  vi.stubGlobal('fetch', (input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).endsWith('/app/stripe/membership')) {
      return Promise.resolve(new Response(JSON.stringify({available: true, plan: 'standard', status: 'active', paidUntil: '2099-04-10T10:00:00Z'}), {status: unavailable ? 503 : 200}))
    }
    return original(input, init)
  })
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('创作会员')
  unavailable = true
  root.querySelector<HTMLButtonElement>('.membership-actions button:last-child')!.click()
  await drain()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('会员状态待确认')
  unavailable = false
  root.querySelector<HTMLButtonElement>('.membership-actions button:last-child')!.click()
  await drain()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('创作会员')
  expect(calls.filter(call => call.startsWith('POST app/'))).toEqual([])
})

it('keeps an explicit canBuy refusal separate from channel activation even before salesUntil', async () => {
  packMode = 'member'
  const original = globalThis.fetch
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const result = await original(input, init)
    if (String(input).endsWith('/app/stripe/catalog')) {
      const quote = await result.json()
      return response({ ...quote, topupPeriod: { ...quote.topupPeriod, canBuy: false } })
    }
    return result
  })
  const root = await mount()
  expect(root.querySelector('[data-method="card"] .method-status')?.textContent).toContain('本期购买已结束')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(calls.filter(call => call.startsWith('POST app/'))).toEqual([])
})

it('uses the same eligibility distinction in English', async () => {
  packMode = 'expired'
  setLocale('en')
  const root = await mount()
  expect(root.querySelector('[data-method="card"] .method-status')?.textContent).toContain('Active membership required')
  expect(root.querySelector('.pay-button')?.textContent).toContain('Active membership required')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(calls.filter(call => call.startsWith('POST app/'))).toEqual([])
})

it('reports unknown membership and quote reads in English without implying a closed channel', async () => {
  setLocale('en')
  overrideRead('app/stripe/membership', {}, 503)
  overrideRead('app/stripe/catalog', {}, 503)
  overrideRead('app/paypal/catalog', {}, 503)
  const root = await mount()
  expect(root.querySelector('.membership-badge')?.textContent).toContain('Membership status unconfirmed')
  expect(root.querySelector('.pay-button')?.textContent).toContain('Quote unavailable')
  expect(root.querySelector('[data-testid="quote-retry"]')?.textContent).toContain('Refresh quote')
  expect(root.querySelector<HTMLButtonElement>('.pay-button')!.disabled).toBe(true)
  expect(calls.filter(call => call.startsWith('POST app/'))).toEqual([])
})

it('opens credit purchases from the member overview and keeps a selection when switching views', async () => {
  const root = await mount()
  const purchase = root.querySelector<HTMLElement>('.credit-purchase')!
  expect(purchase.style.display).toBe('none')
  expect(root.textContent).toContain('免费试听、确认定稿')
  root.querySelector<HTMLButtonElement>('.topup-shortcut')!.click()
  await nextTick()
  expect(purchase.style.display).not.toBe('none')
  root.querySelector<HTMLButtonElement>('.plan')!.click()
  await nextTick()
  const selected = root.querySelector('.plan.selected')!.textContent
  root.querySelectorAll<HTMLButtonElement>('.recharge-tabs button')[0]!.click()
  await nextTick()
  expect(purchase.style.display).toBe('none')
  root.querySelectorAll<HTMLButtonElement>('.recharge-tabs button')[1]!.click()
  await nextTick()
  expect(root.querySelector('.plan.selected')!.textContent).toBe(selected)
  expect(submitted).toEqual([])
})

it.each(['checkout_session_id=session','checkout_cancelled=1','stripe_session_id=session','stripe_cancelled=1'])('returns to credit order recovery for %s', async query => {
  history.replaceState({}, '', '/recharge?' + query)
  try {
    const root = await mount()
    expect(root.querySelector<HTMLElement>('.credit-purchase')!.style.display).not.toBe('none')
    expect(submitted).toEqual([])
  } finally {
    history.replaceState({}, '', '/')
  }
})

it('shows desktop scan requirements before checkout and allows switching with the chosen tier preserved',async()=>{
  vi.spyOn(navigator,'userAgent','get').mockReturnValue('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/145.0.0.0 Safari/537.36')
  const root=await mount();root.querySelectorAll<HTMLButtonElement>('.plan')[0]!.click();await nextTick();await choose(root,'apple_pay')
  const note=root.querySelector('[data-testid="apple-pay-compatibility"]')!
  expect(note.textContent).toContain('相机');expect(note.textContent).toContain('iOS 18');expect(note.textContent).toContain('中国大陆')
  expect(root.querySelector('button.pay-button')?.textContent).toContain('前往 Apple Pay 收银台')
  root.querySelector<HTMLButtonElement>('[data-alternative="card"]')!.click();await drain()
  expect(root.querySelector('[data-method="card"]')?.getAttribute('aria-pressed')).toBe('true')
  expect(root.querySelector('.summary-total')?.textContent).toContain('$9.90')
  expect(submitted).toEqual([])
})

it('restores a chosen pack and method after leaving and reopening recharge',async()=>{
  const first=await mount();await choose(first,'apple_pay');first.querySelectorAll<HTMLButtonElement>('.plan')[0]!.click();await drain()
  app!.unmount();app=undefined
  const second=await mount()
  expect(second.querySelector('[data-method="apple_pay"]')?.getAttribute('aria-pressed')).toBe('true')
  expect(second.querySelector('.summary-total')?.textContent).toContain('$9.90')
  expect(submitted).toEqual([])
})

it('does not restore a saved offer for a different owner or an unavailable method',async()=>{
  saveRechargePreference(sessionStorage,'different-owner',{method:'apple_pay',currency:'USD',credits:100})
  saveRechargePreference(sessionStorage,'recovery-owner',{method:'wechat_pay',currency:'USD',credits:100})
  const root=await mount()
  expect(root.querySelector('[data-method="card"]')?.getAttribute('aria-pressed')).toBe('true')
  expect(root.querySelector('.summary-total')?.textContent).toContain('$25.90')
})

it('shows the original order snapshot and closes it on the same page without creating a replacement order',async()=>{
  state='PENDING';const root=await mount()
  expect(root.querySelector('.pending-amount')?.textContent).toBe('USD $25.90')
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(calls).toContain(`POST app/stripe/orders/${id}/cancel`)
  expect(root.querySelector('[data-testid="recharge-pending-orders"]')).toBeNull()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  expect(root.textContent).toContain('未付款订单已关闭')
  expect(submitted).toEqual([])
})

it('treats a payment that wins the cancellation race as paid, and refreshes the actual balance',async()=>{
  state='PENDING';cancelResult='PAID';const root=await mount()
  root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(root.querySelector('.account-credits strong')?.textContent).toBe('400')
  expect(root.textContent).toContain('已确认付款')
  expect(root.textContent).not.toContain('未付款订单已关闭')
  expect(announceCreditsChanged).toHaveBeenCalled()
  expect(submitted).toEqual([])
})

it('retains the cross-provider block after one Stripe order is successfully closed',async()=>{
  state='PENDING';otherPending=true;const root=await mount()
  root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  expect(submitted).toEqual([])
})

it('keeps an uncertain cancellation blocked and allows a status recheck',async()=>{
  state='PENDING';const root=await mount();offline=true
  root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  expect(root.textContent).toContain('订单仍需核对')
  expect(root.querySelector<HTMLButtonElement>('.refresh-payment')!.disabled).toBe(false)
  expect(submitted).toEqual([])
})

it('unblocks immediately after the server reconciles an old pending snapshot as cancelled',async()=>{
  state='PENDING';verified='CANCELLED';const root=await mount()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  expect(root.querySelector('[data-testid="recharge-pending-orders"]')).toBeNull()
})

it('keeps payment blocked when a status response belongs to a different order',async()=>{
  state='PENDING';verified='CANCELLED';verifiedId='66666666-6666-4666-8666-666666666666'
  const root=await mount()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  expect(root.querySelector('.check-payment')).not.toBeNull()
  expect(submitted).toEqual([])
})

it('gives a verified paid result priority over a stale resume destination',async()=>{
  state='PENDING';resumeResult={orderId:id,status:'PAID',checkoutUrl:'https://untrusted.example/pay'}
  const root=await mount();root.querySelector<HTMLButtonElement>('.resume-payment')!.click();await drain()
  expect(root.textContent).toContain('已确认付款')
  expect(root.querySelector('.account-credits strong')?.textContent).toBe('400')
  expect(root.querySelector('[role="alert"]')).toBeNull()
  expect(submitted).toEqual([])
})

it.each([
  ['zh-CN','原订单支付失败。'],
  ['en','Payment for the original order failed.'],
] as const)('shows the failed original payment after the pending order disappears (%s)',async(language,message)=>{
  setLocale(language)
  state='PENDING';resumeResult={orderId:id,status:'FAILED',credits:300}
  const root=await mount()
  root.querySelector<HTMLButtonElement>('.resume-payment')!.click();await drain()
  expect(calls).toContain(`POST app/stripe/orders/${id}/resume`)
  expect(root.querySelector('[data-testid="recharge-pending-orders"]')).toBeNull()
  expect(root.querySelector('[role="status"]')?.textContent).toBe(message)
  expect(submitted).toEqual([])
})

it('does not send duplicate cancellation requests on repeated clicks',async()=>{
  state='PENDING';const root=await mount();const button=root.querySelector<HTMLButtonElement>('.close-payment')!
  button.click();button.click();await drain()
  expect(calls.filter(call=>call===`POST app/stripe/orders/${id}/cancel`)).toHaveLength(1)
  expect(submitted).toEqual([])
})

it('rejects an untrusted resume destination and never creates a second order',async()=>{
  state='PENDING';const root=await mount()
  root.querySelector<HTMLButtonElement>('.resume-payment')!.click();await drain()
  expect(calls).toContain(`POST app/stripe/orders/${id}/resume`)
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  expect(readPendingOrders(localStorage,'recovery-owner','stripe')).toEqual([])
  expect(submitted).toEqual([])
})

it('offers status checks, rather than cancellation, when the server result is uncertain',async()=>{
  state='CREATION_UNKNOWN';const root=await mount()
  expect(root.querySelector('.check-payment')).not.toBeNull()
  expect(root.querySelector('.close-payment')).toBeNull()
  expect(root.querySelector('.resume-payment')).toBeNull()
})

it('stops an order action when the account changes after loading',async()=>{
  state='PENDING';const root=await mount();owner='new-owner';resetCreatorSession();await ensureCreator()
  const before=calls.length;root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(calls.slice(before).some(call=>call.includes('/cancel'))).toBe(false)
  expect(root.textContent).toContain('账号已变更')
  expect(root.querySelector('.account-credits strong')?.textContent).toBe('—')
  expect(submitted).toEqual([])
})

it('does not load PayPal while the recommended card method is selected',async()=>{
  paypalEnabled=true;const root=await mount()
  expect(root.querySelector('[data-method="card"]')?.getAttribute('aria-pressed')).toBe('true')
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  expect(calls).not.toContain('GET app/paypal/sdk-config')
  expect(preparePaypalCheckout).not.toHaveBeenCalled()
  expect(submitted).toEqual([])
})

it('keeps card payment usable while the selected PayPal SDK is still loading',async()=>{
  paypalEnabled=true
  let resolveSdk!:(value:null)=>void
  vi.mocked(preparePaypalCheckout).mockImplementation(()=>new Promise(resolve=>{resolveSdk=resolve}))
  const root=await mount();await choose(root,'paypal');await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  expect(root.querySelector('button.pay-button')?.textContent).toContain('正在准备 PayPal')
  await choose(root,'card');await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  await choose(root,'paypal');await drain()
  expect(preparePaypalCheckout).toHaveBeenCalledTimes(1)
  resolveSdk(null);await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  expect(submitted).toEqual([])
})

it.each(['PAID','PENDING'])('only refreshes credits after a confirmed PayPal capture: %s',async status=>{
  paypalEnabled=true;captureStatus=status
  const root=await mount();await choose(root,'paypal');await drain()
  const approval=vi.mocked(preparePaypalCheckout).mock.calls[0]![1].onApproved
  await approval(id);await drain()
  expect(calls).toContain(`POST app/paypal/orders/${id}/capture`)
  expect(announceCreditsChanged).toHaveBeenCalledTimes(status==='PAID'?1:0)
  if(status!=='PAID'){
    expect(root.textContent).toContain('付款正在核对')
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
  }
})

it('rejects a PayPal approval after the account changes without capturing the old order',async()=>{
  paypalEnabled=true
  const root=await mount();await choose(root,'paypal');await drain()
  const approval=vi.mocked(preparePaypalCheckout).mock.calls[0]![1].onApproved
  owner='new-owner';resetCreatorSession();await ensureCreator()
  await approval(id);await drain()
  expect(calls).not.toContain(`POST app/paypal/orders/${id}/capture`)
  expect(announceCreditsChanged).not.toHaveBeenCalled()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
})

it('ignores a confirmed PayPal capture after the account changes while it is pending',async()=>{
  paypalEnabled=true
  const root=await mount();await choose(root,'paypal');await drain()
  const approval=vi.mocked(preparePaypalCheckout).mock.calls[0]![1].onApproved
  captureEffect=async()=>{owner='new-owner';resetCreatorSession();await ensureCreator()}
  await approval(id);await drain()
  expect(calls).toContain(`POST app/paypal/orders/${id}/capture`)
  expect(announceCreditsChanged).not.toHaveBeenCalled()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
})

it('restores terminal order recovery even if local pending-order hints are corrupt',async()=>{
  state='PENDING';localStorage.setItem('qingfeng.paymentOrders.stripe.recovery-owner','invalid')
  const root=await mount();root.querySelector<HTMLButtonElement>('.close-payment')!.click();await drain()
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(false)
  expect(root.textContent).toContain('未付款订单已关闭')
  expect(submitted).toEqual([])
})

it('provides the same recovery and camera instructions in English',async()=>{
  setLocale('en');state='PENDING'
  vi.spyOn(navigator,'userAgent','get').mockReturnValue('Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/145.0.0.0 Safari/537.36')
  const root=await mount();await choose(root,'apple_pay')
  expect(root.querySelector('[data-testid="apple-pay-compatibility"]')?.textContent).toContain('built-in Camera')
  expect(root.querySelector('.close-payment')?.textContent).toContain('Close this unpaid order')
  expect(submitted).toEqual([])
})

it('keeps fixed packages usable with servers offering only fixed quotes',async()=>{
  packMode='member'
  const confirm=vi.spyOn(window,'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true)
  const root=await mount()
  const offers=root.querySelectorAll<HTMLButtonElement>('.plan')
  expect(offers).toHaveLength(2)
  expect(offers[0]!.textContent).toContain('$13.00')
  expect(offers[1]!.textContent).toContain('$26.00')
  expect(root.querySelector('[data-testid="member-pack-period"]')?.textContent).toContain('2099')
  offers[1]!.click();await nextTick()
  const pay=root.querySelector<HTMLButtonElement>('button.pay-button')!
  pay.click();await drain()
  expect(submitted).toEqual([])
  pay.click();await drain()
  expect(confirm).toHaveBeenCalledWith(expect.stringContaining('200 积分'))
  expect(submitted).toEqual([{packageId:'member-pack-200-USD',paymentMethod:'card',periodRef:'original-invoice'}])
})

it.each(['zh-CN','en'])('uses ten discrete $13 steps and confirms credits and expiry (%s)',async language=>{
  packMode='member';customPacks=true;setLocale(language as 'zh-CN'|'en')
  const confirm=vi.spyOn(window,'confirm').mockReturnValue(true)
  const root=await mount()
  const input=root.querySelector<HTMLInputElement>('#member-pack-usd')!
  expect(input.type).toBe('range')
  expect([input.min,input.max,input.step,input.value]).toEqual(['1','10','1','1'])
  expect(root.querySelector('.summary-total')?.textContent).toContain('$13.00')
  expect(root.querySelector('[data-testid="inclusive-price-notice"]')?.textContent).toContain(language==='en'?'The displayed price is your total payment':'页面标价即实付总额')
  expect(root.querySelector('.pack-expiry-notice')?.textContent).toContain(language==='en'?'do not roll over':'不结转至下一订阅周期')
  for(const [unit,amount,credits] of [['3','39.00','300'],['10','130.00','1000'],['2','26.00','200']]) {
    input.value=unit!;input.dispatchEvent(new Event('input'));await nextTick()
    expect(root.querySelector('.summary-total')?.textContent).toContain('$'+amount)
    expect(root.querySelector('.pack-selection')?.textContent).toContain(credits!)
  }
  root.querySelector<HTMLButtonElement>('button.pay-button')!.click();await drain()
  expect(confirm).toHaveBeenCalledWith(expect.stringMatching(/26\.00.*200.*2099/))
  expect(submitted).toEqual([{packageId:'member-pack-v1-2600-r0-USD',paymentMethod:'card',periodRef:'original-invoice'}])
})

it.each([true,false])('keeps a definite PayPal limit separate from an unknown order outcome (%s)',async definitive=>{
  packMode='member';customPacks=true;paypalEnabled=true
  vi.spyOn(window,'confirm').mockReturnValue(true)
  const original=globalThis.fetch
  let createCalls=0
  vi.stubGlobal('fetch',vi.fn(async(input:string,init:RequestInit={})=>{
    if(input.endsWith('/app/paypal/orders') && init.method==='POST'){
      createCalls++
      return new Response(JSON.stringify({code:definitive?'PAYPAL_AMOUNT_LIMIT':'UPSTREAM_UNKNOWN',message:'payment response'}),{
        status:definitive?422:502,headers:{'Content-Type':'application/json'}})
    }
    return original(input,init)
  }))
  const root=await mount()
  await choose(root,'paypal');await drain()
  const input=root.querySelector<HTMLInputElement>('#member-pack-usd')!
  const pay=root.querySelector<HTMLButtonElement>('button.pay-button')!
  input.value='10';input.dispatchEvent(new Event('input'));await nextTick()
  expect(pay.disabled).toBe(false);pay.click();await drain()
  expect(createCalls).toBe(1)
  expect(root.textContent).toContain(definitive?'请调低金额或更换支付方式':'避免重复付款')
  expect(pay.disabled).toBe(!definitive)
})

it('shows the membership requirement without opening checkout for an expired account',async()=>{
  packMode='expired'
  const root=await mount()
  expect(root.querySelector('[data-testid="member-pack-period"]')?.textContent).toContain('仅有效付费会员')
  const pay=root.querySelector<HTMLButtonElement>('button.pay-button')!
  expect(pay.disabled).toBe(true)
  pay.click();await drain()
  expect(submitted).toEqual([])
})

it.each([true,false])('keeps PayPal member prices visible when the Stripe quote fails (schema ready %s)',async ready=>{
  const original=globalThis.fetch
  const offers=[{id:'member-pack-100-USD',title:'100 credits',credits:100,amount:13,currency:'USD'},
                {id:'member-pack-200-USD',title:'200 credits',credits:200,amount:26,currency:'USD'}]
  vi.stubGlobal('fetch',async(input:RequestInfo|URL,init?:RequestInit)=>{
    if(String(input).endsWith('/stripe/catalog'))return new Response('{}',{status:503})
    if(String(input).endsWith('/paypal/catalog'))return response({memberPacks:true,memberPackSchemaReady:ready,enabled:false,packages:offers})
    return original(input,init)
  })
  const root=await mount()
  expect(Array.from(root.querySelectorAll('.plan-price'),card=>card.textContent)).toEqual(['$13.00','$26.00'])
  const note=root.querySelector('[data-testid="member-pack-period"]')!.textContent
  expect(note).toContain(ready?'当前支付方式的报价暂不可用':'增量包暂未开放购买')
  const pay=root.querySelector<HTMLButtonElement>('button.pay-button')!
  expect(pay.disabled).toBe(true)
  pay.click();await drain()
  expect(submitted).toEqual([])
})

it.each(['member','expired'] as const)('clears a confirmed cancelled PayPal order and refreshes %s checkout',async current=>{
  packMode='member';paypalEnabled=true;captureStatus='CANCELLED'
  captureEffect=async()=>{packMode=current}
  const root=await mount();await choose(root,'paypal');await drain()
  for (const provider of ['paypal','paypal-approved']) savePendingOrders(localStorage,owner,[id],provider)
  const before=calls.filter(call=>call==='GET app/paypal/catalog').length
  const approval=vi.mocked(preparePaypalCheckout).mock.calls[0]![1].onApproved
  await approval(id);await drain()
  expect(root.textContent).toContain('订单已关闭，本次未扣款')
  expect(root.textContent).not.toContain('付款正在核对')
  expect(calls.filter(call=>call==='GET app/paypal/catalog').length).toBeGreaterThan(before)
  expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(current==='expired')
  for (const provider of ['paypal','paypal-approved']) expect(readPendingOrders(localStorage,owner,provider)).toEqual([])
  expect(announceCreditsChanged).not.toHaveBeenCalled()
})

it('refreshes the period and pending orders after the server rejects a stale quote',async()=>{
  packMode='member'
  vi.spyOn(window,'confirm').mockReturnValue(true)
  const root=await mount()
  const original=globalThis.fetch
  const before=calls.filter(call=>call==='GET app/stripe/catalog').length
  vi.stubGlobal('fetch',async(input:RequestInfo|URL,init?:RequestInit)=>{
    if(String(input).endsWith('/app/stripe/orders') && init?.method==='POST') {
      return new Response(JSON.stringify({message:'period changed'}),{status:409})
    }
    return original(input,init)
  })
  root.querySelector<HTMLButtonElement>('button.pay-button')!.click();await drain()
  expect(calls.filter(call=>call==='GET app/stripe/catalog')).toHaveLength(before+1)
  expect(root.querySelector('[role="alert"]')?.textContent).toContain('已刷新会员周期和订单')
  expect(submitted).toEqual([])
})


it.each(['PENDING', 'PAID'])('verifies an H5 return against the original WeChat order (%s)', async status => {
  window.history.replaceState(null, '', '/recharge?wechat_order=' + id)
  const originalFetch = globalThis.fetch
  vi.stubGlobal('fetch', (input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).endsWith('/app/stripe/orders/' + id)) {
      calls.push((init?.method ?? 'GET') + ' app/stripe/orders/' + id)
      return Promise.resolve(response({ orderId: id, status, credits: 100, purchaseKind: 'TOPUP', paymentMethod: 'wechat_pay' }))
    }
    return originalFetch(input, init)
  })
  const root = await mount()
  expect(calls.filter(call => call.endsWith('app/stripe/orders/' + id))).toEqual(['GET app/stripe/orders/' + id])
  expect(root.textContent).toContain(status === 'PAID' ? '微信付款已确认' : '微信付款待确认')
  expect(submitted).toEqual([])
  expect(window.location.search).toBe('')
  if (status === 'PENDING') expect(root.querySelector('button.resume-payment')?.textContent).toContain('继续原订单付款')
})

it('ignores an invalid or ambiguous H5 return identifier', async () => {
  window.history.replaceState(null, '', '/recharge?wechat_order=' + id + '&wechat_order=another-order')
  const root = await mount()
  expect(calls.some(call => call.endsWith('app/stripe/orders/' + id))).toBe(false)
  expect(root.textContent).not.toContain('微信付款已确认')
  expect(submitted).toEqual([])
})
