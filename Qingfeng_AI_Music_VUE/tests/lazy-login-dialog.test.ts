// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'

const imports = vi.hoisted(() => ({ load: vi.fn() }))
vi.mock('vue-router', () => ({ useRoute: () => ({ fullPath: '/' }) }))

let wrapper: VueWrapper | undefined
let state: typeof import('../src/shared/identity/login-dialog')
let opener: HTMLButtonElement
beforeEach(async () => {
  vi.resetModules()
  imports.load.mockReset().mockResolvedValue(undefined)
  vi.doMock('../src/modules/identity/components/LoginModal.vue', async () => {
    await imports.load()
    return { default: { template: '<div data-testid="real-login" />' } }
  })
  state = await import('../src/shared/identity/login-dialog')
  const { setLocale } = await import('../src/shared/i18n')
  setLocale('zh-CN')
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value() { this.open = true } })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value() {
    if (this.open) { this.open = false; this.dispatchEvent(new Event('close')) }
  } })
  opener = document.createElement('button')
  document.body.append(opener)
  opener.focus()
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined; opener.remove(); state.hideLoginDialog(); vi.useRealTimers() })

async function render() {
  const component = await import('../src/modules/identity/components/LazyLoginModal.vue')
  wrapper = mount(component.default, { attachTo: document.body })
  await flushPromises()
  return wrapper
}

describe('on-demand login', () => {
  it('does not download login code until requested, then keeps it mounted on close', async () => {
    const dialog = await render()
    expect(imports.load).not.toHaveBeenCalled()
    state.showLoginDialog()
    await flushPromises()
    expect(imports.load).toHaveBeenCalledOnce()
    expect(dialog.find('[data-testid="real-login"]').exists()).toBe(true)
    expect(document.activeElement).toBe(opener)
    state.hideLoginDialog()
    await flushPromises()
    state.showLoginDialog()
    await flushPromises()
    expect(dialog.find('[data-testid="real-login"]').exists()).toBe(true)
    expect(imports.load).toHaveBeenCalledOnce()
  })

  it('honors a request made before mounting', async () => {
    state.showLoginDialog()
    const dialog = await render()
    expect(dialog.find('[data-testid="real-login"]').exists()).toBe(true)
    expect(imports.load).toHaveBeenCalledOnce()
  })

  it('lets the user cancel while loading and does not reopen after a late download', async () => {
    let finish!: () => void
    imports.load.mockReturnValue(new Promise<void>(resolve => { finish = resolve }))
    const dialog = await render()
    state.showLoginDialog()
    await flushPromises()
    expect(dialog.get('dialog').element.open).toBe(true)
    await dialog.get('dialog').trigger('cancel')
    expect(state.loginDialogOpen.value).toBe(false)
    expect(document.activeElement).toBe(opener)
    finish()
    await flushPromises()
    expect(state.loginDialogOpen.value).toBe(false)
    expect(dialog.find('[data-testid="real-login"]').exists()).toBe(true)
  })

  it('explains recovery after a failed download without automatically reloading the editor', async () => {
    imports.load.mockRejectedValueOnce(new Error('offline'))
    const dialog = await render()
    state.showLoginDialog()
    await flushPromises()
    expect(dialog.text()).toContain('请先保存当前内容，再重新加载页面。')
    expect(state.loginDialogOpen.value).toBe(true)
    expect(dialog.get('.loader-reload').text()).toBe('重新加载')
    expect(imports.load).toHaveBeenCalledOnce()
    expect(dialog.get('dialog').element.open).toBe(true)
    await dialog.get('.loader-close').trigger('click')
    state.showLoginDialog()
    await flushPromises()
    expect(imports.load).toHaveBeenCalledOnce()
    expect(dialog.find('.loader-reload').exists()).toBe(true)
  })

  it('ends the loading state after 15 seconds and ignores a late response', async () => {
    let finish!: () => void
    imports.load.mockReturnValue(new Promise<void>(resolve => { finish = resolve }))
    const dialog = await render()
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    state.showLoginDialog()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(15000)
    await flushPromises()
    expect(dialog.find('.loader-reload').exists()).toBe(true)
    finish()
    await flushPromises()
    expect(dialog.find('[data-testid="real-login"]').exists()).toBe(false)
  })

  it('clears a pending request when navigating away before loading completes', async () => {
    let finish!: () => void
    imports.load.mockReturnValue(new Promise<void>(resolve => { finish = resolve }))
    await render()
    state.showLoginDialog()
    await flushPromises()
    wrapper!.unmount()
    wrapper = undefined
    expect(state.loginDialogOpen.value).toBe(false)
    finish()
    await flushPromises()
    expect(state.loginDialogOpen.value).toBe(false)
  })
})
