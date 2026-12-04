// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
const rpc = vi.hoisted(() => vi.fn())
vi.mock('../src/shared/http/api-client', () => ({ requestJson: rpc, apiUrl: (p: string) => '/api/' + p,
  ensureCreator: async () => {}, resetCreatorSession: () => {}, refreshCsrfToken: async () => {} }))
vi.mock('../src/modules/artist/api/artist', () => ({ recordDiscoverPlay: async () => {} }))
class AudioStub extends EventTarget {
  static all: AudioStub[] = []
  src = ''; paused = true; ended = false; currentTime = 0; duration = 65; readyState = 3; error = null; preload = ''
  constructor() { super(); AudioStub.all.push(this) }
  play = vi.fn(async () => { this.paused = false; this.dispatchEvent(new Event('play')) })
  pause = vi.fn(() => { this.paused = true; this.dispatchEvent(new Event('pause')) })
  load = vi.fn()
  getAttribute() { return this.src }
  removeAttribute() { this.src = '' }
}
const track = { id: 'sample', title: 'Sample', cover: '/cover.jpg', audio: '/media/sample-love-v2-preview-128.mp3' }
let identity: typeof import('../src/shared/player/listening-access')
let session: typeof import('../src/shared/player/listening-session')
let player: ReturnType<typeof import('../src/shared/player/store')['usePlayer']>
let stop: (() => void) | undefined
let cleanupPinia: (() => void) | undefined
const status = (authenticated: boolean) => ({ authenticated, previewSeconds: 30, cdnOrigin: 'https://media.example.com' })
beforeEach(async () => {
  vi.resetModules(); rpc.mockReset(); AudioStub.all = []; sessionStorage.clear()
  document.head.querySelectorAll('[data-listening-cdn]').forEach(link => link.remove())
  vi.stubGlobal('Audio', AudioStub)
  identity = await import('../src/shared/player/listening-access')
  session = await import('../src/shared/player/listening-session')
  const pinia = await import('pinia'), instance = pinia.createPinia()
  pinia.setActivePinia(instance); cleanupPinia = () => pinia.disposePinia(instance)
  player = (await import('../src/shared/player/store')).usePlayer()
})
afterEach(() => { stop?.(); stop = undefined; player.reset(); cleanupPinia?.(); vi.unstubAllGlobals() })
it('uses the cookie-scoped sample route without changing logical IDs or trusting other hosts', () => {
  expect(identity.listeningAudioUrl(track.audio)).toBe('/api/public/listening/samples/sample-love-v2-preview-128.mp3')
  expect(identity.listeningAudioUrl('/media/recommendations/body-language-8e59749c37e9-preview-128.mp3?reauth=1'))
    .toBe('/api/public/listening/samples/recommendations/body-language-8e59749c37e9-preview-128.mp3?reauth=1')
  const remote = 'https://unknown.example/media/sample-love-v2-preview-128.mp3'
  expect(identity.listeningAudioUrl(remote)).toBe(remote)
  expect(identity.publicListeningAudio('/api/public/listening/samples/sample-love-v2-preview-128.mp3')).toBe(true)
})
it('bootstraps an existing login on direct public visits without clipping or resetting full audio', async () => {
  let resolve!: (value: unknown) => void
  rpc.mockReturnValue(new Promise(done => { resolve = done }))
  stop = session.installListeningSession()
  expect(identity.listeningIdentityPending.value).toBe(true)
  await player.toggle(track)
  const audio = AudioStub.all.at(-1)!
  expect(audio.src).toBe('/api/public/listening/samples/sample-love-v2-preview-128.mp3')
  audio.currentTime = 40; audio.dispatchEvent(new Event('timeupdate'))
  expect(player.previewPrompt).toBe(false); expect(player.time).toBe(40)
  resolve(status(true)); await flushPromises()
  expect(identity.listeningSignedIn.value).toBe(true)
  expect(player.current?.id).toBe(track.id); expect(player.playing).toBe(true); expect(audio.src).not.toBe('')
  expect(player.continueFullSong).toBe(false)
  identity.updateListeningIdentity('account', false)
  expect(identity.listeningSignedIn.value).toBe(true)
  expect(document.querySelector('link[data-listening-cdn]')?.getAttribute('href')).toBe('https://media.example.com')
})
it('prompts only confirmed guests and reloads the selected song with full access after login', async () => {
  rpc.mockResolvedValue(status(false)); stop = session.installListeningSession(); await flushPromises()
  await player.toggle(track)
  const preview = AudioStub.all.at(-1)!
  preview.currentTime = 30; preview.dispatchEvent(new Event('timeupdate'))
  expect(player.previewPrompt).toBe(true); expect(player.playing).toBe(false)
  rpc.mockResolvedValue(status(true)); window.dispatchEvent(new Event('qingfeng:identity-changed')); await flushPromises()
  expect(player.previewPrompt).toBe(false); expect(player.continueFullSong).toBe(true)
  await player.toggle(track)
  const full = AudioStub.all.at(-1)!
  expect(full).not.toBe(preview)
  full.currentTime = 55; full.dispatchEvent(new Event('timeupdate'))
  expect(player.time).toBe(55); expect(player.previewPrompt).toBe(false)
})
it('never treats failed status reads as a guest login prompt or advances a bounded clip', async () => {
  rpc.mockRejectedValue(new Error('network'))
  stop = session.installListeningSession(); await flushPromises()
  player.setQueue([track, { ...track, id: 'other', audio: '/media/sample-family-v2-preview-128.mp3' }])
  await player.toggle(track)
  const audio = AudioStub.all.at(-1)!
  audio.duration = 29.9; audio.dispatchEvent(new Event('ended'))
  expect(player.previewPrompt).toBe(false); expect(player.current?.id).toBe(track.id)
  expect(player.error).toContain('确认登录状态')
})
it('invalidates previous-session reads and drops decoded full audio on logout', async () => {
  rpc.mockResolvedValue(status(true)); await session.refreshListeningSession(); await player.toggle(track)
  const audio = AudioStub.all.at(-1)!
  let resolve!: (value: unknown) => void
  rpc.mockReturnValue(new Promise(done => { resolve = done }))
  const pending = session.refreshListeningSession()
  session.clearListeningSession()
  expect(player.current).toBe(null); expect(audio.src).toBe('')
  resolve(status(true)); await pending
  expect(identity.listeningSignedIn.value).toBe(false)
})
