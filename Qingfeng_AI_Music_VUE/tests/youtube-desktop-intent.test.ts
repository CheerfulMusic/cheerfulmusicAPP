// @vitest-environment happy-dom
import { beforeEach, expect, it, vi, afterEach } from 'vitest'
import { rememberYoutubeDesktopIntent, consumeYoutubeDesktopIntent } from '../src/modules/works/model/youtube-desktop-intent'
const context = { owner: 'owner', work: 'work', asset: 'asset', title: 'Song', artist: 'Artist', link: 'https://cheerfulmusic.com/s/song' }
beforeEach(() => sessionStorage.clear())
afterEach(() => vi.restoreAllMocks())
it('is single use and never stores credentials', () => {
  expect(rememberYoutubeDesktopIntent(context)).toBe(true)
  expect(consumeYoutubeDesktopIntent(context)).toBe(true)
  expect(consumeYoutubeDesktopIntent(context)).toBe(false)
})
it.each(['owner', 'work', 'asset', 'title', 'artist', 'link'] as const)('rejects a changed %s', field => {
  rememberYoutubeDesktopIntent(context)
  expect(consumeYoutubeDesktopIntent({ ...context, [field]: 'other' })).toBe(false)
})
it('rejects expired and future-dated intent and an absent identity', () => {
  vi.spyOn(Date, 'now').mockReturnValue(1_000_000)
  rememberYoutubeDesktopIntent(context)
  vi.mocked(Date.now).mockReturnValue(1_600_000)
  expect(consumeYoutubeDesktopIntent(context)).toBe(false)
  rememberYoutubeDesktopIntent(context)
  vi.mocked(Date.now).mockReturnValue(1_599_999)
  expect(consumeYoutubeDesktopIntent(context)).toBe(false)
  expect(rememberYoutubeDesktopIntent({ ...context, owner: '' })).toBe(false)
})
it('fails closed if tab storage is unavailable', () => {
  vi.spyOn(sessionStorage, 'setItem').mockImplementation(() => { throw new Error('blocked') })
  expect(rememberYoutubeDesktopIntent(context)).toBe(false)
})
