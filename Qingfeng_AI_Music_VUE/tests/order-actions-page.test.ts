// @vitest-environment jsdom
import {beforeEach,expect,it,vi} from 'vitest'
import {createApp,nextTick} from 'vue'
import CreditsPanel from '../src/modules/identity/components/CreditsPanel.vue'
import {savePendingOrders} from '../src/modules/identity/model/payment-orders'
const state=vi.hoisted(()=>({status:'PENDING',reject:false,review:false,reviewOnAction:false,cancellationRequested:false,legacyReadOnly:false,calls:[] as string[]}))
vi.mock('../src/shared/i18n',async()=>({locale:(await import('vue')).ref('zh'),t:(v:string)=>v}))
vi.mock('../src/shared/identity/account-state',async()=>({accountState:(await import('vue')).ref({authenticated:true})}))
vi.mock('../src/shared/identity/logto-state',async()=>({logtoState:(await import('vue')).ref({authenticated:false})}))
vi.mock('../src/shared/http/api-client',()=>({currentCreatorId:()=> 'owner',ensureCreator:vi.fn(),requestJson:vi.fn(async(path:string,method='GET')=>{
 state.calls.push(method+' '+path)
 const order={orderId:'11111111-1111-4111-8111-111111111111',status:state.status,credits:300,amount:25.90,currency:'USD',paymentReviewRequired:state.review,cancellationRequested:state.cancellationRequested,legacyReadOnly:state.legacyReadOnly,createdAt:'2026-11-09T05:00:00Z'}
 if(path==='app/paypal/orders')return {orders:[order]}
 if(path==='app/payments/orders'||path==='app/stripe/orders')return {orders:[]}
 if(path.endsWith('/close')||path.endsWith('/resume')){
   if(state.reject)throw new Error('approved')
   if(state.reviewOnAction){
     state.review=true
     state.cancellationRequested=path.endsWith('/close')
     return {...order,paymentReviewRequired:true,cancellationRequested:state.cancellationRequested}
   }
   state.status='CANCELLED';return {...order,status:state.status}
 }
 if(path==='app/paypal/orders/11111111-1111-4111-8111-111111111111')return order
 if(path==='app/credits')return {enabled:true,balance:0,musicCost:15}
 if(path.endsWith('/catalog'))return {enabled:false,packages:[]}
 throw new Error(path)
})}))
const settle=async()=>{await new Promise(resolve=>setTimeout(resolve,0));await nextTick()}
beforeEach(()=>{localStorage.clear();state.status='PENDING';state.reject=false;state.review=false;state.reviewOnAction=false;state.cancellationRequested=false;state.legacyReadOnly=false;state.calls=[]})
async function mount(mode?: 'balance' | 'orders'){const root=document.createElement('div'),app=createApp(CreditsPanel,{mode});app.mount(root);await settle();return{root,app}}
it('anchors a visible order card and cancels only through server confirmation',async()=>{
 const {root,app}=await mount();expect(root.querySelector('#payment-orders')).not.toBeNull();expect(root.textContent).toContain('我的订单')
 const cancel=root.querySelector<HTMLButtonElement>('.cancel-order')!;expect(cancel.textContent).toContain('取消订单');cancel.click();await settle();await settle()
 expect(root.textContent).toContain('已取消支付');expect(state.calls).toContain('POST app/paypal/orders/11111111-1111-4111-8111-111111111111/close');expect(state.calls.some(v=>v.includes('/capture'))).toBe(false);app.unmount()
})
it('keeps cancel visible alongside approved recovery and preserves a refused order',async()=>{
 savePendingOrders(localStorage,'owner',['11111111-1111-4111-8111-111111111111'],'paypal-approved');state.reject=true
 const {root,app}=await mount();expect(root.textContent).toContain('重新确认支付');root.querySelector<HTMLButtonElement>('.cancel-order')!.click();await settle();await settle()
 expect(root.textContent).toContain('取消未成功');expect(state.status).toBe('PENDING');expect(state.calls.some(v=>v.includes('/capture'))).toBe(false);app.unmount()
})

