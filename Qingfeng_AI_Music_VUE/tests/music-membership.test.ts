// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import SongResult from '../src/modules/works/components/SongResult.vue'
import { audioUrl } from '../src/modules/works/api/detail'
import { memberMusicLocked, updateMusicMembership } from '../src/shared/identity/music-membership'
import { usePlayer } from '../src/shared/player/store'

afterEach(() => { updateMusicMembership(false); vi.useRealTimers() })

it('expires a paid month and accepts the renewed period', () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-01T00:00:00Z'))
  const refresh = vi.fn()
  updateMusicMembership(true, '2027-01-01T00:00:00Z', refresh)
  vi.advanceTimersByTime(31 * 86400000 - 1)
  expect(memberMusicLocked.value).toBe(false)
  expect(refresh).not.toHaveBeenCalled()
  vi.advanceTimersByTime(1)
  expect(refresh).toHaveBeenCalledTimes(1)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(true, '2027-02-01T00:00:00Z')
  expect(memberMusicLocked.value).toBe(false)
})

it('requires an active period when per-recording pricing is enabled', () => {
  updateMusicMembership(true, null)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(false)
  expect(memberMusicLocked.value).toBe(false)
})

it('lets a nonmember play a generated result while its edit and download buttons stay disabled', async () => {
  updateMusicMembership(true, null)
  const pinia = createPinia()
  const play = vi.spyOn(usePlayer(pinia), 'toggle').mockResolvedValue()
  const work = { id: 'work-a', title: '晚风', recipient: '', occasion: '', story: '', message: '', style: '',
    vocalGender: 'AUTO' as const, version: 1, createdAt: '', updatedAt: '' }
  const asset = { id: 'version-a', workId: work.id, origin: 'GENERATED' as const, contentType: 'audio/mpeg',
    byteSize: 100, createdAt: '', finalizationRequired: true }
  const view = mount(SongResult, {
    props: { work, asset, title: work.title, renameSong: vi.fn(), publicationAction: '发布' },
    global: { plugins: [pinia], stubs: { SyncedLyrics: true } },
  })
  try {
    const preview = view.get<HTMLButtonElement>('button[aria-label="试听歌曲"]')
    expect(preview.element.disabled).toBe(false)
    await preview.trigger('click')
    expect(play).toHaveBeenCalledWith(expect.objectContaining({ id: asset.id, audio: audioUrl(work.id, asset.id) }))
    for (const label of ['调整音乐', '下载']) {
      expect(view.findAll('button').find(button => button.text() === label)?.element.disabled).toBe(true)
    }
  } finally {
    view.unmount()
  }
})
