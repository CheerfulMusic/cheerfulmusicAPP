// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import UserAccountMenu from '../src/shared/ui/UserAccountMenu.vue'

const { logout, account, loggingOut, logto, analyticsAccess } = vi.hoisted(() => ({
  logout: vi.fn(),
  account: { value: { authenticated: true, email: 'artist@example.com', name: 'Artist' } },
  loggingOut: { __v_isRef: true, value: false },
  logto: { __v_isRef: true, value: { authenticated: false } },
  analyticsAccess: vi.fn(async () => ({ allowed: false })),
}))
vi.mock('../src/shared/identity/account-state', () => ({ accountState: account, accountLoggingOut: loggingOut, logoutAccount: logout }))
vi.mock('../src/shared/identity/logto-state', () => ({ logtoState: logto }))
vi.mock('../src/modules/analytics/api/analytics', () => ({ analyticsAccess }))

let wrapper: VueWrapper | undefined
beforeEach(() => { logout.mockReset(); loggingOut.value = false })
afterEach(() => { wrapper?.unmount(); wrapper = undefined; document.body.replaceChildren() })

async function openMenu() {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:pathMatch(.*)*', component: { template: '<main />' } }] })
  await router.push('/'); await router.isReady()
  wrapper = mount(UserAccountMenu, { attachTo: document.body, global: { plugins: [router] } })
  await wrapper.get('.account-trigger').trigger('click')
  await flushPromises()
  expect(document.activeElement).toBe(wrapper.get('nav a').element)
  return wrapper
}

it('places credit history immediately after orders in the account menu',async()=>{
 const menu=await openMenu();const links=menu.findAll('nav a').map(link=>link.attributes('href'))
 expect(links[links.indexOf('/account/orders')+1]).toBe('/account/credits')
})

describe('account menu logout interactions', () => {
  it.each(['mouse', 'touch'])('keeps logout clickable when a %s press blurs a link without focusing a button', async pointerType => {
    logout.mockRejectedValueOnce(new Error('offline'))
    const menu = await openMenu()
    const button = menu.get('.account-sign-out')
    await button.trigger('pointerdown', { pointerType })
    await menu.get('nav a').trigger('focusout', { relatedTarget: null })
    expect(menu.find('.account-sign-out').exists()).toBe(true)
    await button.trigger('pointerup', { pointerType })
    await button.trigger('click')
    await flushPromises()
    expect(logout).toHaveBeenCalledTimes(1)
    expect(menu.get('[role="alert"]').text()).toBe('暂时无法退出登录，请稍后重试。')
  })

  it('keeps the menu open when focus moves to logout and closes when Tab leaves it', async () => {
    const menu = await openMenu()
    const button = menu.get('.account-sign-out')
    await menu.get('nav a').trigger('focusout', { relatedTarget: button.element })
    expect(menu.find('nav').exists()).toBe(true)
    const outside = document.createElement('button'); document.body.append(outside)
    await button.trigger('focusout', { relatedTarget: outside })
    expect(menu.find('nav').exists()).toBe(false)
  })

  it.each(['outside', 'Escape', 'blur'])('closes on %s without attempting logout', async action => {
    const menu = await openMenu()
    if (action === 'outside') document.body.dispatchEvent(new Event('pointerdown', { bubbles: true }))
    else if (action === 'blur') window.dispatchEvent(new Event('blur'))
    else await menu.get('nav a').trigger('keydown', { key: 'Escape' })
    await flushPromises()
    expect(menu.find('nav').exists()).toBe(false)
    expect(logout).not.toHaveBeenCalled()
    if (action === 'Escape') expect(document.activeElement).toBe(menu.get('.account-trigger').element)
  })
})
