// @vitest-environment jsdom
import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import MonthlyMembership from '../src/modules/identity/pages/MonthlyMembership.vue'
import { requestJson } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'

vi.mock('../src/shared/http/api-client', () => ({ requestJson: vi.fn() }))
const request = vi.mocked(requestJson)
const settle = async () => { await Promise.resolve(); await nextTick() }
const originalShowModal = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, 'showModal')
const originalClose = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, 'close')
beforeEach(() => {
  sessionStorage.clear()
  setLocale('zh-CN')
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {configurable: true, value() { this.open = true }})
  Object.defineProperty(HTMLDialogElement.prototype, 'close', {configurable: true, value() { this.open = false; this.dispatchEvent(new Event('close')) }})
})

it('checks price readiness and shows a disabled card channel without losing the paid membership',async()=>{
  const current={available:false,plan:'basic',paidUntil:'2027-01-03T00:00:00Z',
    pricing:{ready:false,needsCheck:true,reason:'PRICING_UNCONFIRMED'},paymentMethods:[{id:'card',enabled:false}]}
  request.mockResolvedValueOnce(current).mockResolvedValueOnce({...current,pricing:{ready:false,needsCheck:false,reason:'PRICING_UNAVAILABLE'}})
  const state=vi.fn(),root=document.createElement('div'),app=createApp(MonthlyMembership,{onState:state})
  app.mount(root);await settle();await settle()
  expect(request.mock.calls).toEqual([['app/stripe/membership'],['app/stripe/membership/pricing/check','POST',undefined,30000]])
  expect(root.querySelector('[data-testid="pricing-unavailable"]')?.textContent).toContain('银行卡及 Apple Pay 订阅暂未开放')
  expect(state).toHaveBeenLastCalledWith(expect.objectContaining({paidUntil:current.paidUntil,planLabel:'基础'}))
  app.unmount()
})

it.each(['CLOSED','CANCEL_REQUESTED','PAID'] as const)('cancels a saved legacy upgrade once and handles %s safely',async result=>{
  const offer={plan:'standard',amountMinor:1920,credits:200,monthlyMinor:2590,monthlyCredits:300,
    periodRef:'paid-period',fromPlan:'basic',endsAt:'2027-01-03T00:00:00Z'}
  const current={available:true,plan:'basic',paidUntil:offer.endsAt,upgrade:{available:true,offers:[],pending:true,
    pendingUpgradeId:'55555555-5555-4555-8555-555555555555',legacyPending:true,pendingOffer:offer}}
  request.mockResolvedValueOnce(current)
  let finish!:(value:unknown)=>void
  request.mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  expect(root.textContent).toContain('使用旧报价')
  expect(root.textContent).not.toContain('继续升级付款')
  root.querySelector<HTMLButtonElement>('[data-testid="cancel-upgrade"]')!.click()
  root.querySelector<HTMLButtonElement>('[data-testid="cancel-upgrade"]')!.click();await settle()
  expect(request.mock.calls.filter(c=>String(c[0]).endsWith('/cancel'))).toHaveLength(1)
  finish({result:{state:result},membership:result==='CANCEL_REQUESTED'
    ? {...current,upgrade:{...current.upgrade,cancelling:true}}
    : {...current,plan:result==='PAID'?'standard':'basic',upgrade:{available:true,offers:[],pending:false}}})
  await settle();await settle()
  expect(root.textContent).toContain(result==='CLOSED'?'原升级订单已取消':result==='PAID'?'升级权益已保留':'取消正在核对')
  expect(!!root.querySelector('[data-testid="cancel-upgrade"]')).toBe(result==='CANCEL_REQUESTED')
  app.unmount()
})
afterEach(() => {
  sessionStorage.clear()
  request.mockReset(); history.replaceState({}, '', '/')
  if (originalShowModal) Object.defineProperty(HTMLDialogElement.prototype, 'showModal', originalShowModal)
  else delete (HTMLDialogElement.prototype as Partial<HTMLDialogElement>).showModal
  if (originalClose) Object.defineProperty(HTMLDialogElement.prototype, 'close', originalClose)
  else delete (HTMLDialogElement.prototype as Partial<HTMLDialogElement>).close
})

const cancelledPayPalId='12345678-1234-4234-8234-123456789abc'
const reopenedCatalog={available:true,plans:[{code:'basic',priceMinor:990,credits:100},{code:'standard',priceMinor:2590,credits:300},{code:'premium',priceMinor:4990,credits:700}],
  paymentMethods:[{id:'paypal',enabled:true},{id:'card',enabled:true}],cancelledPayPalCheckoutId:cancelledPayPalId}
const cancellablePayPal={...reopenedCatalog,provider:'paypal',status:'cancel_requested',plan:'standard',pendingCheckoutId:cancelledPayPalId,
  canResumeCheckout:true,canCancelPurchase:true,merchantActivation:true,paymentMethod:'paypal',cancellationReason:'PAYPAL_APPROVAL_PENDING'}
async function settleReturn() {for(let i=0;i<7;i++)await settle()}

it.each(['closed','paid'] as const)('guides a replacement membership purchase when the old order is %s', async outcome => {
  const paid = {...reopenedCatalog, plan:'standard', status:'active', paidUntil:'2027-01-03T00:00:00Z'}
  request.mockResolvedValueOnce(cancellablePayPal)
    .mockResolvedValueOnce({cancelled:outcome==='closed', membership:outcome==='closed'?reopenedCatalog:paid})
  const root=document.createElement('div'), app=createApp(MonthlyMembership)
  app.mount(root); await settleReturn()
  root.querySelector<HTMLButtonElement>('[data-testid="change-membership-plan"]')!.click()
  await settle()
  const guidance=document.querySelector<HTMLElement>('[data-testid="payment-guidance"]')!
  expect(guidance.tagName).toBe('SECTION')
  expect(guidance.textContent).toContain('原订单')
  const choose = (label: string) => [...guidance.querySelectorAll('button')].find(button => button.textContent?.trim().startsWith(label))!.click()
  choose('进阶'); await settle()
  choose('银行卡'); await settle()
  guidance.querySelector<HTMLButtonElement>('[data-testid="replace-membership-order"]')!.click()
  await settleReturn()
  expect(request.mock.calls).toEqual([['app/stripe/membership'],
    [`app/paypal/membership/checkout/${cancelledPayPalId}/cancel`, 'POST', undefined, 30000]])
  if (outcome==='closed') {
    const checkout=root.querySelector<HTMLDialogElement>('.payment-dialog')
    expect(checkout?.open).toBe(true)
    expect(checkout?.textContent).toContain('进阶')
    expect(checkout?.querySelector<HTMLInputElement>('input[value="card"]')?.checked).toBe(true)
    expect(document.querySelector('[data-testid="payment-guidance"]')).toBeNull()
  } else {
    expect(guidance.textContent).toContain('原订单已付款')
    expect(root.querySelector('.payment-dialog')).toBeNull()
  }
  app.unmount()
})

