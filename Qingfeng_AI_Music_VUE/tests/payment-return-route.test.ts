// @vitest-environment jsdom
import { beforeAll, expect, it, vi } from 'vitest'
import { router } from '../src/app/router'

beforeAll(() => {
  window.scrollTo = vi.fn()
  vi.stubGlobal('matchMedia', () => ({ matches: false }))
  document.body.innerHTML = '<div id="orders"></div>'
})

it('recognizes existing payment returns, preserving neutral parameters, language and fragments', async () => {
  await router.replace('/recharge?stripe_session_id=cs_existing&lang=en#orders')
  expect(router.currentRoute.value.query).toEqual({ checkout_session_id: 'cs_existing', lang: 'en' })
  expect(router.currentRoute.value.hash).toBe('#orders')
  await router.push('/recharge?checkout_cancelled=1&stripe_cancelled=1')
  expect(router.currentRoute.value.fullPath).toBe('/recharge?checkout_cancelled=1')
  expect(window.location.href).not.toMatch(/stripe_/)
})
