// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import {
  detectDistributionAcceptance, distributionCheckout, distributionLocalAcceptance, distributionPageApi,
  type CheckoutOption,
} from '../src/modules/distribution/api'

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status })

afterEach(() => {
  distributionLocalAcceptance.value = false
  vi.unstubAllGlobals()
})

it('uses the loopback acceptance routes and existing session for the selected recording and payment', async () => {
  const recording = { workId: 'work', assetId: 'version-2', title: 'My recording', version: 2, coverId: null }
  const order = { id: 'release', recording, payment: 'PAID' }
  const choice: CheckoutOption = { method: 'CARD', currency: 'USD', amountMinor: 1, platformAmounts: { apple: 1 } }
  const fetch = vi.fn<(path: string, request: RequestInit) => Promise<Response>>()
    .mockResolvedValueOnce(json({ localAcceptance: true }))
    .mockResolvedValueOnce(json({ recordings: [recording], hasMore: false }))
    .mockResolvedValueOnce(json({ token: 'fixture-csrf' }))
    .mockResolvedValueOnce(json({ ...order, payment: 'PENDING' }))
    .mockResolvedValueOnce(json({ token: 'fixture-csrf' }))
    .mockResolvedValueOnce(json({ order, checkoutUrl: null }))
  vi.stubGlobal('fetch', fetch)

  await detectDistributionAcceptance()
  const api = distributionPageApi.value
  expect((await api.songs(0)).recordings).toEqual([recording])
  await api.create(recording, ['apple'], 'request', 'terms', 0)
  await expect(distributionCheckout('release', choice)).resolves.toEqual({ order, checkoutUrl: null })
  expect(fetch.mock.calls.map(([path, request]) => [path, request.method])).toEqual([
    ['/api/app/distribution-acceptance/status', 'GET'],
    ['/api/app/distribution-acceptance/songs?page=0', 'GET'],
    ['/api/public/csrf', 'GET'],
    ['/api/app/distribution-acceptance/orders', 'POST'],
    ['/api/public/csrf', 'GET'],
    ['/api/app/distribution-acceptance/orders/release/checkout', 'POST'],
  ])
  expect(fetch.mock.calls[3][1]).toMatchObject({ headers: { 'X-XSRF-TOKEN': 'fixture-csrf' },
    body: JSON.stringify({ workId: 'work', assetId: 'version-2', platforms: ['apple'], requestKey: 'request', termsVersion: 'terms', catalogRevision: 0 }) })
})

it('keeps acceptance off when the current backend has no acceptance endpoint', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({}, 404)))
  await detectDistributionAcceptance()
  expect(distributionLocalAcceptance.value).toBe(false)
})
