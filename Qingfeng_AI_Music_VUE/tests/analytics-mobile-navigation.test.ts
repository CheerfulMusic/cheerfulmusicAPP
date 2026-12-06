// @vitest-environment happy-dom
import { flushPromises, shallowMount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import PremiumWebLayout from '../src/app/layouts/PremiumWebLayout.vue'

const { access } = vi.hoisted(() => ({ access: vi.fn() }))
vi.mock('../src/modules/analytics/api/analytics', () => ({ analyticsAccess: access }))
vi.mock('../src/shared/identity/account-state', async () => {
  const { ref } = await import('vue')
  return {
    accountState: ref({ authenticated: true, email: 'viewer@example.com' }),
    ensureAccountState: vi.fn(async () => {}),
    refreshAccountState: vi.fn(async () => {}),
  }
})
vi.mock('../src/shared/identity/logto-state', async () => {
  const { ref } = await import('vue')
  return {
    logtoState: ref({ authenticated: false }),
    refreshLogtoState: vi.fn(async () => {}),
  }
})
vi.mock('../src/shared/identity/credit-balance', async () => {
  const { ref } = await import('vue')
  return { creditBalance: ref(null), refreshCreditBalance: vi.fn(async () => {}) }
})
vi.mock('/brand/header-lockup.svg', () => ({ default: '/brand/header-lockup.svg' }))
vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))

afterEach(() => { vi.unstubAllGlobals(); access.mockReset() })

it('offers the dashboard in the mobile More menu only after access is confirmed and retries on reopening', async () => {
  vi.stubGlobal('matchMedia', () => Object.assign(new EventTarget(), { matches: true }))
  access.mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce({ allowed: true })
    .mockResolvedValueOnce({ allowed: false })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'home', component: { template: '<div />' } },
      { path: '/analytics', name: 'analytics', component: { template: '<div />' } },
      { path: '/:pathMatch(.*)*', component: { template: '<div />' } },
    ],
  })
  await router.push('/')
  const wrapper = shallowMount(PremiumWebLayout, { global: { plugins: [createPinia(), router], stubs: { RouterLink: false } } })
  const link = () => wrapper.find('.consumer-mobile-menu a[href="/analytics"]')
  try {
    expect(access).not.toHaveBeenCalled()
    await wrapper.get('.mobile-menu-toggle').trigger('click')
    await flushPromises()
    expect(link().exists()).toBe(false)

    await wrapper.get('.consumer-menu-close').trigger('click')
    await wrapper.get('.mobile-menu-toggle').trigger('click')
    await flushPromises()
    expect(link().exists()).toBe(true)
    await link().trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('analytics')
    expect(wrapper.find('.consumer-mobile-menu').exists()).toBe(false)

    await wrapper.get('.mobile-menu-toggle').trigger('click')
    await flushPromises()
    expect(link().exists()).toBe(false)
  } finally {
    wrapper.unmount()
  }
})
