// @vitest-environment jsdom
// Regression coverage for payment/order synchronization. All provider responses are mocked.
import {afterEach, beforeEach, expect, it, vi} from 'vitest'
import {createApp, defineComponent, h, nextTick, type App} from 'vue'
import CreditsPanel from '../src/modules/identity/components/CreditsPanel.vue'
import RechargePage from '../src/modules/identity/pages/RechargePage.vue'
import {requestJson} from '../src/shared/http/api-client'
import {announceCreditsChanged} from '../src/shared/identity/credit-balance'

vi.mock('../src/shared/identity/account-state',async()=>({accountState:(await import('vue')).ref({authenticated:true,name:'Audit'}),refreshAccountState:vi.fn(async()=>{})}))
vi.mock('../src/shared/identity/logto-state',async()=>({logtoState:(await import('vue')).ref({authenticated:false}),refreshLogtoState:vi.fn(async()=>{})}))
vi.mock('../src/modules/identity/api/paypal-sdk',()=>({preparePaypalCheckout:vi.fn(async()=>null)}))
vi.mock('../src/shared/identity/credit-balance',()=>({announceCreditsChanged:vi.fn()}))
vi.mock('../src/shared/http/api-client',()=>({ApiError:class extends Error{},currentCreatorId:()=> 'audit-owner',ensureCreator:vi.fn(async()=>{}),requestJson:vi.fn()}))

const request=vi.mocked(requestJson)
type RequestTail = [method?: string, body?: unknown, timeoutMs?: number, options?: Parameters<typeof requestJson>[4]]
const id='77777777-7777-4777-8777-777777777777'
const date='2026-12-05T00:00:00Z'
let app:App|undefined
let paid=false,refunded=false
const order=()=>({orderId:id,status:paid?'PAID':'PENDING',purchaseKind:'MONTH',paymentMethod:'wechat_pay',credits:100,amount:71.28,currency:'CNY',originalUsdMinor:990,packageId:'wechat-month-basic-wechat_pay',createdAt:date,paymentReviewRequired:refunded,financialState:refunded?'REFUNDED':'PAID',refundMinor:refunded?7128:0})
const bill=()=>({id:'wechat:merchant:live:'+id,kind:'SUBSCRIPTION',plan:'basic',amountMinor:7128,credits:100,currency:'CNY',state:refunded?'REFUNDED':'PAID',startsAt:date,endsAt:'2099-01-01T00:00:00Z',createdAt:date,refundMinor:refunded?7128:0})
const flush=async()=>{for(let i=0;i<12;i++){await Promise.resolve();await nextTick()}}
beforeEach(()=>{
  localStorage.clear();sessionStorage.clear();paid=false;refunded=false
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value:vi.fn()})
  Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value:vi.fn()})
  request.mockImplementation(async(path:string)=>{
    if(path==='app/stripe/orders')return {orders:[order()]}
    if(path==='app/paypal/orders'||path==='app/payments/orders')return {orders:[]}
    if(path===`app/stripe/orders/${id}`)return order()
    if(path.startsWith('app/membership/bills'))return {items:paid && !path.includes('excludeWeChat=true')?[bill()]:[],hasMore:false}
    if(path==='app/credits')return {enabled:true,balance:paid?100:0,musicCost:5}
    if(path.endsWith('/catalog'))return {enabled:false,packages:[]}
    throw new Error('Unmocked audit request: '+path)
  })
})
afterEach(()=>{app?.unmount();app=undefined;request.mockReset();vi.useRealTimers();Object.defineProperty(document,'visibilityState',{configurable:true,value:'visible'})})
async function mountOrders(){const root=document.createElement('div');app=createApp(CreditsPanel,{mode:'orders'});app.mount(root);await flush();return root}

