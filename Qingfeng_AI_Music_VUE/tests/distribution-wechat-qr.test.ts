// @vitest-environment jsdom
import { reactive } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { hideLoginDialog, loginDialogOpen } from '../src/shared/identity/login-dialog'
import DistributionPage from '../src/modules/distribution/DistributionPage.vue'
import { distributionCheckout, type CheckoutMethod, type CheckoutOption, type CheckoutView, type Order } from '../src/modules/distribution/api'

const mocks = vi.hoisted(() => {
  vi.stubEnv('VITE_DISTRIBUTION_ENABLED', 'true')
  return {request:vi.fn(), encode:vi.fn()}
})
vi.mock('../src/shared/http/api-client', async original => ({
  ...await original<typeof import('../src/shared/http/api-client')>(), ensureCreator: vi.fn(), requestJson: mocks.request,
}))
vi.mock('../src/shared/http/image-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/image-reviews')>(), getImageReviews: async () => [],
}))
vi.mock('qrcode', () => ({default:{toDataURL:mocks.encode}}))
const route = reactive({name:'distribution-apply',params:{id:'one'},query:{}})
vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => ({
    replace: vi.fn(), push: vi.fn(),
    resolve: ({ params }: { params: { id: string } }) => ({ href: '/distribution/orders/' + encodeURIComponent(params.id) + '/apply' }),
  }),
}))

const option = (method: CheckoutMethod): CheckoutOption => ({
  method, currency:method==='WECHAT_PAY'?'CNY':'USD', amountMinor:100, platformAmounts:{apple:100},
})
const order = (id:string): Order => ({
  id, revision:1, payment:'PENDING', review:'DRAFT', recording:{workId:'song',assetId:'audio',title:'Track',version:1,coverId:null},
  platforms:[{id:'apple',priceMinor:100,progress:'WAITING_REVIEW',note:null,url:null}], currency:'CNY',totalMinor:100,paymentTermsVersion:'older',
  draft:{
    title:'Track',artist:'',language:'',genre:'',lyricist:'',composer:'',explicit:null,requestedDate:'',
    applicant:'',email:'',country:'',applicantGender:'',hasArtistProfiles:null,artistProfileUrls:{},
    rights:'',coverRights:'',recordingOwner:'',compositionOwner:'',aiUses:[],authorizationVersion:'older',
  },cover:null,evidence:null,reviewNote:null,events:[],createdAt:'2026-01-01T00:00:00Z',
})
const qr = 'weixin://wxpay/bizpayurl?pr=example'
const makeView = (id:string, attemptId:string|null):CheckoutView => ({
  order:order(id),checkoutUrl:null,options:[option('WECHAT_PAY')],
  attempt:attemptId?{...option('WECHAT_PAY'),id:attemptId,status:'OPEN',actualMethod:null}:null,
})
let wrapper: VueWrapper | undefined
beforeEach(()=>{
  vi.clearAllMocks()
  route.params.id='one'
  setLocale('en')
  mocks.encode.mockResolvedValue('data:image/png;base64,example')
})
afterEach(()=>{wrapper?.unmount();wrapper=undefined;hideLoginDialog();vi.unstubAllGlobals();window.history.replaceState({},'', '/')})

function mockOrders({legacy=false, method='WECHAT_PAY' as CheckoutMethod}={}) {
  const views=new Map<string,CheckoutView>()
  mocks.request.mockImplementation(async (path:string)=>{
    if(path.endsWith('/catalog')) return {platforms:[{id:'apple',priceMinor:100}], currency:'CNY',paymentTermsVersion:'older',authorizationVersion:'older'}
    const id=path.match(/\/orders\/([^/?]+)/)?.[1]
    if(!id)throw Error('Unexpected request '+path)
    if(path.endsWith('/payment')){
      if(legacy)throw new ApiError('old endpoint',404)
      return views.get(id)??{...makeView(id,null),options:[option(method)]}
    }
    if (path.endsWith('/checkout/close')) {
      const view = { ...makeView(id, null), options: [option('WECHAT_PAY'), option('CARD')] }
      views.set(id, view)
      return view
    }
    if(path.includes('/checkout')){
      const view=makeView(id,legacy?null:'attempt-'+id)
      if(view.attempt)view.attempt.method=method
      views.set(id,view)
      return {...view,wechatQrData:qr}
    }
    return order(id)
  })
  return views
}
async function open(){
  wrapper=mount(DistributionPage,{global:{stubs:{RouterLink:true,DistributionDraft:true}}})
  await flushPromises()
  return wrapper
}
const pay='.distribution-summary button.primary, .distribution-button.primary.full'

