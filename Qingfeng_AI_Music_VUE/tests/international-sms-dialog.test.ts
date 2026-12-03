// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { hideLoginDialog, showLoginDialog } from '../src/shared/identity/login-dialog'

const auth = vi.hoisted(() => ({ status: vi.fn(), google: vi.fn(), send: vi.fn(), signIn: vi.fn() }))
vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))
vi.mock('vue-router', () => ({ useRoute: () => ({ fullPath: '/' }) }))
vi.mock('../src/shared/identity/account-state', () => ({ refreshAccountState: auth.google }))
vi.mock('../src/shared/identity/logto-state', () => ({ refreshLogtoState: async () => ({ enabled: false, authenticated: false }), resetLogtoState: () => {} }))
vi.mock('../src/modules/identity/api/google-login', () => ({ beginGoogleLogin: async () => '' }))
vi.mock('../src/modules/identity/api/native-login', () => ({
  readNativeLoginStatus: auth.status,
  sendLoginCode: auth.send,
  signInWithPhone: auth.signIn,
}))

vi.mock('../src/shared/http/api-client', async importOriginal => ({
  ...await importOriginal<typeof import('../src/shared/http/api-client')>(),
  ensureCreator: vi.fn().mockResolvedValue(undefined),
}))

import LoginModal from '../src/modules/identity/components/LoginModal.vue'

let wrapper: VueWrapper | undefined
beforeEach(() => {
  setLocale('zh-CN')
  auth.google.mockResolvedValue({ enabled: false, authenticated: false })
  auth.signIn.mockResolvedValue({ authenticated: true })
  auth.status.mockResolvedValue({
    emailPasswordEnabled: true, passwordResetEnabled: true, emailCodeEnabled: true,
    phoneEnabled: true, phoneInternationalEnabled: true, phoneAllowedRegions: ['CN', 'GB', 'JE'], authenticated: false,
  })
  auth.send.mockResolvedValue({ sent: true, resendAfter: 60 })
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value() { this.open = true } })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value() { this.open = false; this.dispatchEvent(new Event('close')) } })
})
afterEach(() => { hideLoginDialog(); wrapper?.unmount(); wrapper = undefined; vi.clearAllMocks() })

async function phoneDialog() {
  wrapper = mount(LoginModal)
  showLoginDialog()
  await flushPromises()
  await wrapper.findAll('.method-switch button')[1]!.trigger('click')
  return wrapper
}

