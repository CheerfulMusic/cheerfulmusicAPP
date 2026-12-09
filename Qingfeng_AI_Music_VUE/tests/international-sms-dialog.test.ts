// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { hideLoginDialog, showGoogleLinkDialog, showLoginDialog } from '../src/shared/identity/login-dialog'

const auth = vi.hoisted(() => ({ status: vi.fn(), google: vi.fn(), send: vi.fn(), signIn: vi.fn(), emailCode: vi.fn(), register: vi.fn(), linkGoogle: vi.fn(), pendingGoogleLink: vi.fn() }))
vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))
vi.mock('vue-router', () => ({ useRoute: () => ({ fullPath: '/' }) }))
vi.mock('../src/shared/identity/account-state', () => ({ refreshAccountState: auth.google }))
vi.mock('../src/shared/identity/logto-state', () => ({ refreshLogtoState: async () => ({ enabled: false, authenticated: false }), resetLogtoState: () => {} }))
vi.mock('../src/modules/identity/api/google-login', () => ({ beginGoogleLogin: async () => '' }))
vi.mock('../src/modules/identity/api/native-login', () => ({
  readNativeLoginStatus: auth.status,
  sendLoginCode: auth.send,
  signInWithPhone: auth.signIn,
  signInWithEmailCode: auth.emailCode,
  linkGoogleWithEmailCode: auth.linkGoogle,
  readPendingGoogleLink: auth.pendingGoogleLink,
  registerWithEmail: auth.register,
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
  auth.register.mockResolvedValue({ authenticated: true })
  auth.linkGoogle.mockResolvedValue({ authenticated: true })
  auth.pendingGoogleLink.mockResolvedValue({ email: 'singer@example.com' })
  auth.status.mockResolvedValue({
    emailPasswordEnabled: true, passwordResetEnabled: true, emailCodeEnabled: true,
    phoneEnabled: true, phoneInternationalEnabled: true, phoneAllowedRegions: ['CN', 'GB', 'JE'], authenticated: false,
  })
  auth.send.mockResolvedValue({ sent: true, resendAfter: 60 })
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value() { this.open = true } })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value() { this.open = false; this.dispatchEvent(new Event('close')) } })
})
afterEach(() => { hideLoginDialog(); wrapper?.unmount(); wrapper = undefined; vi.useRealTimers(); vi.clearAllMocks() })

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
    expect(auth.send).toHaveBeenCalledWith('phone', '+8613800123456', 'sign-in', 'en')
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

  it.each(['phone', 'email'])('discards the %s challenge and allows resending when the server reports expiry', async channel => {
    const signIn = channel === 'phone' ? auth.signIn : auth.emailCode
    signIn.mockRejectedValueOnce(new ApiError('expired', 409, 'LOGIN_FLOW_EXPIRED'))
    auth.status.mockResolvedValueOnce({ emailCodeEnabled: true, emailPasswordEnabled: false, phoneEnabled: true, phoneAllowedRegions: ['CN'] })
    const dialog = await phoneDialog()
    if (channel === 'email') await dialog.findAll('.method-switch button')[0]!.trigger('click')
    await dialog.find(channel === 'phone' ? '#login-phone' : '#login-email').setValue(channel === 'phone' ? '13800123456' : 'singer@example.com')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    await flushPromises()
    expect(dialog.find('#login-feedback').text()).toContain('验证已过期')
    await dialog.find('#login-code').setValue('654321')
    await dialog.find('form').trigger('submit')
    expect(signIn).toHaveBeenCalledTimes(1)
    expect(dialog.get('.send-code').attributes('disabled')).toBeUndefined()
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenCalledTimes(2)
  })

  it('sends for approved GB and blocks a Guernsey number entered under the same +44 selector', async () => {
    const dialog = await phoneDialog()
    await dialog.find('.country-selector select').setValue('GB')
    await dialog.find('#login-phone').setValue('07400 123456')
    await dialog.find('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenCalledWith('phone', '+447400123456', 'sign-in', 'zh-CN')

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
    expect(auth.send).toHaveBeenCalledWith('phone', '+447797123456', 'sign-in', 'zh-CN')
  })
})