describe('distribution WeChat checkout',()=>{
  it.each(['WECHAT_PAY','CARD','APPLE_PAY','PAYPAL'] as const)('opts into QR only for the selected wallet (%s)',async method=>{
    mocks.request.mockResolvedValue(makeView('one',null))
    await distributionCheckout('one',option(method))
    const hasQr=method==='WECHAT_PAY'
    expect(mocks.request.mock.calls[0]?.[0]).toBe('app/distribution/orders/one/checkout'+(hasQr?'?wechatQr=true':''))
  })

  it('requires an explicit payment method instead of silently defaulting to WeChat', async () => {
    await expect(distributionCheckout('one')).rejects.toMatchObject({ code: 'DISTRIBUTION_CHECKOUT_REQUIRED' })
    expect(mocks.request).not.toHaveBeenCalled()
  })

  it('shows only a locally rendered wallet code for the current checkout',async()=>{
    const views=mockOrders()
    const page=await open()
    await page.get(pay).trigger('click')
    await vi.waitFor(()=>expect(page.find('.distribution-wechat-qr img').exists()).toBe(true))
    expect(mocks.encode).toHaveBeenCalledWith(qr,expect.objectContaining({margin:4}))
    expect(page.get('.distribution-wechat-qr img').attributes('src')).toMatch(/^data:image\/png/)
    expect(page.find('input[autocomplete^="address"]').exists()).toBe(false)
    const refresh=()=>page.findAll('button').find(b=>b.text()==='Refresh payment status')!.trigger('click')
    await refresh();await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(true)
    views.set('one',makeView('one','replacement'))
    await refresh();await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
    route.params.id='two';await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
  })

  it('stops payment when the payment information endpoint is missing', async () => {
    mockOrders({ legacy: true })
    const page = await open()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
    expect(page.get(pay).attributes('disabled')).toBeDefined()
    expect(page.get('[role="alert"]').text()).toContain('Payment information is unavailable')
    expect(mocks.request.mock.calls.some(([, method]) => method === 'POST')).toBe(false)
  })

  it.each(['route', 'identity'])('discards a code rendered after a change of %s', async change => {
    let complete!: (data: string) => void
    mocks.encode.mockImplementationOnce(() => new Promise(resolve => { complete = resolve }))
    mockOrders()
    const page = await open()
    await page.get(pay).trigger('click')
    await vi.waitFor(() => expect(mocks.encode).toHaveBeenCalled())
    if (change === 'route') route.params.id = 'two'
    else window.dispatchEvent(new Event('qingfeng:identity-changed'))
    await flushPromises()
    complete('data:image/png;base64,stale')
    await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
  })

  it.each([
    ['zh-CN', '另一块屏幕', '关闭当前付款并更换方式'],
    ['en', 'another screen', 'Close current checkout to change method'],
  ] as const)('explains scanning with a second screen and lets the payer choose an available alternative (%s)', async (language, instruction, changeMethod) => {
    setLocale(language)
    mockOrders()
    const page = await open()
    await page.get(pay).trigger('click')
    await vi.waitFor(() => expect(page.get('figcaption').text()).toContain(instruction))
    expect(page.get('figcaption').text()).not.toMatch(/album|相册|长按/i)
    await page.findAll('button').find(button => button.text() === changeMethod)!.trigger('click')
    await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
    const card = page.get('input[value="CARD"]')
    expect(card.element.matches(':enabled')).toBe(true)
    await card.setValue(true)
    expect((card.element as HTMLInputElement).checked).toBe(true)
  })

  it.each(['CAPTURING', 'PAID'] as const)('clears the QR when the attempt becomes %s', async status => {
    const views = mockOrders()
    const page = await open()
    await page.get(pay).trigger('click')
    await vi.waitFor(() => expect(page.find('.distribution-wechat-qr').exists()).toBe(true))
    const updated = makeView('one', 'attempt-one')
    if (status === 'PAID') updated.order.payment = 'PAID'
    updated.attempt!.status = status
    views.set('one', updated)
    await page.findAll('button').find(b => b.text() === 'Refresh payment status')!.trigger('click')
    await flushPromises()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
    expect(page.findAll('button').some(button => button.text() === 'Close current checkout to change method')).toBe(false)
  })

  it.each([true, false])('copies only the owner’s order URL or selects it for manual copying (clipboard available: %s)', async available => {
    window.history.replaceState({}, '', '/distribution/orders/one/apply?checkout=secret#private')
    const writeText = available ? vi.fn().mockResolvedValue(undefined) : vi.fn().mockRejectedValue(new Error('denied'))
    vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { clipboard: { writeText } }))
    mockOrders()
    const page = await open()
    await page.get(pay).trigger('click')
    await vi.waitFor(() => expect(page.find('.distribution-wechat-qr').exists()).toBe(true))
    mocks.request.mockClear()
    await page.get('.distribution-wechat-qr button').trigger('click')
    await flushPromises()
    const expected = window.location.origin + '/distribution/orders/one/apply'
    expect(writeText).toHaveBeenCalledExactlyOnceWith(expected)
    expect(mocks.request).not.toHaveBeenCalled()
    if (available) {
      expect(page.get('.distribution-wechat-qr [role="status"]').text()).toBe('Order link copied')
    } else {
      const field = page.get<HTMLInputElement>('.distribution-wechat-qr input').element
      expect(field.readOnly).toBe(true)
      expect(field.value).toBe(expected)
      expect(field.selectionEnd! - field.selectionStart!).toBe(expected.length)
    }
  })

  it('keeps an inaccessible order private, then resumes that order after sign-in without creating another', async () => {
    const orders = mockOrders()
    orders.set('one', makeView('one', 'attempt-one'))
    const handler = mocks.request.getMockImplementation()!
    let signedIn = false
    mocks.request.mockImplementation(async (path: string, ...args: unknown[]) => {
      if (!signedIn && path.includes('/orders/one')) throw new ApiError('Order unavailable', 404)
      return handler(path, ...args)
    })
    const page = await open()
    expect(page.get('[role="alert"]').text()).toContain('sign in with the account that placed it')
    expect(page.find(pay).exists()).toBe(false)
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
    expect(page.text()).not.toContain('Choose a recording')
    await page.findAll('button').find(button => button.text() === 'Sign in')!.trigger('click')
    expect(loginDialogOpen.value).toBe(true)
    signedIn = true
    window.dispatchEvent(new Event('qingfeng:identity-changed'))
    await flushPromises()
    expect(page.find('[role="alert"]').exists()).toBe(false)
    expect(mocks.request.mock.calls.every(call => call[1] === 'GET')).toBe(true)
    await page.get(pay).trigger('click')
    await vi.waitFor(() => expect(page.find('.distribution-wechat-qr img').exists()).toBe(true))
    expect(mocks.request.mock.calls.filter(call => call[1] === 'POST').map(call => call[0]))
      .toEqual(['app/distribution/orders/one/checkout?wechatQr=true'])
  })

  it('never displays a QR attached to a card response',async()=>{
    mockOrders({method:'CARD'})
    const page=await open()
    await page.get(pay).trigger('click');await flushPromises()
    expect(mocks.encode).not.toHaveBeenCalled()
    expect(page.find('.distribution-wechat-qr').exists()).toBe(false)
  })
})
