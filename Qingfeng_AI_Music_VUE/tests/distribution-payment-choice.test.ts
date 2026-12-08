// @vitest-environment jsdom
import { reactive } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import DistributionPage from '../src/modules/distribution/DistributionPage.vue'
import { setLocale } from '../src/shared/i18n'
import { ApiError } from '../src/shared/http/api-client'
import type { CheckoutMethod, CheckoutOption, CheckoutView, Order } from '../src/modules/distribution/api'

const mocks = vi.hoisted(() => {
  vi.stubEnv('VITE_DISTRIBUTION_ENABLED', 'true')
  return { request: vi.fn(), encode: vi.fn(), trust: vi.fn() }
})
vi.mock('../src/shared/http/api-client', async original => ({
  ...await original<typeof import('../src/shared/http/api-client')>(), ensureCreator: vi.fn(), requestJson: mocks.request,
}))
vi.mock('../src/shared/http/image-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/image-reviews')>(),
  getImageReviews: async () => [], readImageReviews: async () => [], imageReviewStatus: () => undefined,
}))
vi.mock('../src/modules/identity/model/order-history', () => ({ trustedCheckoutUrl: mocks.trust }))
vi.mock('qrcode', () => ({ default: { toDataURL: mocks.encode } }))
const route = reactive({ name: 'distribution-apply', params: {} as Record<string, string>, query: {} as Record<string, string> })
vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => ({ replace: async (target: { name: string; params: Record<string, string> }) => {
    route.name = target.name; route.params = target.params
  }, push: vi.fn() }),
}))

const methods: CheckoutMethod[] = ['WECHAT_PAY', 'CARD', 'APPLE_PAY', 'PAYPAL']
const options = (): CheckoutOption[] => methods.map(method => ({
  method, currency: method === 'WECHAT_PAY' ? 'CNY' : 'USD',
  amountMinor: method === 'WECHAT_PAY' ? 3355 : 500, platformAmounts: { youtube: method === 'WECHAT_PAY' ? 3355 : 500 },
}))
const recording = { workId: 'work', assetId: 'audio', title: 'Payment test track', version: 1, coverId: null }
const order = (): Order => ({
  id: 'one', revision: 0, recording, payment: 'PENDING', review: 'DRAFT', currency: 'CNY', totalMinor: 3355,
  platforms: [{ id: 'youtube', priceMinor: 3355, usdPriceMinor: 500, progress: 'WAITING_REVIEW', note: null, url: null }],
  draft: { title: 'Payment test track', artist: '', language: '', genre: '', lyricist: '', composer: '', explicit: null,
    requestedDate: '', applicant: '', email: '', country: '', applicantGender: '', hasArtistProfiles: null,
    artistProfileUrls: {}, rights: '', coverRights: '', recordingOwner: '', compositionOwner: '', aiUses: [], authorizationVersion: 'test' },
  cover: null, evidence: null, reviewNote: null, events: [], createdAt: '2026-12-07T00:00:00Z',
})
function attempt(method: CheckoutMethod, status: 'OPEN' | 'CREATING' | 'CAPTURING' = 'OPEN') {
  return { ...options().find(option => option.method === method)!, id: 'attempt-' + method, status, actualMethod: null }
}
let view: CheckoutView
let page: VueWrapper | undefined
let readPayment: (() => Promise<CheckoutView>) | undefined
let checkoutReply: ((method: CheckoutMethod) => CheckoutView) | undefined
let closeReply: (() => CheckoutView) | undefined
let onCreate: (() => void) | undefined
let multichannel: boolean
const selected = () => page!.findAll<HTMLInputElement>('input[name="distribution-pay-method"]').find(input => input.element.checked)?.element.value
const payButton = () => page!.get('.distribution-summary button.primary.full')
const checkoutCalls = () => mocks.request.mock.calls.filter(([path]) => /\/checkout(?:\?|$)/.test(path))
const postCalls = () => mocks.request.mock.calls.filter(([, method]) => method === 'POST')