it('keeps the WeChat pending order, balance, and actions visible throughout background verification', async () => {
  vi.useFakeTimers()
  const pack={id:'standard-USD',title:'300 credits',credits:300,amount:25.9,currency:'USD'}
  const original=request.getMockImplementation()!
  let waitForOrder: Promise<void> | undefined
  let readStarted=0
  request.mockImplementation(async (path:string,...args:RequestTail)=>{
    if(path==='app/stripe/membership') return {available:true, provider:'wechat', plan:'basic',
      status:'active', paidUntil:'2099-01-01T00:00:00Z', ...(paid ? {} : {wechatPendingOrderId:id})}
    if(path==='app/stripe/catalog') return {enabled:true,packages:[pack]}
    if(path==='app/credits') return {enabled:true,balance:paid?172:72,musicCost:5}
    if(path===`app/stripe/orders/${id}`) { ++readStarted; await waitForOrder; return order() }
    return original(path,...args)
  })
  const root=document.createElement('div')
  app=createApp(RechargePage,{embedded:true})
  app.component('RouterLink',defineComponent({props:['to'],setup(p,{slots}){return()=>h('a',{href:p.to},slots.default?.())}}))
  app.mount(root); await flush()
  root.querySelectorAll<HTMLButtonElement>('.recharge-tabs button')[1]!.click()
  const pending=()=>root.querySelector('[data-testid="recharge-pending-orders"]')
  const resolve=()=>root.querySelector<HTMLButtonElement>('.resolve-payment')
  const pay=()=>root.querySelector<HTMLButtonElement>('.credit-purchase .pay-button')
  const initialOrder=pending(), initialAction=resolve(), initialUrl=location.href
  expect(initialOrder).not.toBeNull()
  expect(initialAction?.disabled).toBe(false)

  let finishOrder!:()=>void
  const holdNextCheck=()=>{ waitForOrder=new Promise(resolve=>{finishOrder=resolve}) }
  holdNextCheck()
  const previousReads=readStarted
  await vi.advanceTimersByTimeAsync(5000); await flush()
  expect(readStarted).toBeGreaterThan(previousReads)
  expect(pending()).toBe(initialOrder)
  expect(resolve()).toBe(initialAction)
  expect(resolve()?.disabled).toBe(false)
  expect(pay()?.style.display).toBe('none')
  expect(root.querySelector('.recharge-account')?.textContent).toContain('当前积分72')
  expect(location.href).toBe(initialUrl)
  finishOrder(); await flush()
  expect(pending()).toBe(initialOrder)

  holdNextCheck()
  await vi.advanceTimersByTimeAsync(5000); await flush()
  expect(pending()).toBe(initialOrder)
  paid=true
  finishOrder(); await flush()
  expect(pending()).toBeNull()
  expect(resolve()).toBeNull()
  expect(root.querySelector('.recharge-account')?.textContent).toContain('当前积分172')
  expect(announceCreditsChanged).toHaveBeenCalled()
  expect(request.mock.calls.filter(([,method])=>method==='POST')).toEqual([])
})

it('waits for an in-flight background check before starting another purchase', async () => {
  const pack={id:'standard-USD',title:'300 credits',credits:300,amount:25.9,currency:'USD'}
  const original=request.getMockImplementation()!
  let finishHistory!:()=>void
  let holdHistory: Promise<void> | undefined
  request.mockImplementation(async (path:string,...args:RequestTail)=>{
    if(path==='app/stripe/membership') return {available:false,plans:[]}
    if(path==='app/stripe/catalog') return {enabled:true,packages:[pack]}
    if(path==='app/stripe/orders' && args[0]!=='POST') {
      await holdHistory
      return {orders:holdHistory?[order()]:[]}
    }
    return original(path,...args)
  })
  const root=document.createElement('div')
  app=createApp(RechargePage,{embedded:true})
  app.component('RouterLink',defineComponent({props:['to'],setup(p,{slots}){return()=>h('a',{href:p.to},slots.default?.())}}))
  app.mount(root); await flush()
  root.querySelectorAll<HTMLButtonElement>('.recharge-tabs button')[1]!.click()
  const pay=root.querySelector<HTMLButtonElement>('.credit-purchase .pay-button')!
  expect(pay.disabled).toBe(false)
  holdHistory=new Promise(resolve=>{finishHistory=resolve})
  window.dispatchEvent(new Event('focus')); await flush()
  expect(pay.disabled).toBe(false)
  pay.click(); pay.click()
  expect(request.mock.calls.filter(([,method])=>method==='POST')).toEqual([])
  finishHistory(); await flush()
  expect(document.querySelector('[data-testid="payment-guidance"]')?.textContent).toContain(id)
  expect(request.mock.calls.filter(([,method])=>method==='POST')).toEqual([])
})