describe('international SMS sign-in', () => {
  it('opens and loads capabilities if sign-in was requested before the dialog mounted', async () => {
    showLoginDialog()
    wrapper = mount(LoginModal)
    await flushPromises()
    expect(wrapper.get('dialog').element.open).toBe(true)
    expect(auth.status).toHaveBeenCalledOnce()
  })

  it('allows an approved number while the separate Google status is still pending', async () => {
    setLocale('en')
    const pendingGoogle = new Promise<{enabled: boolean; authenticated: boolean}>(() => {})
    auth.google.mockReturnValueOnce(pendingGoogle)
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('+86 138 0012 3456')
    expect(dialog.find('.social-button').attributes('disabled')).toBeDefined()
    expect(dialog.find('.send-code').text()).toBe('Send code')
    expect(dialog.find('.send-code').attributes('disabled')).toBeUndefined()
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenCalledWith('phone', '+8613800123456', 'sign-in')
  })

  it('can verify an already sent code after reopening, without sending another SMS', async () => {
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('13800123456')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    await dialog.find('.close-button').trigger('click')
    await flushPromises()
    showLoginDialog()
    await flushPromises()
    await dialog.findAll('.method-switch button')[1]!.trigger('click')
    await dialog.find('#login-phone').setValue('13800123456')
    expect(dialog.find('.send-code').attributes('disabled')).toBeDefined()
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    await flushPromises()
    expect(auth.signIn).toHaveBeenCalledWith('+8613800123456','654321')
    expect(auth.send).toHaveBeenCalledTimes(1)
    expect(dialog.find('dialog').element.open).toBe(false)
  })

  it('does not submit a challenge for a different number', async () => {
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('13800123456')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    await dialog.find('#login-phone').setValue('13800123457')
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    expect(auth.signIn).not.toHaveBeenCalled()
    expect(dialog.find('#login-feedback').text()).toContain('请先发送验证码')
  })

  it('recovers after a failed native status request while preserving the phone input', async () => {
    auth.status.mockRejectedValueOnce(new Error('network'))
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('13800123456')
    expect(dialog.find('.send-code').attributes('disabled')).toBeDefined()
    await dialog.find('.retry-status').trigger('click')
    await flushPromises()
    expect(dialog.find('.send-code').attributes('disabled')).toBeUndefined()
    expect((dialog.get('#login-phone').element as HTMLInputElement).value).toBe('13800123456')
    expect(dialog.find('.legal-note a[href="/legal/terms.html"]').exists()).toBe(true)
    expect(dialog.find('.legal-note a[href="/legal/privacy.html"]').exists()).toBe(true)
  })

  it('explains the disabled SMS route and lets the user recheck restored configuration', async () => {
    setLocale('en')
    auth.status.mockResolvedValueOnce({phoneEnabled:false, phoneAllowedRegions:[], emailCodeEnabled:true})
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('13800123456')
    expect(dialog.get('#login-feedback').text()).toContain('SMS sign-in is currently unavailable')
    expect(dialog.find('.send-code').attributes('disabled')).toBeDefined()
    await dialog.find('.retry-status').trigger('click')
    await flushPromises()
    expect(dialog.find('.send-code').attributes('disabled')).toBeUndefined()
    expect(auth.send).not.toHaveBeenCalled()
  })

  it('lets the user recheck a closed SMS region without recommending an unavailable email sign-in', async () => {
    setLocale('en')
    auth.status.mockResolvedValueOnce({
      phoneEnabled: true, phoneAllowedRegions: ['GB'], emailPasswordEnabled: false, emailCodeEnabled: false,
    })
    const dialog = await phoneDialog()
    await dialog.get('#login-phone').setValue('13800123456')
    expect(dialog.get('#login-feedback').text()).toContain('SMS is not available in this region')
    expect(dialog.get('#login-feedback').text()).not.toContain('email')
    expect(dialog.get('.send-code').attributes('disabled')).toBeDefined()
    await dialog.get('.retry-status').trigger('click')
    await flushPromises()
    expect((dialog.get('#login-phone').element as HTMLInputElement).value).toBe('13800123456')
    expect(dialog.get('.send-code').attributes('disabled')).toBeUndefined()
    expect(auth.send).not.toHaveBeenCalled()
  })

  it('discards the local challenge when the server reports expiry', async () => {
    auth.signIn.mockRejectedValueOnce(new ApiError('expired', 409, 'LOGIN_FLOW_EXPIRED'))
    const dialog = await phoneDialog()
    await dialog.find('#login-phone').setValue('13800123456')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    await flushPromises()
    expect(dialog.find('#login-feedback').text()).toContain('验证已过期')
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    expect(auth.signIn).toHaveBeenCalledTimes(1)
  })

  it('sends for approved GB and blocks a Guernsey number entered under the same +44 selector', async () => {
    const dialog = await phoneDialog()
    await dialog.find('.country-selector select').setValue('GB')
    await dialog.find('#login-phone').setValue('07400 123456')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenCalledWith('phone', '+447400123456', 'sign-in')

    await dialog.find('#login-phone').setValue('07911 123456')
    expect(dialog.find('.send-code').attributes('disabled')).toBeDefined()
    expect(dialog.find('#login-feedback').text()).toContain('该地区短信暂未开通')
    await dialog.find('.send-code').trigger('click')
    expect(auth.send).toHaveBeenCalledTimes(1)
  })

  it('keeps other regions visible but closed despite a legacy global international switch', async () => {
    const dialog = await phoneDialog()
    await dialog.find('.country-selector select').setValue('FR')
    await dialog.find('#login-phone').setValue('06 12 34 56 78')
    expect(dialog.find('.send-code').attributes('disabled')).toBeDefined()
    expect(dialog.find('#login-feedback').text()).toContain('该地区短信暂未开通')

    await dialog.find('.country-selector select').setValue('JE')
    await dialog.find('#login-phone').setValue('07797 123456')
    expect(dialog.find('.send-code').attributes('disabled')).toBeUndefined()
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenCalledWith('phone', '+447797123456', 'sign-in')
  })
})
