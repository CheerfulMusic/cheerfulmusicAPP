// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import IdentityPage from '../src/modules/identity/pages/IdentityPage.vue'
import { setLocale } from '../src/shared/i18n'
import { hideLoginDialog, loginDialogGoogleLink, loginDialogOpen } from '../src/shared/identity/login-dialog'

vi.mock('../src/shared/http/api-client', () => ({
  ensureCreator: async () => 'test-creator',
  requestJson: vi.fn(),
}))
vi.mock('../src/shared/player/store', () => ({
  usePlayer: () => ({ reset: vi.fn() }),
}))
vi.mock('../src/shared/identity/account-state', async () => {
  const { ref } = await import('vue')
  return {
    accountState: ref({ enabled: true, authenticated: false }),
    accountLoggingOut: ref(false),
    refreshAccountState: async () => undefined,
    logoutAccount: async () => undefined,
  }
})
vi.mock('../src/shared/identity/logto-state', async () => {
  const { ref } = await import('vue')
  return {
    logtoState: ref({ enabled: true, authenticated: false }),
    refreshLogtoState: async () => undefined,
  }
})

let wrapper: VueWrapper | undefined
beforeEach(() => setLocale('zh-CN'))
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  hideLoginDialog()
})

async function openCallback(query: Record<string, string>) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/account', component: IdentityPage }],
  })
  await router.push({path:'/account', query})
  wrapper = mount(IdentityPage, { global: { plugins: [router], stubs: { CreditsPanel: true } } })
  await flushPromises()
  expect(router.currentRoute.value.query).toEqual({})
  return wrapper
}

describe('account verification after sign-in redirects', () => {
  it('lets a user choose their original sign-in method after a Google ownership check', async () => {
    const page = await openCallback({ google: 'verification_required' })
    expect(page.get('[role="status"]').text()).toContain('请使用该账号原来的登录方式完成验证')
    expect(loginDialogOpen.value).toBe(false)
  })

  it('keeps the Logto email-code prompt separate', async () => {
    const page = await openCallback({ logto: 'verification_required' })
    expect(page.get('[role="status"]').text()).toContain('站内邮箱验证码')
    expect(loginDialogOpen.value).toBe(true)
    expect(loginDialogGoogleLink.value).toBe(false)
  })

  it('can still finish a Google binding started by an older server', async () => {
    await openCallback({ google: 'link_required' })
    expect(loginDialogOpen.value).toBe(true)
    expect(loginDialogGoogleLink.value).toBe(true)
  })
})