it('sends the real slider wallet SKU for a CNY quote and labels USD as the catalog price',async()=>{
  paid=true
  const pack={id:'member-pack-v1-1300-r0-USD',title:'100 credits',amount:13,currency:'USD',credits:100}
  const original=request.getMockImplementation()!
  request.mockImplementation(async(path:string,...args:RequestTail)=>{
    if(path==='app/stripe/membership')return {available:true,plans:[],provider:'wechat',plan:'basic',status:'active',paidUntil:'2099-01-01T00:00:00Z'}
    if(path==='app/stripe/catalog')return {enabled:true,memberPacks:true,memberPackSchemaReady:true,customPackV1:{minCents:1300,centsPerCredit:13},packages:[pack],topupPeriod:{reference:'period-a',endsAt:'2099-01-01T00:00:00Z',salesUntil:'2099-01-01T00:00:00Z',canBuy:true,remainderCents:0},paymentMethods:(['card','apple_pay','wechat_pay'] as const).map(id=>({id,enabled:id==='wechat_pay',reason:'',currencies:['USD'],currencyOptions:[{currency:'USD',enabled:true,reason:''}],packages:[pack],requiresCompatibleDevice:id==='apple_pay'}))}
    if(path==='app/wechat/quote')return {quoteId:id,kind:'TOPUP',usdMinor:1300,cnyMinor:9360,credits:100,exchangeRate:7.2,rateAt:date,expiresAt:'2099-01-01T00:00:00Z'}
    return original(path,...args)
  })
  const root=document.createElement('div');app=createApp(RechargePage)
  app.component('RouterLink',defineComponent({props:['to'],setup(p,{slots}){return()=>h('a',{href:p.to},slots.default?.())}}))
  app.mount(root);await flush()
  root.querySelectorAll<HTMLButtonElement>('.recharge-tabs button')[1]!.click();await flush()
  expect(root.querySelector('.summary-total')?.textContent).toContain('商品美元价格')
  expect(root.querySelector('.summary')?.textContent).toContain('CNY')
  expect(root.querySelector('[data-testid="inclusive-price-notice"]')?.textContent).toContain('人民币实付金额')
  root.querySelector<HTMLButtonElement>('.credit-purchase .pay-button')!.click();await flush()
  expect(request).toHaveBeenCalledWith('app/wechat/quote','POST',{kind:'TOPUP',packageId:'member-pack-v1-1300-r0-USD-wechat_pay',periodRef:'period-a'},30000)
  expect(root.querySelector('.wechat-quote')?.textContent).toContain('¥93.60')
})

it('refreshes a pending order after returning from the payment app',async()=>{
  const root=await mountOrders()
  expect(root.querySelector('.order-badge')?.textContent).toBe('待支付')
  const before=request.mock.calls.length
  paid=true
  window.dispatchEvent(new Event('focus'))
  document.dispatchEvent(new Event('visibilitychange'))
  window.dispatchEvent(new Event('qingfeng:credits-changed'))
  await flush()
  expect(request.mock.calls.length).toBeGreaterThan(before)
  expect(root.querySelector('.order-badge')?.textContent).toBe('已完成')
  root.querySelector<HTMLButtonElement>('.order-refresh')!.click();await flush()
  expect(root.querySelector('.order-badge')?.textContent).toBe('已完成')
  expect(root.querySelector('.bill-list')).toBeNull()
})

it('loads older orders after the first fifty without replacing current records',async()=>{
  paid=true
  const original=request.getMockImplementation()!
  request.mockImplementation(async(path:string,...args:RequestTail)=>{
    if(path==='app/stripe/orders')return {orders:[order()],hasMore:true}
    if(path==='app/stripe/orders?page=1')return {orders:[{...order(),orderId:'88888888-8888-4888-8888-888888888888',createdAt:'2026-01-01T00:00:00Z'}],hasMore:false}
    return original(path,...args)
  })
  const root=await mountOrders()
  const more=[...root.querySelectorAll<HTMLButtonElement>('button')].find(b=>b.textContent==='加载更多订单')!
  more.click();await flush()
  expect(root.querySelectorAll('.orders li')).toHaveLength(2)
  expect(request.mock.calls.some(c=>c[0]==='app/stripe/orders?page=1')).toBe(true)
  expect([...root.querySelectorAll('button')].some(b=>b.textContent==='加载更多订单')).toBe(false)
  root.querySelector<HTMLButtonElement>('.order-refresh')!.click();await flush()
  expect(root.querySelectorAll('.orders li')).toHaveLength(2)
})

it('polls pending payments and stops hidden or unmounted pages from reading again',async()=>{
  vi.useFakeTimers()
  const root=await mountOrders()
  paid=true
  await vi.advanceTimersByTimeAsync(5000);await flush()
  expect(root.querySelector('.order-badge')?.textContent).toBe('已完成')
  Object.defineProperty(document,'visibilityState',{configurable:true,value:'hidden'})
  const count=request.mock.calls.length
  window.dispatchEvent(new Event('focus'));await vi.advanceTimersByTimeAsync(60000)
  expect(request.mock.calls.length).toBe(count)
  app!.unmount();app=undefined
  Object.defineProperty(document,'visibilityState',{configurable:true,value:'visible'})
  window.dispatchEvent(new Event('focus'));await vi.advanceTimersByTimeAsync(60000)
  expect(request.mock.calls.length).toBe(count)
})

