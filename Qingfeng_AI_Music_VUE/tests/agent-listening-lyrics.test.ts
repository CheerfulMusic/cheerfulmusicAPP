// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import AgentListeningPanel from '../src/modules/agent/components/AgentListeningPanel.vue'
import { usePlayer } from '../src/shared/player/store'
import { setLocale } from '../src/shared/i18n'
import type { PlaybackLyrics } from '../src/modules/works/api/detail'

const read = vi.hoisted(() => vi.fn())
vi.mock('../src/shared/http/api-client', async importOriginal => ({
  ...await importOriginal<typeof import('../src/shared/http/api-client')>(), requestJson: read, getJson: read,
}))

const release = (version: number) => ({ id: 'song', title: '同名录音', cover: '/cover', audio: '/api/public/discover/songs/song/' + version + '/audio' })
const ready: PlaybackLyrics = { status: 'READY', canSync: false, text: '新版本唱词', lines: [{ text: '新版本唱词', start: 1, end: 4 }] }
function openPanel(lyrics?: string) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const player = usePlayer()
  player.current = { ...release(1), lyrics }
  const wrapper = mount(AgentListeningPanel, {
    global: { plugins: [pinia], stubs: { InspirationGalaxy: true, AgentPlayerControls: true } },
  })
  return { player, wrapper }
}
let mounted: ReturnType<typeof openPanel>['wrapper']
beforeEach(() => { read.mockReset(); setLocale('zh-CN') })
afterEach(() => { mounted?.unmount(); vi.useRealTimers() })

it('shows loading, offers a read-only retry after a failed read, and then renders the timeline', async () => {
  let fail!: (reason: Error) => void
  read.mockReturnValueOnce(new Promise((_, reject) => { fail = reject })).mockResolvedValue(ready)
  const { wrapper } = openPanel(); mounted = wrapper
  const pane = wrapper.get('[role=tabpanel]')
  expect(pane.text()).toContain('加载中')
  expect(pane.text()).not.toContain('暂无歌词')
  fail(new Error('offline')); await flushPromises()
  expect(pane.text()).toContain('加载失败')
  const refresh = pane.findAll('button').find(button => button.text() === '刷新歌词')
  expect(refresh).toBeDefined()
  await refresh!.trigger('click'); await flushPromises()
  expect(pane.get('.timed-line').text()).toContain('新版本唱词')
  expect(read.mock.calls).toEqual([['public/discover/songs/song/1/lyrics'], ['public/discover/songs/song/1/lyrics']])
})

it('keeps the supplied lyrics, polls a pending recording and ignores the old version after switching', async () => {
  vi.useFakeTimers()
  let finish!: (value: PlaybackLyrics) => void
  read.mockResolvedValueOnce({ status: 'PREPARING', text: '', lines: [], canSync: false })
    .mockReturnValueOnce(new Promise(resolve => { finish = resolve })).mockResolvedValue(ready)
  const { player, wrapper } = openPanel('随歌曲提供的歌词'); mounted = wrapper
  await nextTick()
  const pane = wrapper.get('[role=tabpanel]')
  expect(pane.text()).toContain('随歌曲提供的歌词')
  await vi.advanceTimersByTimeAsync(3100)
  expect(read).toHaveBeenCalledTimes(2)
  player.current = release(2); await nextTick(); await nextTick()
  finish({ ...ready, text: '上一版唱词', lines: [{ text: '上一版唱词', start: 1, end: 4 }] })
  await nextTick(); await nextTick()
  expect(pane.get('.timed-line').text()).toContain('新版本唱词')
  expect(pane.text()).not.toContain('上一版唱词')
})