beforeEach(() => {
  vi.clearAllMocks()
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {})
  route.name = 'distribution-apply'; route.params = { id: 'one' }; route.query = {}
  view = { order: order(), options: options(), attempt: null, checkoutUrl: null }
  readPayment = undefined; checkoutReply = undefined; closeReply = undefined; onCreate = undefined; multichannel = true
  setLocale('en')
  mocks.encode.mockResolvedValue('data:image/png;base64,test')
  mocks.trust.mockImplementation(url => url)
  mocks.request.mockImplementation(async (path: string, _method?: string, body?: { method?: CheckoutMethod }) => {
    if (path.endsWith('/catalog')) return { platforms: [{ id: 'youtube', priceMinor: 3355, usdPriceMinor: 500 }], currency: 'CNY', paymentTermsVersion: 'test', authorizationVersion: 'test', revision: 0 }
    if (path.includes('/songs?')) return { recordings: [recording], hasMore: false }
    if (path.includes('/payment-options?')) return { multichannel, options: options() }
    if (path.endsWith('/payment')) return readPayment ? readPayment() : view
    if (path.endsWith('/checkout/close')) { view = closeReply ? closeReply() : { ...view, attempt: null }; return view }
    if (path.endsWith('/checkout/capture')) return { ...view, order: { ...view.order, payment: 'PAID' } }
    if (/\/checkout(?:\?|$)/.test(path)) {
      const method = body!.method!
      view = checkoutReply ? checkoutReply(method) : { ...view, attempt: { ...attempt(method), ...view.options!.find(option => option.method === method)! } }
      return { ...view, wechatQrData: view.wechatQrData ?? (method === 'WECHAT_PAY' ? 'weixin://test-only' : null) }
    }
    if (path.endsWith('/orders')) { onCreate?.(); return view.order }
    if (path.endsWith('/orders/one')) return view.order
    throw new Error('Unexpected mocked request ' + path)
  })
})
afterEach(() => { page?.unmount(); page = undefined; sessionStorage.clear(); vi.useRealTimers(); vi.restoreAllMocks() })
async function open() {
  page = mount(DistributionPage, { global: { stubs: { RouterLink: true, DistributionDraft: true } } })
  await flushPromises()
}
async function pay() { await payButton().trigger('click'); await flushPromises() }
async function refresh() {
  await page!.findAll('button').find(button => button.text() === 'Refresh payment status')!.trigger('click')
  await flushPromises()
}
async function close() {
  await page!.findAll('button').find(button => button.text() === 'Close current checkout to change method')!.trigger('click')
  await flushPromises()
}
async function choose(method: CheckoutMethod) { await page!.get('input[value="' + method + '"]').setValue(true) }
async function selectPlatforms() {
  route.params = {}
  await open()
  await page!.get('input[name="distribution-recording"]').setValue(true)
  await page!.findAll('button').find(button => button.text().includes('Continue to platforms'))!.trigger('click')
  await flushPromises()
  await page!.get('input[type="checkbox"][value="youtube"]').setValue(true)
  await page!.findAll('button').find(button => button.text().includes('Confirm order'))!.trigger('click')
  await flushPromises()
}
async function create(method: CheckoutMethod) {
  await selectPlatforms()
  await choose(method)
  await page!.get('.distribution-check input').setValue(true)
  await pay()
  await flushPromises()
}

it.each(methods)('restores %s from the active checkout instead of selecting a different default', async method => {
  view.attempt = attempt(method)
  await open()
  expect(selected()).toBe(method)
  expect(page!.get('.distribution-payment-options').attributes('disabled')).toBeDefined()
  expect(page!.get('.distribution-price').text()).toContain(method === 'WECHAT_PAY' ? '¥33.55' : 'US$5.00')
  expect(postCalls()).toHaveLength(0)
})

it.each(['CREATING', 'CAPTURING'] as const)('keeps the active PayPal selection locked while %s', async status => {
  view.attempt = attempt('PAYPAL', status)
  await open()
  expect(selected()).toBe('PAYPAL')
  expect(page!.get('.distribution-payment-options').attributes('disabled')).toBeDefined()
  expect(page!.get('.distribution-price').text()).toContain('US$5.00')
})

it('displays the frozen active quote even when availability and the latest quote differ', async () => {
  view.attempt = { ...attempt('WECHAT_PAY'), amountMinor: 3000, platformAmounts: { youtube: 3000 } }
  view.options = options().filter(option => option.method !== 'WECHAT_PAY')
  await open()
  expect(selected()).toBe('WECHAT_PAY')
  expect(page!.get('input[value="WECHAT_PAY"]').element.matches(':disabled')).toBe(true)
  expect(page!.get('.distribution-price').text()).toContain('¥30')
  expect(page!.get('.distribution-lines').text()).toContain('¥30')
  expect(page!.get('input[value="WECHAT_PAY"]').element.closest('label')!.textContent).toContain('¥30')
})