it('shows a single refunded WeChat purchase and its CNY refund details',async()=>{
  paid=true;refunded=true
  const root=await mountOrders()
  expect(root.querySelector('.bill-list')).toBeNull()
  expect(root.querySelector('.order-badge')?.textContent).toBe('已退款')
  root.querySelector<HTMLButtonElement>('.order-actions button')!.click();await flush()
  expect(root.querySelector('.order-details')?.textContent).toContain('已退款')
  expect(root.querySelector('.order-details')?.textContent).toContain('CNY 71.28')
})

it('refreshes the shared balance when an already paid order later receives a refund',async()=>{
  paid=true
  const root=await mountOrders(), before=vi.mocked(announceCreditsChanged).mock.calls.length
  refunded=true
  window.dispatchEvent(new Event('focus'));await flush()
  expect(root.querySelector('.order-badge')?.textContent).toBe('已退款')
  expect(vi.mocked(announceCreditsChanged).mock.calls.length).toBeGreaterThan(before)
})

it('excludes duplicate WeChat bills and applies the same filter to membership bills',async()=>{
  paid=true
  const root=await mountOrders()
  expect(root.querySelector('.bill-list')).toBeNull()
  expect(root.querySelector('.orders')?.textContent).toContain(id)
  const filter=[...root.querySelectorAll<HTMLButtonElement>('.order-filters button')].find(b=>b.textContent==='待处理')!
  filter.click();await flush()
  expect(root.querySelector('.orders li')).toBeNull()
  expect(root.querySelector('.bill-list')).toBeNull()
  expect(request.mock.calls.some(c=>String(c[0]).includes('excludeWeChat=true&filter=pending'))).toBe(true)
})

it('refreshes membership after order reconciliation even when the initial membership read finished first',async()=>{
  const pack={id:'member-pack-v1-1300-r0-USD',title:'100 credits',amount:13,currency:'USD',credits:100}
  const original=request.getMockImplementation()!
  request.mockImplementation(async(path:string,...args:RequestTail)=>{
    if(path==='app/stripe/membership')return paid
      ? {available:true,provider:'wechat',plans:[],plan:'basic',status:'active',paidUntil:'2099-01-01T00:00:00Z',cancelAtEnd:true}
      : {available:true,plans:[],wechatPendingOrderId:id}
    if(path==='app/stripe/catalog')return {enabled:true,memberPacks:true,memberPackSchemaReady:true,packages:[pack],paymentMethods:(['card','apple_pay','wechat_pay'] as const).map(id=>({id,enabled:id==='wechat_pay',reason:'',currencies:['USD'],currencyOptions:[{currency:'USD',enabled:true,reason:''}],packages:[pack],requiresCompatibleDevice:id==='apple_pay'}))}
    if(path===`app/stripe/orders/${id}`){paid=true;return order()}
    return original(path,...args)
  })
  const root=document.createElement('div')
  app=createApp(RechargePage)
  app.component('RouterLink',defineComponent({props:['to'],setup(p,{slots}){return()=>h('a',{href:p.to},slots.default?.())}}))
  app.mount(root);await flush()
  expect(paid).toBe(true)
  expect(root.querySelector('.account-credits strong')?.textContent).toBe('100')
  expect(root.querySelector('.membership-badge')?.textContent).toBe('基础会员')
  expect(request.mock.calls.filter(c=>c[0]==='app/stripe/membership').length).toBeGreaterThanOrEqual(2)
  const refresh=[...root.querySelectorAll<HTMLButtonElement>('.membership button')].find(b=>b.textContent?.includes('刷新订阅状态'))!
  expect(refresh).toBeDefined()
  refresh.click();await flush()
  expect(root.querySelector('.membership-badge')?.textContent).toBe('基础会员')
})

it('queues a fresh membership read when the initial snapshot is still in flight at settlement',async()=>{
  const original=request.getMockImplementation()!
  let initial=true, release!: (value: unknown) => void
  request.mockImplementation(async(path:string,...args:RequestTail)=>{
    if(path==='app/stripe/membership') {
      if(initial) { initial=false;return new Promise(resolve=>{release=resolve}) }
      return {available:true,plans:[],provider:'wechat',plan:'basic',status:'active',paidUntil:'2099-01-01T00:00:00Z'}
    }
    if(path==='app/stripe/catalog')return {enabled:true,packages:[]}
    if(path===`app/stripe/orders/${id}`){paid=true;return order()}
    return original(path,...args)
  })
  const root=document.createElement('div');app=createApp(RechargePage)
  app.component('RouterLink',defineComponent({props:['to'],setup(p,{slots}){return()=>h('a',{href:p.to},slots.default?.())}}))
  app.mount(root);await flush()
  expect(paid).toBe(true)
  release({available:true,plans:[]});await flush()
  expect(root.querySelector('.membership-badge')?.textContent).toBe('基础会员')
  expect(root.querySelector('.account-credits strong')?.textContent).toBe('100')
})
