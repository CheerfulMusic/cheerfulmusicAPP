// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expect, it, vi } from 'vitest'
import UserAccountMenu from '../src/shared/ui/UserAccountMenu.vue'

vi.mock('../src/shared/i18n', () => ({ t: (message: string) => message }))
vi.mock('../src/shared/identity/account-state', async () => {
  const { ref } = await import('vue')
  return { accountState: ref({ authenticated: false }), accountLoggingOut: ref(false), logoutAccount: vi.fn() }
})
vi.mock('../src/shared/identity/logto-state', async () => ({
  logtoState: (await import('vue')).ref({ authenticated: true, name: '音乐人' }),
}))
vi.mock('../src/modules/analytics/api/analytics', () => ({
  analyticsAccess: async () => ({ allowed: false }),
}))

it('opens my orders from the account menu and closes the menu after navigation', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/:pathMatch(.*)*', component: { template: '<main />' } }],
  })
  await router.push('/account')
  const wrapper = mount(UserAccountMenu, { global: { plugins: [router] } })
  try {
    const trigger = wrapper.get('button[aria-controls="user-account-panel"]')
    await trigger.trigger('click')
    const orders = wrapper.get('nav a[href="/account?view=orders"]')
    expect(orders.text()).toBe('我的订单')
    await orders.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/account?view=orders')
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(wrapper.find('nav').exists()).toBe(false)
  } finally {
    wrapper.unmount()
  }
})
