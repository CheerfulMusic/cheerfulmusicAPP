// @vitest-environment happy-dom
import { beforeEach, afterEach, expect, it, vi } from 'vitest'
import { createPinia, disposePinia, getActivePinia, setActivePinia } from 'pinia'
import { usePlayer, type PlayableTrack } from '../src/shared/player/store'
import { publicListeningAudio, updateListeningIdentity } from '../src/shared/player/listening-access'
import { flushPromises, mount } from '@vue/test-utils'
import GuestListeningDialog from '../src/shared/player/GuestListeningDialog.vue'
import { loginDialogOpen, hideLoginDialog } from '../src/shared/identity/login-dialog'
import { setLocale } from '../src/shared/i18n'

vi.mock('../src/modules/artist/api/artist', () => ({ recordDiscoverPlay: vi.fn(async () => {}) }))
class AudioStub extends EventTarget {
  static instances: AudioStub[] = []
  src = ''; paused = true; ended = false; duration = 90; currentTime = 0; readyState = 3; preload = ''; error = null
  play = vi.fn(async () => { this.paused = false; this.dispatchEvent(new Event('play')) })
  pause = vi.fn(() => { this.paused = true; this.dispatchEvent(new Event('pause')) })
  load = vi.fn()
  constructor() { super(); AudioStub.instances.push(this) }
  getAttribute() { return this.src }
  removeAttribute() { this.src = '' }
}
const first: PlayableTrack = { id: 'one', title: 'Song', cover: '/cover.jpg', audio: '/api/public/discover/songs/song/1/audio' }
const second = { ...first, id: 'two', audio: '/media/recommendations/song-preview-128.mp3' }
beforeEach(() => {
  sessionStorage.clear(); updateListeningIdentity('account', false); updateListeningIdentity('logto', false)
  setActivePinia(createPinia()); AudioStub.instances = []; vi.stubGlobal('Audio', AudioStub)
})
afterEach(() => { usePlayer().reset(); disposePinia(getActivePinia()!); vi.unstubAllGlobals() })
it('recognizes public sources while keeping owner playback and untrusted URLs out of the rule', () => {
  expect(publicListeningAudio(first.audio)).toBe(true)
  expect(publicListeningAudio('/api/public/artists/artist/songs/song/2/profile-audio')).toBe(true)
  expect(publicListeningAudio('/api/public/gifts/' + 'a'.repeat(43) + '/audio')).toBe(true)
  expect(publicListeningAudio('/api/songs/' + 'b'.repeat(43) + '/audio')).toBe(true)
  expect(publicListeningAudio('/api/app/works/work/audio/asset')).toBe(false)
  expect(publicListeningAudio('https://unknown.example/media/a.mp3')).toBe(false)
})
it('pauses at 30s, shows the prompt once, and blocks replay after dismissal', async () => {
  const player = usePlayer(); await player.toggle(first)
  const audio = AudioStub.instances.at(-1)!
  audio.currentTime = 30.2; audio.dispatchEvent(new Event('timeupdate'))
  expect(player.previewPrompt).toBe(true); expect(player.playing).toBe(false); expect(player.time).toBe(30)
  player.dismissPreviewPrompt(); audio.dispatchEvent(new Event('pause'))
  expect(player.previewPrompt).toBe(false)
  await player.toggle(first)
  expect(player.previewPrompt).toBe(true); expect(audio.play).toHaveBeenCalledTimes(1)
})
it('clamps seeking and does not jump to the next song at the derivative end', async () => {
  const player = usePlayer(); player.setQueue([first, second]); await player.toggle(first)
  player.seek(70)
  expect(player.time).toBe(30); expect(player.previewPrompt).toBe(true)
  const audio = AudioStub.instances.at(-1)!; audio.duration = 29.94; audio.dispatchEvent(new Event('ended'))
  expect(player.current?.id).toBe('one')
  await player.toggle(second)
  expect(player.current?.id).toBe('two'); expect(player.previewPrompt).toBe(false); expect(player.playing).toBe(true)
})
it('does not auto-repeat the preview and allows short songs to finish normally', async () => {
  const player = usePlayer(); await player.toggle(first); player.setRepeatMode('one')
  const audio = AudioStub.instances.at(-1)!; audio.duration = 29.94; audio.dispatchEvent(new Event('ended'))
  expect(audio.play).toHaveBeenCalledTimes(1); expect(player.previewPrompt).toBe(true)
  player.reset(); await player.toggle(second)
  const short = AudioStub.instances.at(-1)!; short.duration = 12; short.dispatchEvent(new Event('ended'))
  expect(player.previewPrompt).toBe(false)
})
it('restores the selected public song and position after login without auto-playing, then clears full audio on logout', async () => {
  const player = usePlayer(); await player.toggle(first)
  const preview = AudioStub.instances.at(-1)!
  preview.currentTime = 30; preview.dispatchEvent(new Event('timeupdate'))
  player.rememberListeningResume(); player.reset(); updateListeningIdentity('account', true)
  expect(player.current?.id).toBe('one'); expect(player.time).toBe(30); expect(player.continueFullSong).toBe(true); expect(player.playing).toBe(false)
  await player.toggle(first)
  const full = AudioStub.instances.at(-1)!
  expect(full).not.toBe(preview); expect(full.currentTime).toBe(30)
  full.currentTime = 60; full.dispatchEvent(new Event('timeupdate'))
  expect(player.previewPrompt).toBe(false); expect(player.time).toBe(60)
  updateListeningIdentity('account', false)
  expect(player.current).toBe(null); expect(full.src).toBe('')
})
it('does not restrict the owner audio player', async () => {
  const player = usePlayer(); await player.toggle({ ...first, audio: '/api/app/works/work/audio/asset' })
  const audio = AudioStub.instances.at(-1)!; audio.currentTime = 65; audio.dispatchEvent(new Event('timeupdate'))
  expect(player.previewPrompt).toBe(false); expect(player.time).toBe(65)
})
it.each(['zh-CN', 'en'] as const)('opens the preview notice and existing login dialog in %s', async language => {
  setLocale(language)
  const wrapper = mount(GuestListeningDialog)
  try {
    const player = usePlayer(); await player.toggle(first)
    const audio = AudioStub.instances.at(-1)!; audio.currentTime = 30; audio.dispatchEvent(new Event('timeupdate'))
    await flushPromises()
    expect(wrapper.get('dialog').attributes('open')).toBeDefined()
    expect(wrapper.get('h2').text()).toBe(language === 'en' ? 'Sign in or register to hear the full song' : '登录或注册，继续听完整歌曲')
    await wrapper.findAll('button')[1]!.trigger('click'); await flushPromises()
    expect(player.previewPrompt).toBe(false); expect(player.playing).toBe(false)
    await player.toggle(first); await flushPromises()
    await wrapper.findAll('button')[0]!.trigger('click'); await flushPromises()
    expect(loginDialogOpen.value).toBe(true); expect(player.previewPrompt).toBe(false)
  } finally { wrapper.unmount(); hideLoginDialog(); setLocale('zh-CN') }
})
