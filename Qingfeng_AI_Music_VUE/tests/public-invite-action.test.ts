// @vitest-environment happy-dom
import { createApp, h, nextTick } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import Gate from '../src/modules/beta-access/BetaAccessGate.vue'
import { enterInvite, readInviteStatus, type InviteStatus } from '../src/modules/beta-access/api'
import { locale, setLocale } from '../src/shared/i18n'
import { homeSeo } from '../src/shared/i18n/home-seo'
vi.mock('../src/modules/artist/api/artist', async importOriginal => ({
 ...await importOriginal<typeof import('../src/modules/artist/api/artist')>(),
 listDiscoverSongs: vi.fn(async () => ({ songs: [
   { song: { id: 'test-release', version: 2, title: '示例作品' }, stageName: '测试歌手' },
 ], hasMore: false })),
}))
vi.mock('../src/modules/beta-access/api', () => ({
 readInviteStatus: vi.fn(async () => ({ enabled: true, admitted: false, csrfToken: 'test', expiresAt: '' })),
 enterInvite: vi.fn(), InviteError: class extends Error {}
}))
it('opens the invite input when a protected action is requested on a public page', async () => {
 const show = vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function(this: HTMLDialogElement) { this.open = true })
 const host = document.createElement('div'); document.body.append(host)
 const app = createApp(Gate, { publicAccess: true }); app.mount(host)
 try {
  await nextTick(); expect(show).not.toHaveBeenCalled()
  window.dispatchEvent(new Event('qingfeng:invite-required'))
  await new Promise(resolve => setTimeout(resolve, 0)); await nextTick()
  expect(host.querySelector('dialog')?.open).toBe(true)
  expect(host.querySelector('input')).not.toBeNull()
  expect(host.querySelector('.beta-access-intro [data-nosnippet]')).toBeNull()
 } finally { app.unmount(); host.remove(); vi.restoreAllMocks() }
})

vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))

it.each([true, false])('keeps the homepage invitation closed for admitted visitors (gate enabled: %s)', async enabled => {
 const show = vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function(this: HTMLDialogElement) { this.open = true })
 let resolveStatus!: (status: InviteStatus) => void
 vi.mocked(readInviteStatus).mockReturnValueOnce(new Promise(resolve => { resolveStatus = resolve }))
 const host = document.createElement('div'); document.body.append(host)
 const app = createApp({ render: () => h(Gate, { homeBrand: '青妙Ai' }, () => h('p', 'Protected app')) })
 app.mount(host)
 try {
  await nextTick()
  expect(show).not.toHaveBeenCalled()
  expect(host.querySelector('.beta-access-screen [role="status"]')).not.toBeNull()
  expect(host.textContent).not.toContain('Protected app')
  resolveStatus({ enabled, admitted: true, csrfToken: 'test', expiresAt: enabled ? new Date(Date.now() + 60000).toISOString() : '' })
  await flushPromises()
  expect(show).not.toHaveBeenCalled()
  expect(host.textContent).toContain('Protected app')
 } finally { app.unmount(); host.remove(); vi.restoreAllMocks() }
})

it('opens the localized homepage invite when the server requires an invitation', async () => {
 const show = vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function(this: HTMLDialogElement) { this.open = true })
 const host = document.createElement('div'); document.body.append(host)
 const previous = locale.value
 setLocale('zh-CN')
 const app = createApp(Gate, { homeBrand: '青妙Ai' }); app.mount(host)
 try {
  await flushPromises()
  expect(show).toHaveBeenCalledTimes(1)
  expect(host.querySelector('h1')?.textContent).toBe('青妙Ai')
  expect(host.querySelector('.beta-access-headline')?.textContent).toBe('把你的歌词做成歌')
  expect(host.querySelector('.home-public-info ol')?.children.length).toBe(3)
  expect(host.querySelectorAll('.home-public-info details')).toHaveLength(2)
  await flushPromises()
  expect(host.querySelector('a[href="/discover/songs/test-release/2"]')?.textContent).toBe('示例作品')
  expect(host.querySelector('.beta-access-intro > span[data-nosnippet]')?.textContent).toBe(homeSeo['zh-CN'].description)
  setLocale('en')
  await nextTick()
  expect(host.querySelector('h1')?.textContent).toBe('Everyone Can Be a Creator')
  expect(host.querySelector('.beta-access-brand')?.textContent).toBe('cheerfulmusic Ai')
  expect(host.querySelector('.beta-access-intro')?.textContent).toBe(homeSeo.en.searchDescription)
  expect(host.querySelector('.beta-access-intro')?.closest('[data-nosnippet]')).toBeNull()
  expect(host.querySelector('.beta-access-intro > span[data-nosnippet]')?.textContent).toBe(homeSeo.en.description)
  expect(host.textContent?.match(/cheerfulmusicai/gi)).toHaveLength(1)
  await flushPromises()
  expect(host.querySelector('[data-nosnippet] #beta-invite-code')).not.toBeNull()
 } finally { app.unmount(); host.remove(); setLocale(previous); vi.restoreAllMocks() }
})

