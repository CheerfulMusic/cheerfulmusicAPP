// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, defineComponent, h, nextTick, type App } from 'vue'
import RechargePage from '../src/modules/identity/pages/RechargePage.vue'
import CreditsPanel from '../src/modules/identity/components/CreditsPanel.vue'
import { ensureCreator, resetCreatorSession } from '../src/shared/http/api-client'
import { readPendingOrders } from '../src/modules/identity/model/payment-orders'
import { setLocale } from '../src/shared/i18n'

vi.mock('../src/shared/identity/account-state', async () => ({
  accountState: (await import('vue')).ref({ authenticated: true }), refreshAccountState: vi.fn(async () => {}),
}))
vi.mock('../src/shared/identity/logto-state', async () => ({
  logtoState: (await import('vue')).ref({ authenticated: false }), refreshLogtoState: vi.fn(async () => {}),
}))
vi.mock('../src/modules/identity/api/paypal-sdk', () => ({ preparePaypalCheckout: vi.fn(async () => null) }))
vi.mock('../src/shared/identity/credit-balance', () => ({ announceCreditsChanged: vi.fn() }))

const id = '11111111-1111-4111-8111-111111111111'
const pack = { id: 'standard-USD', title: '300 Credits', credits: 300, amount: 25.9, currency: 'USD' }
let app: App | undefined
let calls: string[]
let stripeStatus: string
let stripeCurrent: string
let historyUnavailable: string
let failCreate: boolean
let switchOwnerOnCreate: boolean
let paypalEnabled: boolean
let musicCost: number
let creditsUnavailable: boolean
let creator: string
const reply = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status })
const drain = async () => { for (let i = 0; i < 8; i++) { await new Promise(resolve => setTimeout(resolve, 0)); await nextTick() } }

beforeEach(() => {
  resetCreatorSession(); localStorage.clear(); sessionStorage.clear()
  setLocale('zh-CN')
  calls = []; stripeStatus = 'PAID'; stripeCurrent = 'PAID'; historyUnavailable = ''; failCreate = false; switchOwnerOnCreate = false; paypalEnabled = false; creator = 'owner'
  musicCost = 15; creditsUnavailable = false
  vi.stubGlobal('fetch', vi.fn(async (input: string, init: RequestInit = {}) => {
    const path = input.replace('/api/', ''), method = init.method || 'GET'; calls.push(`${method} ${path}`)
    const order = { orderId: id, status: stripeStatus, credits: 300, createdAt: '2026-11-09T05:00:00Z' }
    if (path === 'public/csrf') return reply({ token: 'csrf' })
    if (path === 'public/session') return reply({ creatorId: creator })
    if (path === 'app/credits') {
      if (creditsUnavailable) throw new TypeError('isolated price service unavailable')
      return reply({ enabled: true, balance: stripeCurrent === 'PAID' ? 300 : 0, musicCost, lyricsCost: 2, rewriteCost: 1, downloadCost: 10 })
    }
    if (path === 'app/stripe/catalog') return reply({ enabled: true, packages: [pack] })
    if (path === 'app/stripe/membership') return reply({ available: false, plans: [] })
    if (path.startsWith('app/membership/bills?')) return reply({items:[],hasMore:false})
    if (path === 'app/paypal/catalog') return reply({ enabled: paypalEnabled, packages: paypalEnabled ? [pack] : [] })
    if (path === 'app/payments/catalog') return reply({ enabled: false, packages: [] })
    if (path === 'app/paypal/sdk-config') return reply({ enabled: false, clientId: '', environment: 'production' })
    if (path.endsWith('/orders') && method === 'GET') {
      if (path === historyUnavailable) throw new TypeError('isolated network failure')
      if (path === 'app/stripe/orders') return reply({ orders: [order] })
      return reply({ orders: [] })
    }
    if (path === `app/stripe/orders/${id}`) return reply({ ...order, status: stripeCurrent })
    if (path === `app/stripe/orders/${id}/resume` && method === 'POST') return reply({ ...order, status: stripeCurrent })
    if (path === 'app/stripe/orders' && method === 'POST') {
      if (failCreate) throw new TypeError('result unknown')
      if (switchOwnerOnCreate) { creator = 'other-owner'; resetCreatorSession(); await ensureCreator() }
      return reply({ orderId: id, checkoutUrl: 'https://untrusted.example/checkout' })
    }
    throw new Error(`Unexpected isolated request: ${method} ${path}`)
  }))
})

