// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
const script = readFileSync('public/brand/guest-listening.js', 'utf8')
async function open(authenticated = false) {
  document.body.innerHTML = '<audio src="/api/songs/test/audio"></audio><button id="repeat"></button>'
  const audio = document.querySelector('audio')!
  Object.defineProperty(audio, 'duration', { configurable: true, value: 29.94 })
  Object.defineProperty(audio, 'readyState', { configurable: true, value: 3 })
  vi.spyOn(audio, 'pause').mockImplementation(() => {})
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value: function (this: HTMLDialogElement) { this.setAttribute('open', '') } })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value: function (this: HTMLDialogElement) { this.removeAttribute('open') } })
  const fetch = vi.fn(async () => ({ ok: true, json: async () => ({ authenticated }) }))
  const storage = new Map<string, string>()
  const sessionStorage = { getItem: (key: string) => storage.get(key), setItem: (key: string, value: string) => storage.set(key, value), removeItem: (key: string) => storage.delete(key) }
  runInNewContext(script, { document, fetch, location: { pathname: '/song/' + 'a'.repeat(43) }, sessionStorage, Date })
  await flushPromises()
  return { audio, dialog: document.querySelector('dialog')!, storage }
}
afterEach(() => { vi.restoreAllMocks(); Reflect.deleteProperty(HTMLDialogElement.prototype, 'showModal'); Reflect.deleteProperty(HTMLDialogElement.prototype, 'close') })
it('stops the queue at a clip boundary and blocks replay without reopening after dismissal', async () => {
  const { audio, dialog, storage } = await open()
  const next = vi.fn(); audio.addEventListener('ended', next)
  audio.currentTime = 29.94; audio.dispatchEvent(new Event('ended'))
  expect(dialog.open).toBe(true); expect(next).not.toHaveBeenCalled()
  dialog.querySelector('button')!.click(); expect(dialog.open).toBe(false)
  audio.currentTime = 0; audio.dispatchEvent(new Event('play'))
  expect(dialog.open).toBe(true)
  expect(JSON.parse(storage.get('qingfeng:standalone-listening-resume')!).time).toBe(29.94)
  expect(dialog.querySelector('a')!.getAttribute('href')).toContain('listeningReturn=')
})
it('allows a different song to preview and prevents guest native looping', async () => {
  const { audio, dialog } = await open()
  audio.currentTime = 29.94; audio.dispatchEvent(new Event('ended')); dialog.close()
  audio.src = '/api/songs/other/audio'; audio.dispatchEvent(new Event('loadstart')); audio.dispatchEvent(new Event('play'))
  expect(dialog.open).toBe(false)
  audio.loop = true; audio.currentTime = 5; audio.dispatchEvent(new Event('timeupdate'))
  expect(audio.loop).toBe(false)
  const repeat = vi.fn(); document.getElementById('repeat')!.addEventListener('click', repeat)
  document.getElementById('repeat')!.click(); expect(repeat).not.toHaveBeenCalled()
})
it('allows authenticated listeners past 30 seconds', async () => {
  const { audio, dialog } = await open(true)
  audio.currentTime = 55; audio.dispatchEvent(new Event('timeupdate')); audio.dispatchEvent(new Event('ended'))
  expect(dialog.open).toBe(false); expect(audio.pause).not.toHaveBeenCalled()
})