it.each(['WECHAT_PAY', 'CARD', 'PAYPAL'] as const)('keeps the actual %s amount after payment and page reload', async method => {
  view.order.payment = 'PAID'
  view.attempt = { ...attempt(method), status: 'PAID' }
  await open()
  expect(page!.get('.distribution-total').text()).toBe(method === 'WECHAT_PAY' ? '¥33.55' : 'US$5.00')
  expect(postCalls()).toHaveLength(0)
})

it('waits for order verification when the payment attempt is already paid', async () => {
  view.attempt = { ...attempt('WECHAT_PAY'), status: 'PAID' }
  await open()
  expect(selected()).toBe('WECHAT_PAY')
  expect(page!.get('.distribution-price').text()).toContain('¥33.55')
  expect(payButton().attributes('disabled')).toBeDefined()
  expect(page!.get('.distribution-payment-options').attributes('disabled')).toBeDefined()
  expect(postCalls()).toHaveLength(0)
})

it('continues an already paid order without following a stale checkout URL or capturing again', async () => {
  checkoutReply = () => ({ ...view, order: { ...view.order, payment: 'PAID' },
    attempt: { ...attempt('PAYPAL'), status: 'PAID' }, captureReady: true,
    checkoutUrl: 'https://www.paypal.com/checkoutnow?token=test-only' })
  await open()
  await pay()
  expect(page!.get('.distribution-total').text()).toBe('US$5.00')
  expect(mocks.trust).not.toHaveBeenCalled()
  expect(mocks.request.mock.calls.some(([path]) => path.endsWith('/capture'))).toBe(false)
})

it.each([404, 500])('clears a previous checkout when a manual payment refresh fails (%s)', async status => {
  await open()
  await choose('WECHAT_PAY')
  await pay()
  await vi.waitFor(() => expect(page!.find('.distribution-wechat-qr').exists()).toBe(true))
  readPayment = async () => { throw new ApiError('Payment read failed', status) }
  await refresh()
  expect(page!.find('.distribution-wechat-qr').exists()).toBe(false)
  expect(payButton().attributes('disabled')).toBeDefined()
  expect(checkoutCalls()).toHaveLength(1)
})

it.each(methods)('preserves an explicitly chosen %s through order creation and route reload', async method => {
  await create(method)
  await vi.waitFor(() => expect(view.attempt?.method).toBe(method))
  if (method === 'WECHAT_PAY') await vi.waitFor(() => expect(page!.find('.distribution-wechat-qr').exists()).toBe(true))
  expect(selected()).toBe(method)
  expect(checkoutCalls()).toHaveLength(1)
  expect(checkoutCalls()[0]![2]).toEqual({ method, amountMinor: method === 'WECHAT_PAY' ? 3355 : 500 })
  expect(page!.get('.distribution-price').text()).toContain(method === 'WECHAT_PAY' ? '¥33.55' : 'US$5.00')
  expect(page!.find('.distribution-wechat-qr').exists()).toBe(method === 'WECHAT_PAY')
})

it('stops automatic payment if a retried order already has a different active checkout', async () => {
  view.attempt = attempt('WECHAT_PAY')
  await create('CARD')
  expect(selected()).toBe('WECHAT_PAY')
  expect(page!.get('[role="alert"]').text()).toContain('payment method or quote has changed')
  expect(checkoutCalls()).toHaveLength(0)
  expect(mocks.encode).not.toHaveBeenCalled()
})

it('requires a new confirmation if the quote changes during order creation', async () => {
  onCreate = () => { view.options = options().map(option => option.method === 'PAYPAL'
    ? { ...option, amountMinor: 600, platformAmounts: { youtube: 600 } } : option) }
  await create('PAYPAL')
  expect(selected()).toBe('PAYPAL')
  expect(page!.get('.distribution-price').text()).toContain('US$6.00')
  expect(page!.get('[role="alert"]').text()).toContain('quote has changed')
  expect(checkoutCalls()).toHaveLength(0)
  await pay()
  expect(checkoutCalls()[0]![2]).toEqual({ method: 'PAYPAL', amountMinor: 600 })
})

it.each([404, 500])('makes no payment request when payment information cannot be read (%s)', async status => {
  readPayment = async () => { throw new ApiError('Payment read failed', status) }
  await create('CARD')
  expect(checkoutCalls()).toHaveLength(0)
  expect(page!.find('.distribution-wechat-qr').exists()).toBe(false)
  expect(page!.get('[role="alert"]').text()).toMatch(/Payment.*(?:unavailable|failed)/)
  readPayment = undefined
  await page!.get('[role="alert"] button').trigger('click')
  await flushPromises()
  expect(checkoutCalls()).toHaveLength(0)
  expect(selected()).toBe('CARD')
})