afterEach(() => { app?.unmount(); app = undefined; vi.unstubAllGlobals(); vi.clearAllMocks(); resetCreatorSession() })

async function mount(component: typeof RechargePage | typeof CreditsPanel) {
  const root = document.createElement('div'); app = createApp(component)
  app.component('RouterLink', defineComponent({ props: ['to'], setup(props, { slots }) { return () => h('a', { href: props.to }, slots.default?.()) } }))
  app.mount(root); await drain(); return root
}

describe('Stripe recharge and account with the real HTTP decoder', () => {
  it('shows the full Chinese credit rules beside the packs using server prices', async () => {
    musicCost = 5
    const root = await mount(RechargePage)
    const rules = root.querySelector('[data-testid="credit-usage-rules"]')?.textContent ?? ''
    expect(rules).toContain('每首歌首次生成歌词免费')
    expect(rules).toContain('每成功生成一次音乐，该歌曲可再免费生成一次歌词')
    expect(rules).toContain('整首歌词重写：2 积分 / 次')
    expect(rules).toContain('生成音乐：5 积分 / 次')
    expect(rules).toContain('每首作品首次下载：10 积分；同一作品后续下载免费')
    expect(rules).toContain('AI 改写描述：每天前 5 次免费，之后每次 1 积分')
    expect(rules).toContain('歌词选段改写共用这 5 次免费额度')
  })

  it('shows the same pricing policy in English', async () => {
    setLocale('en')
    musicCost = 5
    const root = await mount(RechargePage)
    const rules = root.querySelector('[data-testid="credit-usage-rules"]')?.textContent ?? ''
    expect(rules).toContain('The first lyric generation for each song is free')
    expect(rules).toContain('Each successful music generation gives that song one more free lyric generation')
    expect(rules).toContain('Rewrite the whole song’s lyrics: 2 credits each')
    expect(rules).toContain('Generate music: 5 credits each')
    expect(rules).toContain('First download of each work: 10 credits; later downloads of the same work are free')
    expect(rules).toContain('AI description rewrites: the first 5 each day are free, then 1 credit each')
    expect(rules).toContain('Selected lyric rewrites share this daily free allowance')
  })

  it('shows the server song price of five and derives all generation estimates without changing USD package snapshots', async () => {
    musicCost = 5
    const root = await mount(RechargePage)
    expect(root.querySelector('.credit-usage')?.textContent).toContain('生成音乐：5 积分 / 次')
    expect([...root.querySelectorAll('.plan-info')].map(element => element.textContent?.trim())).toEqual([
      '约可生成 20 次歌曲', '约可生成 60 次歌曲', '约可生成 140 次歌曲',
    ])
    expect(root.textContent).toContain('$25.90')
    expect(root.querySelector('button.pay-button')?.textContent).toContain('银行卡')
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it.each([0, -5])('hides song price and estimates when the server price is invalid: %s', async price => {
    musicCost = price
    const root = await mount(RechargePage)
    expect(root.querySelector('.balance small')).toBeNull()
    expect(root.querySelectorAll('.plan-info')).toHaveLength(0)
    expect(root.textContent).toContain('$25.90')
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it('does not invent an old fallback generation price when the credits API cannot be read', async () => {
    creditsUnavailable = true
    const root = await mount(RechargePage)
    expect(root.querySelector('.balance small')).toBeNull()
    expect(root.querySelectorAll('.plan-info')).toHaveLength(0)
    expect(root.textContent).not.toContain('15 积分')
    expect(root.querySelector('[data-testid="credit-usage-rules"]')?.textContent).toContain('价格暂不可用')
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it('shows the actual USD snapshot and enables Stripe without creating an order on mount', async () => {
    const root = await mount(RechargePage)
    expect(root.textContent).toContain('USD')
    expect(root.textContent).toContain('$25.90')
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')?.disabled).toBe(false)
    expect(root.querySelector('button.pay-button')?.textContent).toContain('银行卡')
    expect(calls.filter(call => call.startsWith('POST '))).toEqual(['POST public/session'])
  })

  it.each(['PENDING', 'CREATING', 'UNKNOWN'])('keeps new purchases closed for unresolved Stripe state %s', async status => {
    stripeStatus = status; stripeCurrent = status
    const root = await mount(RechargePage)
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')?.disabled).toBe(true)
    expect(root.textContent).toContain('有订单需要核对')
    expect(calls).toContain(`GET app/stripe/orders/${id}`)
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it.each(['app/stripe/orders', 'app/paypal/orders', 'app/payments/orders'])('closes Stripe new purchases when history is unavailable at %s', async path => {
    historyUnavailable = path
    const root = await mount(RechargePage)
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')?.disabled).toBe(true)
    expect(root.textContent).toContain('暂时无法确认订单状态')
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it('accepts a late server-confirmed payment without issuing client-side credit or capture writes', async () => {
    stripeStatus = 'PENDING'; stripeCurrent = 'PAID'
    const root = await mount(RechargePage)
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')?.disabled).toBe(false)
    expect(root.textContent).not.toContain('有订单需要核对')
    expect(calls.filter(call => call === 'GET app/credits')).toHaveLength(2)
    expect(calls.filter(call => call.startsWith('POST '))).toEqual(['POST public/session'])
  })

  it('does not retry an unknown order creation and disables further clicks', async () => {
    failCreate = true
    const root = await mount(RechargePage)
    root.querySelector<HTMLButtonElement>('button.pay-button')!.click(); await drain()
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
    expect(root.textContent).toContain('订单状态暂时无法确认')
    root.querySelector<HTMLButtonElement>('button.pay-button')!.click(); await drain()
    expect(calls.filter(call => call === 'POST app/stripe/orders')).toHaveLength(1)
    expect(readPendingOrders(localStorage, 'owner', 'stripe')).toEqual([])
  })

  it('blocks a returned checkout URL outside Stripe and preserves its order for recovery', async () => {
    const root = await mount(RechargePage)
    root.querySelector<HTMLButtonElement>('button.pay-button')!.click(); await drain()
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
    expect(root.textContent).toContain('订单状态暂时无法确认')
    expect(readPendingOrders(localStorage, 'owner', 'stripe')).toEqual([id])
    expect(readPendingOrders(localStorage, 'owner', 'paypal')).toEqual([])
  })

  it('submits only one Stripe order for two immediate clicks', async () => {
    const root = await mount(RechargePage)
    const button = root.querySelector<HTMLButtonElement>('button.pay-button')!
    button.click(); button.click(); await drain()
    expect(calls.filter(call => call === 'POST app/stripe/orders')).toHaveLength(1)
    expect(button.disabled).toBe(true)
  })

  it('does not save an old owner payment into either identity after an account switch', async () => {
    switchOwnerOnCreate = true
    const root = await mount(RechargePage)
    root.querySelector<HTMLButtonElement>('button.pay-button')!.click(); await drain()
    expect(root.querySelector<HTMLButtonElement>('button.pay-button')!.disabled).toBe(true)
    expect(root.textContent).toContain('订单状态暂时无法确认')
    expect(readPendingOrders(localStorage, 'owner', 'stripe')).toEqual([])
    expect(readPendingOrders(localStorage, 'other-owner', 'stripe')).toEqual([])
    expect(calls.filter(call => call === 'POST app/stripe/orders')).toHaveLength(1)
  })

  it('shows Stripe paid history through the account page without invoking PayPal capture', async () => {
    const root = await mount(CreditsPanel)
    const cards = [...root.querySelectorAll('.orders li')]
    expect(cards).toHaveLength(1)
    expect(cards[0]?.textContent).toContain('付款方式未记录')
    expect(cards[0]?.textContent).not.toMatch(/stripe|airwallex/i)
    expect(cards[0]?.textContent).toContain('支付已确认')
    expect(cards[0]?.textContent).toContain('300')
    expect(calls.some(call => call.includes('/capture'))).toBe(false)
    expect(calls).not.toContain('POST app/stripe/orders')
  })

  it.each([
    { page: 'recharge', component: RechargePage, button: '.resume-payment' },
    { page: 'account', component: CreditsPanel, button: '.order-action.primary' },
  ])('keeps the original order visible while its payment is being checked on $page', async ({ component, button }) => {
    stripeStatus = stripeCurrent = 'PENDING'
    const root = await mount(component)
    root.querySelector<HTMLButtonElement>(button)!.click()
    await drain()

    expect(calls).toContain(`POST app/stripe/orders/${id}/resume`)
    expect([...root.querySelectorAll('[role="status"]')].map(status => status.textContent))
      .toContain('原订单仍在核对中，请勿重复付款。')
    expect(root.querySelector(button)).not.toBeNull()
    expect(root.querySelector('[role="alert"]')).toBeNull()
    expect(calls).not.toContain('POST app/stripe/orders')
  })
})