describe('directory queue', () => {
  const directoryBusy = (retryAfter = 2) => new ApiError('busy', 429, 'LOGIN_DIRECTORY_BUSY', retryAfter)

  it('waits for the advertised interval and retries the same code request', async () => {
    setLocale('en')
    auth.send.mockRejectedValueOnce(directoryBusy(3))
    const dialog = await phoneDialog()
    await dialog.get('#login-phone').setValue('13800123456')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    expect(dialog.get('#login-feedback').text()).toContain('Your request is waiting.')
    await vi.advanceTimersByTimeAsync(2999)
    expect(auth.send).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(301)
    expect(auth.send.mock.calls).toEqual([
      ['phone', '+8613800123456', 'sign-in', 'en'],
      ['phone', '+8613800123456', 'sign-in', 'en'],
    ])
    expect(dialog.get('#login-feedback').text()).toContain('Code sent.')
  })

  it('keeps the original registration password and verification code while waiting', async () => {
    auth.register.mockRejectedValueOnce(directoryBusy())
    wrapper = mount(LoginModal)
    showLoginDialog()
    await flushPromises()
    await wrapper.get('.register-option button').trigger('click')
    await wrapper.get('#login-email').setValue('singer@example.com')
    await wrapper.get('.send-code').trigger('click')
    await flushPromises()
    await wrapper.get('#login-code').setValue('654321')
    await wrapper.get('#login-password').setValue('  Password 9  ')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('#login-feedback').text()).toContain('正在排队')
    await vi.advanceTimersByTimeAsync(2300)
    expect(auth.register.mock.calls).toEqual([
      ['singer@example.com', '  Password 9  ', '654321'],
      ['singer@example.com', '  Password 9  ', '654321'],
    ])
    expect(auth.send).toHaveBeenCalledTimes(1)
  })

  it('uses the registration dialog language each time a code is sent', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    setLocale('en')
    wrapper = mount(LoginModal)
    showLoginDialog()
    await flushPromises()
    await wrapper.get('.register-option button').trigger('click')
    await wrapper.get('#login-email').setValue('singer@example.com')
    await wrapper.get('.send-code').trigger('click')
    await flushPromises()

    setLocale('zh-CN')
    await vi.advanceTimersByTimeAsync(61_000)
    await wrapper.get('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send.mock.calls).toEqual([
      ['email', 'singer@example.com', 'register', 'en'],
      ['email', 'singer@example.com', 'register', 'zh-CN'],
    ])
  })

  it.each([
    ['recipient cooldown', new ApiError('limited', 429, 'LOGIN_RATE_LIMITED', 2)],
    ['unavailable directory', new ApiError('unavailable', 503, 'LOGIN_UNAVAILABLE')],
    ['network error', new TypeError('network')],
    ['longer wait than the dialog budget', directoryBusy(30)],
  ])('does not replay a request after %s', async (_kind, failure) => {
    auth.send.mockRejectedValueOnce(failure)
    const dialog = await phoneDialog()
    await dialog.get('#login-phone').setValue('13800123456')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(20000)
    expect(auth.send).toHaveBeenCalledTimes(1)
  })

  it('stops waiting once a user closes the dialog', async () => {
    auth.send.mockRejectedValueOnce(directoryBusy())
    const dialog = await phoneDialog()
    await dialog.get('#login-phone').setValue('13800123456')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    await dialog.get('.close-button').trigger('click')
    await vi.advanceTimersByTimeAsync(2300)
    expect(auth.send).toHaveBeenCalledTimes(1)
  })

  it('cancels a queued request when the recipient changes', async () => {
    auth.send.mockRejectedValueOnce(directoryBusy())
    const dialog = await phoneDialog()
    const input = dialog.get<HTMLInputElement>('#login-phone')
    await input.setValue('13800123456')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    input.element.value = '13800123457'
    input.element.dispatchEvent(new Event('input', { bubbles: true }))
    await vi.advanceTimersByTimeAsync(2300)
    expect(auth.send).toHaveBeenCalledTimes(1)
    expect(dialog.get('#login-feedback').text()).not.toContain('正在排队')
  })

  it('returns control after at most six additional tries', async () => {
    auth.send.mockRejectedValue(directoryBusy())
    const dialog = await phoneDialog()
    await dialog.get('#login-phone').setValue('13800123456')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    await dialog.get('.send-code').trigger('click')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(20000)
    expect(auth.send).toHaveBeenCalledTimes(7)
    expect(dialog.get('#login-feedback').text()).toBe('登录请求较多，请稍后重试。')
  })
})


