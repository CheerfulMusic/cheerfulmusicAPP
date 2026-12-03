// @vitest-environment jsdom
import { mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import PlaybackModeButton from '../src/shared/player/PlaybackModeButton.vue'
import { usePlayer, type PlayableTrack } from '../src/shared/player/store'

class FakeAudio extends EventTarget {
  static latest: FakeAudio
  src = ''; preload = ''; paused = true; ended = false; currentTime = 0; duration = 18; readyState = 3; error = null
  constructor() { super(); FakeAudio.latest = this }
  play = vi.fn(() => { this.paused = false; this.ended = false; this.dispatchEvent(new Event('play')); return Promise.resolve() })
  pause = vi.fn(() => { this.paused = true; this.dispatchEvent(new Event('pause')) })
  getAttribute(name: string) { return name === 'src' ? this.src : null }
  removeAttribute(name: string) { if (name === 'src') this.src = '' }
  load() {}
}

const tracks: PlayableTrack[] = [
  { id: 'one', title: 'One', cover: '', audio: '/one.mp3' },
  { id: 'two', title: 'Two', cover: '', audio: '/two.mp3' },
]
let wrapper: VueWrapper | undefined

async function clickLikeSafari(button: HTMLButtonElement) {
  button.dispatchEvent(new Event('pointerdown', { bubbles: true, cancelable: true }))
  const shouldMoveFocus = button.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
  // Safari blurs the focused button instead of focusing the clicked button.
  if (shouldMoveFocus) {
    ;(document.activeElement as HTMLElement).blur()
    await nextTick()
  }
  if (button.isConnected) button.click()
  await nextTick()
}

function finish(audio: FakeAudio) {
  audio.currentTime = audio.duration
  audio.paused = true
  audio.ended = true
  audio.dispatchEvent(new Event('ended'))
}

beforeEach(() => { setActivePinia(createPinia()); vi.stubGlobal('Audio', FakeAudio) })
afterEach(() => { wrapper?.unmount(); wrapper = undefined; usePlayer().reset(); vi.unstubAllGlobals(); document.body.innerHTML = '' })

describe('playback mode menu pointer and focus behavior', () => {
  it.each([
    { option: 1, mode: 'one' },
    { option: 2, mode: 'list' },
  ] as const)('selects $mode and applies it at the end of a song', async ({ option, mode }) => {
    const player = usePlayer()
    player.setQueue(tracks, false)
    await player.toggle(tracks[0]!)
    const firstAudio = FakeAudio.latest
    wrapper = mount(PlaybackModeButton, { attachTo: document.body })

    await wrapper.get('.mode-trigger').trigger('click')
    await nextTick()
    const buttons = wrapper.findAll<HTMLButtonElement>('.mode-options button')
    expect(document.activeElement).toBe(buttons[0]!.element)
    await clickLikeSafari(buttons[option]!.element)

    expect(player.repeatMode).toBe(mode)
    expect(wrapper.find('.mode-options').exists()).toBe(false)
    expect(document.activeElement).toBe(wrapper.get('.mode-trigger').element)
    finish(firstAudio)
    await Promise.resolve()
    if (mode === 'one') {
      expect(player.current?.id).toBe('one')
      expect(firstAudio.currentTime).toBe(0)
      expect(firstAudio.play).toHaveBeenCalledTimes(2)
    } else {
      expect(player.current?.id).toBe('two')
      finish(FakeAudio.latest)
      await Promise.resolve()
      expect(player.current?.id).toBe('one')
      expect(firstAudio.currentTime).toBe(0)
    }
  })

  it('closes an open menu when its trigger is clicked again in Safari', async () => {
    wrapper = mount(PlaybackModeButton, { attachTo: document.body })
    const trigger = wrapper.get<HTMLButtonElement>('.mode-trigger')
    await trigger.trigger('click')
    await nextTick()
    expect(document.activeElement).toBe(wrapper.get('.mode-options button').element)
    await clickLikeSafari(trigger.element)
    expect(wrapper.find('.mode-options').exists()).toBe(false)
    expect(document.activeElement).toBe(trigger.element)
  })

  it('supports keyboard focus, Escape, and dismissing the menu outside', async () => {
    wrapper = mount(PlaybackModeButton, { attachTo: document.body })
    const trigger = wrapper.get('.mode-trigger')
    await trigger.trigger('click')
    await nextTick()
    const options = wrapper.findAll<HTMLButtonElement>('.mode-options button')
    options[1]!.element.focus()
    expect(wrapper.find('.mode-options').exists()).toBe(true)
    options[1]!.element.click()
    await nextTick()
    expect(usePlayer().repeatMode).toBe('one')

    await trigger.trigger('click')
    await nextTick()
    wrapper.get('.mode-options button[aria-pressed="true"]').element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await nextTick()
    expect(wrapper.find('.mode-options').exists()).toBe(false)
    expect(document.activeElement).toBe(trigger.element)

    await trigger.trigger('click')
    await nextTick()
    const outside = document.body.appendChild(document.createElement('button'))
    outside.focus()
    await nextTick()
    expect(wrapper.find('.mode-options').exists()).toBe(false)

    await trigger.trigger('click')
    await nextTick()
    document.body.dispatchEvent(new Event('pointerdown', { bubbles: true }))
    await nextTick()
    expect(wrapper.find('.mode-options').exists()).toBe(false)
  })
})