it('explains a lower plan selection while the highest tier is already active', async () => {
  request.mockResolvedValueOnce({...reopenedCatalog, plan:'premium', status:'active', canStop:true, paidUntil:'2027-01-03T00:00:00Z'})
  const root=document.createElement('div'), app=createApp(MonthlyMembership)
  app.mount(root); await settleReturn()
  root.querySelector<HTMLButtonElement>('[data-testid="view-other-membership-plans"]')!.click()
  await settle()
  const guidance=document.querySelector<HTMLElement>('[data-testid="payment-guidance"]')!
  ;[...guidance.querySelectorAll('button')].find(button => button.textContent?.trim().startsWith('基础'))!.click()
  await settle()
  expect(guidance.textContent).toContain('已付周期结束后可以重新选择套餐')
  expect(guidance.textContent).toContain('管理续费')
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it.each(['zh-CN','en'] as const)('cancels a stuck PayPal purchase and restores all tiers and payment choices (%s)',async lang=>{
  setLocale(lang)
  request.mockResolvedValueOnce(cancellablePayPal).mockResolvedValueOnce({cancelled:true,membership:reopenedCatalog})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  const cancel=root.querySelector<HTMLButtonElement>('[data-testid="cancel-membership-purchase"]')!
  expect(cancel).not.toBeNull();cancel.click();cancel.click();await settleReturn()
  expect(request.mock.calls.filter(c=>String(c[0]).endsWith('/cancel'))).toEqual([[`app/paypal/membership/checkout/${cancelledPayPalId}/cancel`,'POST',undefined,30000]])
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(3)
  expect(root.querySelector('[data-testid="purchase-cancelled"]')).not.toBeNull()
  expect(root.querySelector('[data-testid="cancel-membership-purchase"]')).toBeNull()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settleReturn()
  expect(root.querySelector<HTMLFieldSetElement>('.subscription-methods')!.disabled).toBe(false)
  app.unmount()
})

it.each(['cancel-return','browser-back'] as const)('ends an unfinished PayPal purchase after %s without asking for payment approval',async source=>{
  if(source==='cancel-return')history.replaceState({},'',`/recharge?membership=cancel&membership_checkout=${cancelledPayPalId}`)
  sessionStorage.setItem('qf.paypal.membership.checkout',cancelledPayPalId)
  request.mockResolvedValueOnce(cancellablePayPal).mockResolvedValueOnce({cancelled:true,membership:reopenedCatalog})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(request.mock.calls[1]).toEqual([`app/paypal/membership/checkout/${cancelledPayPalId}/cancel`,'POST',undefined,30000])
  expect(request.mock.calls.some(c=>String(c[0]).endsWith('/complete'))).toBe(false)
  expect(sessionStorage.getItem('qf.paypal.membership.checkout')).toBeNull()
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(3)
  expect(window.location.search).toBe('')
  app.unmount()
})

it('completes the returned original subscription instead of creating a replacement contract',async()=>{
  history.replaceState({},'',`/recharge?membership=return&membership_checkout=${cancelledPayPalId}&subscription_id=I-UNTRUSTED&keep=yes#plans`)
  request.mockResolvedValueOnce(cancellablePayPal).mockResolvedValueOnce({...reopenedCatalog,provider:'paypal',plan:'standard',status:'active',paidUntil:'2027-01-05T00:00:00Z'})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(request.mock.calls[1]).toEqual([`app/paypal/membership/checkout/${cancelledPayPalId}/complete`,'POST',undefined,30000])
  expect(request.mock.calls.some(c=>c[0]==='app/paypal/membership/checkout')).toBe(false)
  expect(window.location.search).toBe('?keep=yes');expect(window.location.hash).toBe('#plans')
  app.unmount()
})

it('a late cancellation return for an old PayPal order never cancels a newer Stripe order',async()=>{
  history.replaceState({},'',`/recharge?membership=cancel&membership_checkout=${cancelledPayPalId}`)
  const newer={...reopenedCatalog,provider:'stripe',status:'open',plan:'basic',paymentMethod:'card',pendingCheckoutId:'newer-stripe'}
  request.mockResolvedValueOnce(newer).mockResolvedValueOnce({cancelled:true,membership:newer})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(request.mock.calls[1]).toEqual([`app/paypal/membership/checkout/${cancelledPayPalId}/cancel`,'POST',undefined,30000])
  expect(request.mock.calls.some(c=>String(c[0]).includes('/newer-stripe/cancel'))).toBe(false)
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(1)
  app.unmount()
})

it('a browser marker belonging to another purchase never cancels the current order',async()=>{
  sessionStorage.setItem('qf.paypal.membership.checkout','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')
  request.mockResolvedValueOnce(cancellablePayPal)
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  expect(sessionStorage.getItem('qf.paypal.membership.checkout')).toBeNull()
  app.unmount()
})

it('preserves already-paid membership when payment wins a cancellation race',async()=>{
  request.mockResolvedValueOnce(cancellablePayPal).mockResolvedValueOnce({cancelled:false,membership:{...reopenedCatalog,provider:'paypal',status:'active',plan:'standard',paidUntil:'2027-01-05T00:00:00Z'}})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn();root.querySelector<HTMLButtonElement>('[data-testid="cancel-membership-purchase"]')!.click();await settleReturn()
  expect(root.textContent).toContain('已保留原有权益')
  expect(root.querySelector('[data-testid="purchase-cancelled"]')).toBeNull()
  app.unmount()
})

it('keeps cancelled purchases out of pending state across reload while showing a late refund',async()=>{
  request.mockResolvedValueOnce({...reopenedCatalog,paypalRefundPending:true})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(root.querySelector('[data-testid="paypal-refund-pending"]')?.textContent).toContain('原路退款')
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(3)
  expect(root.querySelector('[data-testid="cancel-membership-purchase"]')).toBeNull()
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it('keeps cancellation available for an unconfirmed controlled creation without offering a new payment',async()=>{
  request.mockResolvedValueOnce({...cancellablePayPal,status:'review_required',needsReview:true,canResumeCheckout:false})
    .mockResolvedValueOnce({cancelled:true,membership:reopenedCatalog})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn()
  expect(root.querySelector('.subscribe-button')).toBeNull()
  root.querySelector<HTMLButtonElement>('[data-testid="cancel-membership-purchase"]')!.click();await settleReturn()
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(3)
  app.unmount()
})

it('retries an unfinished contract creation through its original create operation instead of an invalid resume',async()=>{
  request.mockResolvedValueOnce({...cancellablePayPal,status:'creating',canResumeCheckout:false})
    .mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn();root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settleReturn()
  root.querySelector<HTMLButtonElement>('.payment-confirm')!.click();await settleReturn()
  expect(request.mock.calls[1]).toEqual(['app/paypal/membership/checkout','POST',{plan:'standard'},30000])
  app.unmount()
})

it('lets an approved legacy purchase be cancelled without offering another approval or activation',async()=>{
  request.mockResolvedValueOnce({...cancellablePayPal,status:'processing',canResumeCheckout:false,merchantActivation:false,canConfirmPurchase:false})
    .mockResolvedValueOnce({cancelled:true,membership:reopenedCatalog})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settleReturn();expect(root.querySelector('.subscribe-button')).toBeNull()
  root.querySelector<HTMLButtonElement>('[data-testid="cancel-membership-purchase"]')!.click();await settleReturn()
  expect(root.querySelectorAll('.membership-plan')).toHaveLength(3)
  expect(request.mock.calls[1]?.[0]).toBe(`app/paypal/membership/checkout/${cancelledPayPalId}/cancel`)
  app.unmount()
})

it.each(['zh-CN','en'] as const)('resumes a saved checkout while new catalog purchases are unavailable (%s)',async lang=>{
  setLocale(lang)
  request.mockResolvedValueOnce({available:false,status:'open',plan:'basic',pendingCheckoutId:'saved',paymentMethod:'card',
    plans:[{code:'basic',priceMinor:990,credits:100}],pricing:{ready:false,needsCheck:false,reason:'PRICING_UNAVAILABLE'},
    paymentMethods:[{id:'card',enabled:false}]})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  const button=root.querySelector<HTMLButtonElement>('.subscribe-button')!
  expect(button).not.toBeNull();expect(button.disabled).toBe(false)
  button.click();await settle()
  expect(root.querySelector<HTMLDialogElement>('.payment-dialog')?.open).toBe(true)
  expect(root.querySelector('fieldset')?.disabled).toBe(true)
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  const confirm=root.querySelector<HTMLButtonElement>('.payment-confirm')!
  expect(confirm.disabled).toBe(false)
  confirm.click();confirm.click();await settle()
  expect(request.mock.calls.filter(call=>call[0]==='app/stripe/membership/checkout')).toEqual([
    ['app/stripe/membership/checkout','POST',{plan:'basic',paymentMethod:'card'},30000],
  ])
  expect(root.querySelector('[data-testid="pricing-unavailable"]')).toBeNull()
  app.unmount()
})

const monthlyPlans = [
  {code:'basic',priceMinor:990,credits:100},
  {code:'standard',priceMinor:2590,credits:300},
  {code:'premium',priceMinor:4990,credits:700},
]
const annualPlans = [
  {code:'basic-annual',priceMinor:9504,credits:100},
  {code:'standard-annual',priceMinor:24864,credits:300},
  {code:'premium-annual',priceMinor:47904,credits:700},
]

it.each(['zh-CN','en'] as const)('checks out annual PayPal through the direct endpoint even when Stripe annual sales are off (%s)', async language => {
  setLocale(language)
  request.mockResolvedValueOnce({available:true,annualAvailable:true,plans:monthlyPlans,annualPlans,
    pricing:{ready:true,needsCheck:false,reason:''},annualPricing:{ready:false,needsCheck:false,reason:'SALES_DISABLED'},
    paymentMethods:[{id:'card',enabled:true},{id:'paypal',enabled:true}],
    annualPaymentMethods:[{id:'card',enabled:false},{id:'apple_pay',enabled:false},{id:'paypal',enabled:true}]})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  try {
    root.querySelectorAll<HTMLButtonElement>('.billing-options button')[1]!.click();await settle()
    expect(root.querySelector('.featured .membership-price')?.textContent).toContain('248.64')
    root.querySelector<HTMLButtonElement>('.featured .subscribe-button')!.click();await settle()
    const dialog=root.querySelector<HTMLDialogElement>('.payment-dialog')!
    expect(dialog.open).toBe(true)
    const paypal=dialog.querySelector<HTMLInputElement>('input[value="paypal"]')!
    expect(paypal.disabled).toBe(false);expect(paypal.checked).toBe(true)
    expect(dialog.querySelector<HTMLInputElement>('input[value="card"]')?.disabled).toBe(true)
    expect(dialog.querySelector('.payment-plan-cycle')?.textContent).toContain(language==='en'?'Annual renewal':'连续包年')
    expect(dialog.querySelector('input[value="wechat_pay"]')).toBeNull()
    dialog.querySelector<HTMLButtonElement>('.payment-confirm')!.click();await settle()
    expect(request.mock.calls[1]).toEqual(['app/paypal/membership/checkout','POST',{plan:'standard-annual'},30000])
    expect(request.mock.calls.filter(call=>call[0]==='app/stripe/membership/checkout')).toHaveLength(0)
  } finally {app.unmount()}
})

it('restores an abandoned unapproved PayPal checkout and resumes its original contract',async()=>{
  const current={available:true,provider:'paypal',status:'cancel_requested',plan:'basic',pendingCheckoutId:'original-paypal',
    canResumeCheckout:true,cancellationReason:'PAYPAL_APPROVAL_PENDING',paymentMethod:'paypal',plans:monthlyPlans,
    paymentMethods:[{id:'paypal',enabled:true},{id:'card',enabled:true}]}
  request.mockResolvedValueOnce(current).mockResolvedValueOnce(current).mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  try {
    expect(root.querySelector('.current-label')?.textContent).toBe('未完成的订阅订单')
    expect(root.querySelector('.membership-current')?.textContent).not.toContain('正在核对取消结果')
    const refresh=[...root.querySelectorAll<HTMLButtonElement>('button')].find(b=>b.textContent==='刷新 PayPal 付款状态')!
    refresh.click();await settle()
    expect(request.mock.calls[1]).toEqual(['app/paypal/membership/checkout/original-paypal/refresh','POST',undefined,30000])
    root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settle()
    const dialog=root.querySelector<HTMLDialogElement>('.payment-dialog')!
    expect(dialog.open).toBe(true)
    expect(dialog.querySelector<HTMLFieldSetElement>('fieldset')?.disabled).toBe(true)
    dialog.querySelector<HTMLButtonElement>('.payment-confirm')!.click();await settle()
    expect(request.mock.calls[2]).toEqual(['app/paypal/membership/checkout/original-paypal/resume','POST',{plan:'basic'},30000])
    expect(request.mock.calls.some(call=>call[0]==='app/paypal/membership/checkout')).toBe(false)
  } finally {app.unmount()}
})

it('keeps a saved PayPal annual checkout resumable when annual sales are disabled',async()=>{
  request.mockResolvedValueOnce({available:false,annualAvailable:false,status:'open',plan:'basic-annual',provider:'paypal',
    pendingCheckoutId:'saved-paypal-year',paymentMethod:'paypal',plans:monthlyPlans,annualPlans,
    annualPaymentMethods:[{id:'paypal',enabled:false}]})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  try {
    root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settle()
    const dialog=root.querySelector<HTMLDialogElement>('.payment-dialog')!
    expect(dialog.open).toBe(true)
    expect(dialog.querySelector<HTMLInputElement>('input[value="paypal"]')?.checked).toBe(true)
    expect(dialog.querySelector<HTMLButtonElement>('.payment-confirm')?.disabled).toBe(false)
    dialog.querySelector<HTMLButtonElement>('.payment-confirm')!.click();await settle()
    expect(request.mock.calls[1]).toEqual(['app/paypal/membership/checkout','POST',{plan:'basic-annual'},30000])
  } finally {app.unmount()}
})

it('shows the three annual totals and submits the selected annual plan through Stripe', async () => {
  const catalog = {available:true,annualAvailable:false,plans:monthlyPlans,annualPlans,
    annualPricing:{ready:false,needsCheck:true,reason:'PRICING_UNCONFIRMED'},
    paymentMethods:[{id:'card',enabled:true},{id:'paypal',enabled:true}]}
  request.mockResolvedValueOnce(catalog).mockResolvedValueOnce(catalog)
    .mockResolvedValueOnce({...catalog,annualAvailable:true,annualPricing:{ready:true,needsCheck:false,reason:''},
      annualPaymentMethods:[{id:'card',enabled:true}]})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root)
  try {
    await settle()
    const prices = () => [...root.querySelectorAll('.membership-price strong')].map(node => node.textContent)
    expect(prices()).toEqual(['9.90','25.90','49.90'])
    root.querySelectorAll<HTMLButtonElement>('.billing-options button')[1]!.click()
    await vi.waitFor(() => expect(root.querySelector<HTMLButtonElement>('.featured .subscribe-button')?.disabled).toBe(false))
    expect(request.mock.calls[2]).toEqual(['app/stripe/membership/pricing/check?annual=true','POST',undefined,30000])
    expect(prices()).toEqual(['95.04','248.64','479.04'])
    expect([...root.querySelectorAll('.monthly-credits strong')].map(node => node.textContent)).toEqual(['100','300','700'])
    expect(root.textContent).toContain('一次性支付全年费用')
    setLocale('en')
    await settle()
    expect(root.querySelector('.featured .membership-price')?.textContent).toContain('/ year')
    root.querySelector<HTMLButtonElement>('.featured .subscribe-button')!.click()
    await settle()
    expect(root.querySelector<HTMLDialogElement>('.payment-dialog')?.open).toBe(true)
    expect(root.querySelector<HTMLInputElement>('input[value="paypal"]')?.disabled).toBe(true)
    expect(root.querySelector('input[value="wechat_pay"]')).toBeNull()
    expect(root.querySelector('.payment-plan-price')?.textContent).toContain('248.64')
    expect(root.querySelector('.payment-plan-price')?.textContent).toContain('/ year')
    expect(request.mock.calls).toHaveLength(3)
    root.querySelector<HTMLButtonElement>('.payment-confirm')!.click()
    await settle()
    expect(request.mock.calls[3]).toEqual(['app/stripe/membership/checkout','POST',
      {plan:'standard-annual',paymentMethod:'card'},30000])
  } finally { app.unmount() }
})

it('keeps a pending annual checkout on its saved tier and billing interval', async () => {
  request.mockResolvedValueOnce({available:false,annualAvailable:false,plan:'premium-annual',status:'open',
    pendingCheckoutId:'saved',paymentMethod:'apple_pay',plans:monthlyPlans,annualPlans,
    annualPaymentMethods:[{id:'apple_pay',enabled:false}]})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root)
  try {
    await settle()
    expect(root.querySelectorAll('.membership-plan')).toHaveLength(1)
    expect(root.querySelector('.membership-price')?.textContent).toContain('479.04')
    expect(root.querySelector<HTMLButtonElement>('.billing-options button[aria-pressed=true]')?.disabled).toBe(true)
    root.querySelector<HTMLButtonElement>('.subscribe-button')!.click()
    await settle()
    expect(root.querySelector<HTMLDialogElement>('.payment-dialog')?.open).toBe(true)
    expect(root.querySelector<HTMLInputElement>('input[value="apple_pay"]')?.checked).toBe(true)
    root.querySelector<HTMLButtonElement>('.payment-confirm')!.click()
    await settle()
    expect(request.mock.calls[1]).toEqual(['app/stripe/membership/checkout','POST',
      {plan:'premium-annual',paymentMethod:'apple_pay'},30000])
  } finally { app.unmount() }
})

it.each(['paypal','apple_pay'] as const)('submits the selected %s subscription method once and shows the wallet guidance', async method => {
  request.mockResolvedValueOnce({available:true,plans:[{code:'basic',priceMinor:990,credits:100}],
    paymentMethods:['card','apple_pay','paypal'].map(id=>({id,enabled:true}))})
  request.mockImplementationOnce(()=>new Promise(()=>{}))
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  expect(root.querySelector('.subscription-methods')).toBeNull()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settle()
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  const radio=root.querySelector<HTMLInputElement>(`input[value="${method}"]`)!
  radio.checked=true;radio.dispatchEvent(new Event('change',{bubbles:true}));await settle()
  expect(root.querySelector('.subscription-method-list .selected strong')?.textContent).toContain(method==='paypal'?'PayPal':'Apple Pay')
  const buy=root.querySelector<HTMLButtonElement>('.payment-confirm')!
  buy.click();buy.click();await settle()
  expect(request.mock.calls.filter(call=>call[0].endsWith('/membership/checkout'))).toEqual([
    [method==='paypal'?'app/paypal/membership/checkout':'app/stripe/membership/checkout','POST',method==='paypal'?{plan:'basic'}:{plan:'basic',paymentMethod:method},30000],
  ])
  expect(root.querySelector('fieldset')?.disabled).toBe(true)
  app.unmount()
})

it('shows unavailable PayPal without allowing selection, and omits WeChat subscriptions', async () => {
  request.mockResolvedValue({available:true,plans:[{code:'basic',priceMinor:990,credits:100}],paymentMethods:[
    {id:'card',enabled:true},{id:'apple_pay',enabled:true},{id:'paypal',enabled:false,reason:'RECURRING_NOT_ENABLED'},
  ]})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settle()
  expect(root.querySelectorAll('.subscription-method-list input')).toHaveLength(3)
  expect(root.querySelector<HTMLInputElement>('input[value="paypal"]')?.disabled).toBe(true)
  expect(root.querySelector<HTMLInputElement>('input[value="card"]')?.checked).toBe(true)
  expect(root.querySelector('.subscription-methods')?.textContent).not.toContain('微信')
  app.unmount()
})

it('locks a pending PayPal order to its saved method even when new PayPal subscriptions are paused', async () => {
  request.mockResolvedValue({available:true,plan:'basic',status:'open',pendingCheckoutId:'saved',paymentMethod:'paypal',
    plans:[{code:'basic',priceMinor:990,credits:100}],paymentMethods:[{id:'card',enabled:true},{id:'paypal',enabled:false}]})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  root.querySelector<HTMLButtonElement>('.subscribe-button')!.click();await settle()
  expect(root.querySelector<HTMLInputElement>('input[value="paypal"]')?.checked).toBe(true)
  expect(root.querySelector('fieldset')?.disabled).toBe(true)
  expect(root.querySelector<HTMLButtonElement>('.subscribe-button')?.disabled).toBe(false)
  expect(root.textContent).toContain('先取消该笔待付订单')
  app.unmount()
})

it('cancels and stops renewal through the direct PayPal provider without opening Stripe billing', async () => {
  const pending={available:true,provider:'paypal',plan:'basic',status:'open',pendingCheckoutId:'saved',paymentMethod:'paypal',plans:[{code:'basic',priceMinor:990,credits:100}]}
  request.mockResolvedValueOnce(pending).mockResolvedValueOnce({cancelled:true,membership:{available:true,plans:pending.plans}})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  Array.from(root.querySelectorAll('button')).find(b=>b.textContent?.trim()==='取消订单')!.click();await settle()
  expect(request.mock.calls[1]?.slice(0,2)).toEqual(['app/paypal/membership/checkout/saved/cancel','POST'])
  app.unmount();request.mockReset()
  request.mockResolvedValueOnce({available:true,provider:'paypal',plan:'basic',status:'active',paidUntil:'2027-01-03T00:00:00Z',canStop:true})
    .mockResolvedValueOnce({available:true,provider:'paypal',plan:'basic',status:'active',paidUntil:'2027-01-03T00:00:00Z',cancelAtEnd:true})
  const root2=document.createElement('div'),app2=createApp(MonthlyMembership)
  app2.mount(root2);await settle()
  Array.from(root2.querySelectorAll('button')).find(b=>b.textContent?.trim()==='关闭自动续费')!.click();await settle()
  expect(request.mock.calls[1]?.slice(0,2)).toEqual(['app/paypal/membership/stop-renewal','POST'])
  expect(root2.textContent).toContain('已关闭自动续费');app2.unmount()
})

it('confirms the $16 upgrade, sends server period identifiers once and refreshes the member tier', async () => {
  const show = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, 'showModal')
  const close = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, 'close')
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {configurable: true, value() { this.open = true }})
  Object.defineProperty(HTMLDialogElement.prototype, 'close', {configurable: true, value() { this.open = false; this.dispatchEvent(new Event('close')) }})
  const offer = {plan:'standard',amountMinor:1600,credits:200,monthlyMinor:2590,monthlyCredits:300,
    periodRef:'invoice-current',fromPlan:'basic',endsAt:'2027-01-03T00:00:00Z'}
  request.mockResolvedValueOnce({available:true,plan:'basic',paidUntil:offer.endsAt,upgrade:{available:true,offers:[offer],pending:false}})
  request.mockResolvedValueOnce({amountMinor:1600,baseAmountMinor:1600,taxMinor:267,taxIncluded:true})
  let finish!: (value: unknown) => void
  request.mockImplementationOnce(() => new Promise(resolve => { finish=resolve }))
  request.mockResolvedValueOnce({available:true,plan:'standard',paidUntil:offer.endsAt,upgrade:{available:true,offers:[],pending:false}})
  const paid=vi.fn(), root=document.createElement('div'), app=createApp(MonthlyMembership,{onPaid:paid})
  app.mount(root)
  try {
    await settle()
    paid.mockClear()
    root.querySelector<HTMLButtonElement>('.member-choices button')!.click();await settle()
    root.querySelector<HTMLButtonElement>('.upgrade-options button')!.click()
    await settle()
    expect(root.querySelector('dialog')?.textContent).toContain('16.00')
    expect(root.querySelector('dialog')?.textContent).toContain('200')
    expect(root.querySelector('dialog')?.textContent).toContain('25.90')
    await settle(); await settle()
    expect(root.querySelector('dialog')?.textContent).toContain('其中税额（已包含）')
    const pay=root.querySelector<HTMLButtonElement>('.upgrade-pay')!
    pay.click();pay.click()
    await settle()
    expect(request.mock.calls.filter(call=>call[0]==='app/stripe/membership/upgrade')).toEqual([
      ['app/stripe/membership/upgrade','POST',{plan:'standard',periodRef:'invoice-current',fromPlan:'basic',amountMinor:1600},30000],
    ])
    finish({state:'PAID'})
    await Promise.resolve();await settle();await settle()
    expect(root.textContent).toContain('会员已升级')
    expect(paid).toHaveBeenCalledTimes(1)
  } finally {
    app.unmount()
    if(show) Object.defineProperty(HTMLDialogElement.prototype,'showModal',show)
    else delete (HTMLDialogElement.prototype as Partial<HTMLDialogElement>).showModal
    if(close) Object.defineProperty(HTMLDialogElement.prototype,'close',close)
    else delete (HTMLDialogElement.prototype as Partial<HTMLDialogElement>).close
  }
})