it('shows the separate order page, filters closed orders, and expands real order details', async () => {
 const {root,app} = await mount('orders')
 expect(root.querySelector('h1')?.textContent).toBe('我的订单')
 expect(root.querySelector('.order-amount')?.textContent).toContain('USD $25.90')
 expect(root.querySelector('.order-badge')?.textContent).toBe('待支付')
 expect(root.querySelector('.credits-head')).toBeNull()
 root.querySelector<HTMLButtonElement>('.cancel-order')!.click()
 await settle()
 const filters = [...root.querySelectorAll<HTMLButtonElement>('.order-filters button')]
 filters.find(button => button.textContent === '待处理')!.click()
 await nextTick()
 expect(root.querySelector('.orders li')).toBeNull()
 filters.find(button => button.textContent === '已关闭')!.click()
 await nextTick()
 expect(root.querySelector('.order-badge')?.textContent).toBe('已关闭')
 root.querySelector<HTMLButtonElement>('.order-actions button')!.click()
 await nextTick()
 expect(root.querySelector('.order-details')?.textContent).toContain('PayPal')
 expect(root.querySelector('.order-details')?.textContent).toContain('300')
 app.unmount()
})

it('reads the credit balance without loading or reconciling orders on account management', async () => {
 const {root,app} = await mount('balance')
 expect(root.querySelector('.balance strong')?.textContent).toBe('0')
 expect(root.querySelector('.orders')).toBeNull()
 expect(state.calls).toEqual(['GET app/credits'])
 app.unmount()
})


it.each(['取消订单','继续支付'])('shows PayPal review after %s when the provider cannot confirm the order',async action=>{
 state.reviewOnAction=true
 const {root,app}=await mount('orders')
 const buttons=[...root.querySelectorAll<HTMLButtonElement>('.order-actions button')]
 buttons.find(button=>button.textContent===action)!.click()
 await settle();await settle()
 expect(root.querySelector('.order-badge')?.textContent).toBe(action === '取消订单' ? '取消待核对' : '待核对')
 const actions = [...root.querySelectorAll('.order-actions button')].map(button => button.textContent)
 expect(actions).toEqual(action === '取消订单' ? ['刷新状态'] : ['刷新状态','申请取消'])
 expect(state.status).toBe('PENDING')
 expect(state.calls.some(call=>call.endsWith('/capture'))).toBe(false)
 app.unmount()
})

it('suppresses a stored approval action during review and restores actions when verification clears',async()=>{
 state.review=true
 savePendingOrders(localStorage,'owner',['11111111-1111-4111-8111-111111111111'],'paypal-approved')
 const {root,app}=await mount('orders')
 expect(root.querySelector('.order-badge')?.textContent).toBe('待核对')
 expect([...root.querySelectorAll('.order-actions button')].map(button=>button.textContent)).toEqual(['刷新状态','申请取消'])
 expect(root.textContent).not.toContain('重新确认支付')
 state.review=false
 root.querySelector<HTMLButtonElement>('.order-actions button')!.click()
 await settle();await settle()
 expect(root.textContent).toContain('重新确认支付')
 expect(root.querySelector('.cancel-order')).not.toBeNull()
 app.unmount()
})

it('remembers a cancellation request across visits and displays the eventual payment result',async()=>{
 state.review=true;state.reviewOnAction=true
 const first=await mount('orders')
 const request=first.root.querySelector<HTMLButtonElement>('.cancel-order')!
 expect(request.textContent).toBe('申请取消')
 request.click();request.click()
 await settle();await settle()
 expect(first.root.textContent).toContain('取消申请已记录')
 first.app.unmount()
 const second=await mount('orders')
 expect(second.root.querySelector('.order-badge')?.textContent).toBe('取消待核对')
 expect(second.root.querySelector('.cancel-order')).toBeNull()
 state.status='PAID';state.review=false;state.cancellationRequested=false
 second.root.querySelector<HTMLButtonElement>('.order-actions button')!.click()
 await settle();await settle()
 expect(second.root.querySelector('.order-badge')?.textContent).toBe('已完成')
 expect(state.calls.filter(call=>call.endsWith('/close'))).toHaveLength(1)
 expect(state.calls.some(call=>call.endsWith('/capture')||call.endsWith('/resume'))).toBe(false)
 second.app.unmount()
})

it('keeps read-only historical PayPal orders viewable without offering a payment or cancellation',async()=>{
 state.review=true;state.legacyReadOnly=true
 const {root,app}=await mount('orders')
 expect(root.querySelector('.order-actions')?.textContent).toBe('刷新状态')
 expect(state.calls.every(call=>call.startsWith('GET '))).toBe(true)
 app.unmount()
})