describe('explicit Google binding', () => {
  it('uses only the binding challenge and action, with no signup or phone controls', async () => {
    setLocale('en')
    let resolvePending!: (value: { email: string }) => void
    auth.pendingGoogleLink.mockReturnValueOnce(new Promise(resolve => { resolvePending = resolve }))
    showGoogleLinkDialog()
    wrapper = mount(LoginModal)
    await flushPromises()
    expect(wrapper.get('#login-title').text()).toBe('Link Google account')
    expect(wrapper.get('#login-description').text()).toContain('your existing account')
    expect(wrapper.find('.social-options').exists()).toBe(false)
    expect(wrapper.find('.method-switch').exists()).toBe(false)
    expect(wrapper.find('#login-password').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('sign up')
    expect(wrapper.get('dialog').attributes('aria-describedby')).toBe('login-description')

    const address = wrapper.get<HTMLInputElement>('#login-email')
    expect(address.element.readOnly).toBe(true)
    expect(address.element.value).toBe('')
    expect(wrapper.get('#login-code').attributes('disabled')).toBeDefined()
    expect(wrapper.get('.send-code').attributes('disabled')).toBeDefined()
    expect(wrapper.get('button[type="submit"]').attributes('disabled')).toBeDefined()
    resolvePending({ email: 'Singer@example.com' })
    await flushPromises()
    expect(address.element.value).toBe('singer@example.com')

    await address.setValue('other@example.com')
    await wrapper.get('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send.mock.calls).toEqual([['email', 'singer@example.com', 'google-link', 'en']])
    expect(auth.linkGoogle).not.toHaveBeenCalled()
    await wrapper.get('#login-code').setValue('654321')
    expect(wrapper.get('button[type="submit"]').text()).toBe('Link Google account')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(auth.linkGoogle.mock.calls).toEqual([['singer@example.com', '654321']])
    expect(auth.emailCode).not.toHaveBeenCalled()
    expect(auth.register).not.toHaveBeenCalled()
    expect(wrapper.get('dialog').element.open).toBe(false)

    showLoginDialog()
    await flushPromises()
    expect(wrapper.get('#login-title').text()).not.toBe('Link Google account')
    expect(wrapper.find('.social-options').exists()).toBe(true)
    expect(wrapper.get<HTMLInputElement>('#login-email').element.readOnly).toBe(false)
    expect(wrapper.get<HTMLInputElement>('#login-email').element.value).toBe('')
    expect(auth.pendingGoogleLink).toHaveBeenCalledOnce()
    await wrapper.get('.alternate-mode').trigger('click')
    await wrapper.get('#login-email').setValue('singer@example.com')
    await wrapper.get('.send-code').trigger('click')
    await flushPromises()
    expect(auth.send).toHaveBeenLastCalledWith('email', 'singer@example.com', 'sign-in', 'en')
  })

  it('keeps binding unavailable when the Google authorization has expired', async () => {
    auth.pendingGoogleLink.mockRejectedValueOnce(new ApiError('expired', 409, 'LOGIN_FLOW_EXPIRED'))
    showGoogleLinkDialog()
    wrapper = mount(LoginModal)
    await flushPromises()
    expect(wrapper.get('#login-feedback').text()).toContain('重新使用 Google 登录')
    expect(wrapper.get('.send-code').attributes('disabled')).toBeDefined()
    expect(wrapper.get('button[type="submit"]').attributes('disabled')).toBeDefined()
    await wrapper.get('form').trigger('submit')
    expect(auth.send).not.toHaveBeenCalled()
    expect(auth.linkGoogle).not.toHaveBeenCalled()
  })
})