it('keeps the invitation editable while status is unavailable and submits only with fresh verification', async () => {
 const status = vi.mocked(readInviteStatus)
 const enter = vi.mocked(enterInvite)
 status.mockClear()
 enter.mockClear()
 status.mockRejectedValueOnce(new Error('initial gateway unavailable'))
   .mockRejectedValueOnce(new Error('retry gateway unavailable'))
   .mockResolvedValueOnce({ enabled: true, admitted: false, csrfToken: 'fresh-csrf', expiresAt: '' })
   .mockResolvedValueOnce({ enabled: true, admitted: true, csrfToken: 'next', expiresAt: new Date(Date.now() + 60000).toISOString() })
 enter.mockResolvedValueOnce(undefined)
 const host = document.createElement('div'); document.body.append(host)
 const app = createApp({ render: () => h(Gate, { homeBrand: '青妙Ai' }, () => h('p', 'Protected app')) })
 app.mount(host)
 try {
  await flushPromises()
  expect(host.querySelector('dialog')?.open).toBe(true)
  const input = host.querySelector<HTMLInputElement>('#beta-invite-code')!
  expect(input).not.toBeNull()
  expect(input.disabled).toBe(false)
  input.value = ' typed-invite '
  input.dispatchEvent(new Event('input', { bubbles: true }))
  const submit = () => host.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
  submit()
  await flushPromises()
  expect(status).toHaveBeenCalledTimes(2)
  expect(enter).not.toHaveBeenCalled()
  expect(input.value).toBe(' typed-invite ')
  expect(host.textContent).not.toContain('Protected app')

  submit()
  await flushPromises()
  expect(status).toHaveBeenCalledTimes(4)
  expect(enter).toHaveBeenCalledExactlyOnceWith(' typed-invite ', 'fresh-csrf')
  expect(host.querySelector('dialog')?.open).toBe(false)
  expect(host.textContent).toContain('Protected app')
 } finally { app.unmount(); host.remove() }
})

it('keeps the public preview readable and still requires an invitation for the app', async () => {
 const show = vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function(this: HTMLDialogElement) { this.open = true })
 const close = vi.spyOn(HTMLDialogElement.prototype, 'close').mockImplementation(function(this: HTMLDialogElement) { this.open = false })
 const host = document.createElement('div'); document.body.append(host)
 const app = createApp({
  render: () => h(Gate, { publicPreview: true }, {
   default: () => h('p', 'Protected app'),
   'public-preview': ({ openInvite }: { openInvite: () => void }) => h('button', { onClick: openInvite }, 'Open invite'),
  }),
 })
 app.mount(host)
 try {
  await new Promise(resolve => setTimeout(resolve, 0)); await nextTick()
  expect(host.textContent).not.toContain('Protected app')
  expect(show).not.toHaveBeenCalled()
  host.querySelector('button')?.click()
  await nextTick()
  const dialog = host.querySelector('dialog')!
  expect(dialog.open).toBe(true)
  dialog.dispatchEvent(new Event('cancel', { cancelable: true }))
  await nextTick()
  expect(close).toHaveBeenCalled()
  expect(dialog.open).toBe(false)
  expect(host.textContent).toContain('Open invite')
  expect(host.textContent).not.toContain('Protected app')
 } finally { app.unmount(); host.remove(); vi.restoreAllMocks() }
})
