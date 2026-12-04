// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ShareVideoComposer from '../src/modules/works/components/ShareVideoComposer.vue'

const api = vi.hoisted(() => ({
  lyrics: vi.fn(), create: vi.fn(), status: vi.fn(), record: vi.fn(),
}))
vi.mock('../src/modules/works/api/detail', () => ({
  getPlaybackLyrics: api.lyrics, createSongShareVideo: api.create, getSongShareVideo: api.status,
  songShareVideoFile: () => '/clip/file',
}))
vi.mock('../src/modules/works/model/browser-song-share-video', () => ({
  browserSongVideoType: () => 'video/mp4', recordBrowserSongVideo: api.record,
}))
vi.mock('../src/shared/i18n/index', async () => ({
  locale: (await import('vue')).ref('zh-CN'), t: (message: string) => message,
}))

const props = {
  work: 'work', asset: 'asset', artist: 'Artist', lyrics: '', link: 'https://example.com/s/fixture',
  insideWechat: false, track: { id: 'track', title: 'Song', cover: '/cover', audio: '/audio' },
}
async function settle() { await vi.advanceTimersByTimeAsync(0); await nextTick() }
let wrapper: ReturnType<typeof mount> | undefined
beforeEach(() => {
  vi.useFakeTimers()
  vi.resetAllMocks()
  api.lyrics.mockResolvedValue({ status: 'UNAVAILABLE' })
  api.create.mockResolvedValue({ id: 'job', state: 'PENDING' })
  api.status.mockResolvedValue({ id: 'job', state: 'PENDING' })
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL() { return 'blob:local-video' }
    static revokeObjectURL() {}
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('keeps the queued job for check-progress and previews without downloading the whole file', async () => {
  vi.stubGlobal('navigator', { userAgent: 'desktop' })
  const fetch = vi.fn()
  vi.stubGlobal('fetch', fetch)
  wrapper = mount(ShareVideoComposer, { props })
  await vi.advanceTimersByTimeAsync(28_000)
  expect(wrapper.text()).toContain('服务端仍在处理')
  api.status.mockResolvedValue({ id: 'job', state: 'READY' })
  await wrapper.get('button:not(.primary)').trigger('click')
  await settle()
  expect(api.create).toHaveBeenCalledTimes(1)
  expect(api.status).toHaveBeenLastCalledWith('work', 'asset', 'job')
  expect(wrapper.get('video').attributes('src')).toBe('/clip/file')
  expect(wrapper.get('a[download="Song-music-video.mp4"]').attributes('href')).toBe('/clip/file?download=true')
  expect(fetch).not.toHaveBeenCalled()
})

it('keeps streaming available while the file transfer for device sharing stalls', async () => {
  vi.stubGlobal('navigator', { userAgent: 'mobile', canShare: () => true, share: vi.fn() })
  let signal: AbortSignal | undefined
  vi.stubGlobal('fetch', vi.fn((_url, options) => {
    signal = options.signal
    return new Promise((_resolve, reject) => signal!.addEventListener('abort', () => reject(new Error('Timeout'))))
  }))
  api.create.mockResolvedValue({ id: 'job', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props })
  await settle()
  expect(wrapper.get('video').attributes('src')).toBe('/clip/file')
  expect(wrapper.attributes('aria-busy')).toBe('false')
  await vi.advanceTimersByTimeAsync(20_000)
  expect(signal?.aborted).toBe(true)
  expect(wrapper.get('a[download="Song-music-video.mp4"]').attributes('href')).toBe('/clip/file?download=true')
})

it('offers device rendering on a slow server and keeps its result after the server responds', async () => {
  let reply!: (job: { id: string; state: string }) => void
  api.create.mockImplementation(() => new Promise(resolve => { reply = resolve }))
  api.record.mockResolvedValue({ blob: new Blob(['clip'], { type: 'video/mp4' }), start: 0 })
  wrapper = mount(ShareVideoComposer, { props })
  await vi.advanceTimersByTimeAsync(5100)
  expect(api.record).not.toHaveBeenCalled()
  await wrapper.get('button.primary').trigger('click')
  await settle()
  expect(api.record).toHaveBeenCalledWith(expect.objectContaining({ cover: '/cover', link: props.link }), '/audio', 0, expect.any(AbortSignal))
  reply({ id: 'job', state: 'READY' })
  await settle()
  expect(wrapper.get('video').attributes('src')).toBe('blob:local-video')
})

it('renders the full song from its start for YouTube without changing the short-clip default', async () => {
  api.create.mockResolvedValue({ id: 'job', state: 'READY' })
  wrapper = mount(ShareVideoComposer, {
    props: { ...props, target: 'youtube', youtubeAccount: { enabled: true, channelId: null, channelTitle: null } },
  })
  await settle()
  expect(api.lyrics).not.toHaveBeenCalled()
  expect(api.create).toHaveBeenCalledWith('work', 'asset', 0, true)
  expect(wrapper.get('video').attributes('src')).toBe('/clip/file')
  expect(wrapper.text()).toContain('连接 YouTube 频道')
})