it('does not enable a new upgrade payment for an older server quote without an inclusive policy',async()=>{
  const previous=Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype,'showModal')
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value(){this.open=true}})
  const offer={plan:'standard',amountMinor:1600,credits:200,monthlyMinor:2590,monthlyCredits:300,
    periodRef:'period',fromPlan:'basic',endsAt:'2027-01-03T00:00:00Z'}
  request.mockResolvedValueOnce({available:true,plan:'basic',paidUntil:offer.endsAt,upgrade:{available:true,offers:[offer],pending:false}})
    .mockResolvedValueOnce({amountMinor:1600,baseAmountMinor:1600,taxMinor:0})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  try {
    app.mount(root);await settle();root.querySelector<HTMLButtonElement>('.member-choices button')!.click();await settle()
    root.querySelector<HTMLButtonElement>('.upgrade-options button')!.click()
    await settle();await settle()
    expect(root.querySelector<HTMLButtonElement>('.upgrade-pay')?.disabled).toBe(true)
    expect(request.mock.calls.some(c=>c[0]==='app/stripe/membership/upgrade')).toBe(false)
  } finally {
    app.unmount()
    if(previous)Object.defineProperty(HTMLDialogElement.prototype,'showModal',previous)
    else delete (HTMLDialogElement.prototype as Partial<HTMLDialogElement>).showModal
  }
})

