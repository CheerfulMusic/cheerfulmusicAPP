// @vitest-environment jsdom
import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import MonthlyMembership from '../src/modules/identity/pages/MonthlyMembership.vue'
import { requestJson } from '../src/shared/http/api-client'

vi.mock('../src/shared/http/api-client', () => ({ requestJson: vi.fn() }))
const request = vi.mocked(requestJson)
const settle = async () => { await Promise.resolve(); await nextTick() }
afterEach(() => { request.mockReset(); history.replaceState({}, '', '/') })

it('waits for the paid period on return and never starts another purchase automatically', async () => {
  history.replaceState({}, '', '/recharge?membership=return')
  request.mockResolvedValue({available: true, status: 'processing', plan: 'basic'})
  const root = document.createElement('div')
  const app = createApp(MonthlyMembership)
  app.mount(root)
  await settle()
  expect(root.textContent).toContain('Stripe')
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