it('stops before creating an order when the server cannot support explicit payment choices', async () => {
  multichannel = false
  await selectPlatforms()
  expect(page!.get('[role="alert"]').text()).toContain('Payment information is unavailable')
  expect(postCalls()).toHaveLength(0)
})

it.each(['method', 'currency', 'amount', 'platform amounts', 'missing attempt', 'order', 'unexpected QR', 'unexpected capture'] as const)
('stops navigation and capture on a mismatched checkout response (%s)', async field => {
  checkoutReply = () => {
    const active = attempt('CARD')
    const result: CheckoutView = { order: order(), options: options(), attempt: active,
      checkoutUrl: 'https://checkout.stripe.com/c/pay/test-only' }
    if (field === 'method') active.method = 'WECHAT_PAY'
    if (field === 'currency') active.currency = 'CNY'
    if (field === 'amount') active.amountMinor = 501
    if (field === 'platform amounts') active.platformAmounts = { youtube: 501 }
    if (field === 'missing attempt') result.attempt = null
    if (field === 'order') result.order = { ...result.order, id: 'different-order' }
    if (field === 'unexpected QR') result.wechatQrData = 'weixin://unexpected'
    if (field === 'unexpected capture') { result.attempt = attempt('PAYPAL'); result.captureReady = true }
    return result
  }
  await open()
  await pay()
  expect(page!.get('[role="alert"]').text()).toContain('differs from your selection')
  expect(payButton().attributes('disabled')).toBeDefined()
  expect(page!.find('.distribution-wechat-qr').exists()).toBe(false)
  expect(mocks.trust).not.toHaveBeenCalled()
  expect(mocks.request.mock.calls.some(([path]) => path.endsWith('/capture'))).toBe(false)
})

it('supports an explicitly selected original WeChat order when modern payment metadata is available', async () => {
  view.options = options().filter(option => option.method === 'WECHAT_PAY')
  checkoutReply = () => ({ ...view, attempt: null })
  await open()
  await pay()
  await vi.waitFor(() => expect(page!.find('.distribution-wechat-qr').exists()).toBe(true))
  expect(checkoutCalls()[0]![2]).toEqual({ method: 'WECHAT_PAY', amountMinor: 3355 })
  expect(selected()).toBe('WECHAT_PAY')
})

it('waits for an unclosed checkout instead of enabling a different payment method', async () => {
  view.attempt = attempt('PAYPAL')
  closeReply = () => ({ ...view, attempt: attempt('PAYPAL', 'CAPTURING') })
  await open()
  await close()
  expect(selected()).toBe('PAYPAL')
  expect(page!.get('.distribution-payment-options').attributes('disabled')).toBeDefined()
  expect(page!.text()).toContain('previous payment is still being verified')
  expect(checkoutCalls()).toHaveLength(0)
})

it('keeps the original checkout when closing fails, then allows card only after confirmed closure', async () => {
  view.attempt = attempt('WECHAT_PAY')
  closeReply = () => { throw new ApiError('Previous checkout is still open', 409) }
  await open()
  await close()
  expect(selected()).toBe('WECHAT_PAY')
  expect(page!.get('.distribution-payment-options').attributes('disabled')).toBeDefined()
  expect(checkoutCalls()).toHaveLength(0)
  closeReply = undefined
  await close()
  await choose('CARD')
  await pay()
  expect(selected()).toBe('CARD')
  expect(checkoutCalls()[0]![2]).toEqual({ method: 'CARD', amountMinor: 500 })
})

it('ignores an old in-flight payment read after closing WeChat and selecting card', async () => {
  vi.useFakeTimers()
  await open()
  await choose('WECHAT_PAY')
  await pay()
  await vi.waitFor(() => expect(page!.find('.distribution-wechat-qr').exists()).toBe(true))
  const old = structuredClone(view)
  let complete!: (value: CheckoutView) => void
  readPayment = () => new Promise(resolve => { complete = resolve })
  await vi.advanceTimersByTimeAsync(5000)
  expect(complete).toBeTypeOf('function')
  await close()
  await choose('CARD')
  await pay()
  complete(old)
  await flushPromises()
  expect(selected()).toBe('CARD')
  expect(page!.get('.distribution-price').text()).toContain('US$5.00')
  expect(page!.find('.distribution-wechat-qr').exists()).toBe(false)
  expect(checkoutCalls().map(call => call[2])).toEqual([
    { method: 'WECHAT_PAY', amountMinor: 3355 }, { method: 'CARD', amountMinor: 500 },
  ])
})