it('shows the quoted monthly plans with actual member permissions and download charges', async () => {
  request.mockResolvedValue({ available: true, plans: [
    {code: 'basic', priceMinor: 1290, credits: 120},
    {code: 'standard', priceMinor: 2890, credits: 320},
    {code: 'premium', priceMinor: 5290, credits: 720},
  ] })
  const root = document.createElement('div'), app = createApp(MonthlyMembership, {downloadCost: 19})
  app.mount(root)
  await settle()
  const cards = [...root.querySelectorAll('.membership-plan')]
  expect(cards).toHaveLength(3)
  expect(cards[0]?.textContent).toContain('12.90')
  expect(cards[0]?.textContent).toContain('120')
  expect(cards[1]?.classList.contains('featured')).toBe(true)
  for (const card of cards) {
    expect(card.textContent).toContain('音乐调整与歌词修改')
    expect(card.textContent).toContain('19 积分 / 首')
    expect(card.textContent).toContain('会员积分加购')
  }
  expect(root.textContent).toContain('按月自动续费')
  expect(root.textContent).toContain('付费周期结束时清零')
  expect(root.textContent).toContain('已含适用税费')
  expect(root.textContent).toContain('支付渠道手续费由我们承担')
  expect(root.textContent).not.toContain('购买 1 年')
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it('shows an administrative time-only membership gift without offering automatic renewal', async () => {
  request.mockResolvedValue({ available: true, paidUntil: '2027-01-02T00:00:00Z',
    gift: { plan: 'basic', startsAt: '2026-12-03T00:00:00Z', endsAt: '2027-01-02T00:00:00Z', active: true } })
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  expect(root.textContent).toMatch(/后台赠送会员|Membership gift/)
  expect(root.textContent).toMatch(/不含积分|without credits/)
  expect(root.textContent).toMatch(/不自动续费|without credits or automatic renewal/)
  expect(root.querySelector('.monthly-plans')).toBeNull()
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it('waits for the paid period on return and never starts another purchase automatically', async () => {
  history.replaceState({}, '', '/recharge?membership=return')
  request.mockResolvedValue({available: true, status: 'processing', plan: 'basic'})
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  expect(root.textContent).toMatch(/正在核对付款结果|checking your payment/i)
  expect(root.textContent).not.toMatch(/stripe/i)
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  expect(root.querySelector('.monthly-plans')).toBeNull()
  app.unmount()
})

it('reports end-of-period cancellation while continuing to display the paid period', async () => {
  const current = {available: false, status: 'active', plan: 'basic', paidUntil: '2027-01-02T00:00:00Z'}
  request.mockResolvedValueOnce({...current, canStop: true}).mockResolvedValueOnce({...current, cancelAtEnd: true})
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  const cancel = Array.from(root.querySelectorAll('button')).find(button => /关闭自动续费|Turn off automatic renewal/.test(button.textContent ?? ''))
  expect(cancel).toBeDefined()
  cancel!.click()
  await settle()
  expect(request.mock.calls[1]?.slice(0, 2)).toEqual(['app/stripe/membership/stop-renewal','POST'])
  expect(root.textContent).toMatch(/已关闭自动续费|Automatic renewal is off/)
  expect(root.textContent).toContain('2027')
  app.unmount()
})

it('requires confirmation before re-enabling Stripe renewal and keeps the paid end date', async () => {
  const status = {available: true, provider: 'stripe', status: 'active', plan: 'basic', paidUntil: '2027-01-02T00:00:00Z'}
  request.mockResolvedValueOnce({...status, cancelAtEnd: true, canResumeRenewal: true})
    .mockResolvedValueOnce({...status, cancelAtEnd: false, canStop: true})
  const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true)
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  try {
    await settle()
    const restore = [...root.querySelectorAll('button')].find(button => /开启自动续费|Resume automatic renewal/.test(button.textContent ?? ''))
    expect(restore).toBeDefined()
    restore!.click()
    expect(request).toHaveBeenCalledTimes(1)
    restore!.click()
    await settle()
    expect(request.mock.calls[1]?.slice(0, 2)).toEqual(['app/stripe/membership/resume-renewal', 'POST'])
    expect(root.textContent).toContain('2027')
    expect(root.textContent).not.toMatch(/开启自动续费|Resume automatic renewal/)
  } finally {
    confirm.mockRestore()
    app.unmount()
  }
})

const checkoutId = 'a4517657-bd04-42fe-85d2-c547af164d63'
const plans = [
  {code: 'basic', priceMinor: 990, credits: 100}, {code: 'standard', priceMinor: 2590, credits: 300},
  {code: 'premium', priceMinor: 4990, credits: 700},
]
const pending = {available: true, plan: 'basic', status: 'open', pendingCheckoutId: checkoutId, plans}
const cancelButton = (root: Element) => Array.from(root.querySelectorAll('button'))
  .find(button => /^(取消订单|Cancel order)$/.test(button.textContent?.trim() ?? ''))

it.each(['zh-CN', 'en'] as const)('shows the selected server price in %s and lets the user close and choose another tier without creating orders', async language => {
  setLocale(language)
  const quotedPlans = [{...plans[0]!, priceMinor:1290, credits:120}, ...plans.slice(1)]
  request.mockResolvedValue({available:true, plans:quotedPlans})
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root); await settle()
  expect(root.querySelector('dialog')).toBeNull()
  const buttons = root.querySelectorAll<HTMLButtonElement>('.subscribe-button')
  buttons[0]!.click(); await settle()
  expect(root.querySelector<HTMLDialogElement>('.payment-dialog')?.open).toBe(true)
  expect(root.querySelector('.payment-plan-summary')?.textContent).toContain('120')
  expect(root.querySelector('.payment-total')?.textContent).toContain('$12.90')
  root.querySelector<HTMLButtonElement>('.payment-dialog-close')!.click(); await settle()
  expect(root.querySelector('dialog')).toBeNull()
  buttons[1]!.click(); await settle()
  expect(root.querySelector('.payment-plan-summary')?.textContent).toContain(language==='en' ? 'Standard membership' : '创作会员')
  expect(root.querySelector('.payment-plan-summary')?.textContent).toContain('300')
  expect(root.querySelector('.payment-total')?.textContent).toContain('$25.90')
  expect(root.querySelectorAll('.subscription-method-list input')).toHaveLength(3)
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it('closes the payment chooser if reconciliation confirms an existing payment after a checkout error', async () => {
  request.mockResolvedValueOnce({available:true, plans})
    .mockRejectedValueOnce(new Error('Checkout response lost'))
    .mockResolvedValueOnce({available:true, plan:'standard', status:'active', paidUntil:'2027-01-02T00:00:00Z'})
  const root = document.createElement('div'), app = createApp(MonthlyMembership)
  app.mount(root); await settle()
  root.querySelectorAll<HTMLButtonElement>('.subscribe-button')[1]!.click(); await settle()
  root.querySelector<HTMLButtonElement>('.payment-confirm')!.click()
  await settle(); await settle()
  expect(root.querySelector('.payment-dialog')).toBeNull()
  expect(root.querySelector('.monthly-plans')).toBeNull()
  expect(root.textContent).toContain('订阅有效')
  expect(request.mock.calls.filter(call=>call[0].endsWith('/membership/checkout'))).toEqual([
    ['app/stripe/membership/checkout', 'POST', {plan:'standard',paymentMethod:'card'}, 30000],
  ])
  app.unmount()
})

it('shows the next eligible start without opening checkout or implying paid benefits', async () => {
  request.mockResolvedValue({available: true, plans, nextPurchaseAt: '2027-09-02T12:00:00Z'})
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  expect(root.querySelector('[role="status"]')?.textContent).toMatch(/可开通时间|start a new membership period/)
  expect(root.querySelector('[role="status"]')?.textContent).toContain('2027')
  expect(root.querySelector('.monthly-plans')).toBeNull()
  expect(root.querySelector('.membership-unavailable')).toBeNull()
  expect(root.textContent).toContain('原会员周期仍占用该时段')
  expect(root.querySelector('[data-testid="membership-period-reserved"] button')).not.toBeNull()
  expect(request.mock.calls).toEqual([['app/stripe/membership']])
  app.unmount()
})

it('reopens every membership plan after the refunded contract reservation is cleared', async () => {
  request.mockResolvedValueOnce({available:true,plans,plan:'basic',status:'active',cancelAtEnd:true,nextPurchaseAt:'2027-01-04T15:18:57Z'})
    .mockResolvedValueOnce({available:true,plans,paymentMethods:[{id:'card',enabled:true}]})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle();await settle()
  expect(root.querySelector('.monthly-plans')).toBeNull()
  Array.from(root.querySelectorAll<HTMLButtonElement>('button')).find(button=>button.textContent?.includes('刷新订阅状态'))!.click()
  await settle();await settle()
  const choices=root.querySelectorAll<HTMLButtonElement>('.subscribe-button')
  expect(choices).toHaveLength(3)
  expect(Array.from(choices).every(button=>!button.disabled)).toBe(true)
  expect(root.textContent).not.toContain('新的会员周期可开通时间')
  choices[0]!.click();await settle();await settle()
  expect(root.querySelector<HTMLDialogElement>('.payment-dialog')?.open).toBe(true)
  expect(request.mock.calls.every(call=>call[0]==='app/stripe/membership')).toBe(true)
  app.unmount()
})

it('reopens plans after a fully refunded WeChat period and never labels the reservation as sales being closed', async () => {
  request.mockResolvedValueOnce({available:true,plans,nextPurchaseAt:'2027-01-08T08:10:41Z'})
    .mockResolvedValueOnce({available:true,plans,paymentMethods:[{id:'wechat_pay',enabled:true}]})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  expect(root.querySelector('.membership-unavailable')).toBeNull()
  root.querySelector<HTMLButtonElement>('[data-testid="membership-period-reserved"] button')!.click()
  await settle();await settle()
  expect(root.querySelectorAll('.subscribe-button')).toHaveLength(3)
  expect(root.querySelector('[data-testid="membership-period-reserved"]')).toBeNull()
  expect(request.mock.calls).toEqual([['app/stripe/membership'],['app/stripe/membership']])
  app.unmount()
})

it('shows payment review without also claiming subscriptions are closed', async () => {
  request.mockResolvedValue({available:true,plans,needsReview:true})
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root);await settle()
  expect(root.textContent).toContain('该笔付款需要人工核对')
  expect(root.querySelector('.membership-unavailable')).toBeNull()
  expect(root.querySelector('.monthly-plans')).toBeNull()
  app.unmount()
})

it('cancels the displayed unpaid checkout once and makes all three plans selectable again', async () => {
  request.mockResolvedValueOnce(pending)
  let resolveCancellation!: (result: unknown) => void
  request.mockImplementationOnce(() => new Promise(resolve => { resolveCancellation = resolve }))
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  expect(root.querySelectorAll('.monthly-plans button')).toHaveLength(1)
  const cancel = cancelButton(root)!
  cancel.click()
  cancel.click()
  await nextTick()
  expect(cancel.disabled).toBe(true)
  expect(request.mock.calls).toEqual([
    ['app/stripe/membership'], [`app/stripe/membership/checkout/${checkoutId}/cancel`, 'POST', undefined, 30000],
  ])
  resolveCancellation({cancelled: true, membership: {available: true, plans}})
  await settle()
  expect(root.querySelector('[role="status"]')?.textContent).toMatch(/已取消|cancelled/)
  expect(cancelButton(root)).toBeUndefined()
  expect([...root.querySelectorAll<HTMLButtonElement>('.monthly-plans button')].filter(button => !button.disabled)).toHaveLength(3)
  app.unmount()
})

it('keeps an unconfirmed cancellation visible with new purchases blocked even with sales off', async () => {
  request.mockResolvedValueOnce({...pending, available: false}).mockResolvedValueOnce({
    cancelled: false, membership: {...pending, available: false, status: 'cancel_requested'},
  })
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  cancelButton(root)!.click()
  await settle()
  expect(root.querySelector('.monthly-plans')).toBeNull()
  expect(root.textContent).toMatch(/核对取消结果|Confirming cancellation/)
  expect(root.querySelector('[data-testid="membership-cancellation-message"]')?.textContent).toMatch(/取消请求已记录|Cancellation is recorded/)
  expect(root.querySelector('[role="alert"]')).toBeNull()
  app.unmount()
})

it('shows the actual paid state if payment completes while cancelling', async () => {
  const paid = vi.fn()
  request.mockResolvedValueOnce(pending).mockResolvedValueOnce({
    cancelled: false, membership: {available: true, plan: 'basic', status: 'active', paidUntil: '2027-01-02T00:00:00Z', canStop: true},
  })
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership, {onPaid: paid})
  app.mount(root)
  await settle()
  cancelButton(root)!.click()
  await settle()
  expect(root.textContent).toMatch(/订阅有效|Active/)
  expect(root.querySelector('[data-testid="membership-cancellation-message"]')?.textContent).toMatch(/已保留原有权益|Paid benefits were retained/)
  expect(cancelButton(root)).toBeUndefined()
  expect(paid).toHaveBeenCalledOnce()
  app.unmount()
})

it('requires PayPal consent before scheduling the same plan after the paid period', async () => {
  const status={available:true,provider:'paypal',status:'active',plan:'standard',paidUntil:'2027-03-02T00:00:00Z'}
  request.mockResolvedValueOnce({...status,cancelAtEnd:true,canResumeRenewal:true})
    .mockImplementationOnce(()=>new Promise(()=>{}))
  const confirm=vi.spyOn(window,'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true)
  const root=document.createElement('div'),app=createApp(MonthlyMembership)
  app.mount(root)
  try {
    await settle()
    const restore=Array.from(root.querySelectorAll('button')).find(b=>b.textContent?.includes('开启自动续费'))!
    restore.click()
    expect(request).toHaveBeenCalledTimes(1)
    restore.click()
    restore.click()
    expect(request).toHaveBeenCalledTimes(2)
    expect(request).toHaveBeenLastCalledWith('app/paypal/membership/resume-renewal','POST',
      {plan:status.plan,paidUntil:status.paidUntil},30000)
  } finally {confirm.mockRestore();app.unmount()}
})
