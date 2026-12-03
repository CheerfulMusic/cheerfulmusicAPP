// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ShareVideoComposer from '../src/modules/works/components/ShareVideoComposer.vue'
import { clearShareVideoJobs } from '../src/modules/works/model/share-video-job-cache'
import { ApiError } from '../src/shared/http/api-client'

const api = vi.hoisted(() => ({
  lyrics: vi.fn(), create: vi.fn(), status: vi.fn(), record: vi.fn(),
}))
const session = vi.hoisted(() => ({ owner: 'owner-a' }))
vi.mock('../src/shared/http/api-client', () => ({
  currentCreatorId: () => session.owner,
  ApiError: class ApiError extends Error { constructor(message: string, public status: number) { super(message) } },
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
  session.owner = 'owner-a'
  clearShareVideoJobs()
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

it('resumes the same owner and song job after the composer closes without a second render request', async () => {
  const id = 'a'.repeat(64)
  vi.stubGlobal('navigator', { userAgent: 'desktop' })
  api.create.mockResolvedValue({ id, state: 'PENDING' })
  api.status.mockResolvedValue({ id, state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, contextKey: 'song-context' } })
  await settle()
  wrapper.unmount()
  wrapper = mount(ShareVideoComposer, { props: { ...props, contextKey: 'song-context' } })
  await settle()
  expect(api.create).toHaveBeenCalledTimes(1)
  expect(api.status).toHaveBeenLastCalledWith('work', 'asset', id)
  expect(wrapper.get('video').attributes('src')).toBe('/clip/file')
})

it('blocks a stale owner from direct download and handoff even without an identity event', async () => {
  const share = vi.fn()
  vi.stubGlobal('navigator', { userAgent: 'mobile', share, canShare: () => true })
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
    ok: true, headers: new Headers({ 'content-type': 'video/mp4' }),
    blob: async () => new Blob(['clip'], { type: 'video/mp4' }),
  }))
  api.create.mockResolvedValue({ id: 'ready', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, target: 'youtube', contextKey: 'song-context' } })
  await settle()
  expect(wrapper.find('a[download]').exists()).toBe(true)
  session.owner = 'owner-b'
  const download = wrapper.get('a[download]').element
  const allowed = download.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }))
  expect(allowed).toBe(false)
  expect(share).not.toHaveBeenCalled()
  expect((wrapper.vm as unknown as { beginDownload: () => boolean }).beginDownload()).toBe(false)
  expect((wrapper.vm as unknown as { send: (target: string) => boolean }).send('youtube')).toBe(false)
})

it('does not repeat a rate-limited YouTube render when reopened until the user retries', async () => {
  vi.stubGlobal('navigator', { userAgent: 'desktop' })
  api.create.mockRejectedValueOnce(new ApiError('busy', 429)).mockResolvedValue({ id: 'ready', state: 'READY' })
  const input = { ...props, contextKey: 'song-context', youtubePreparation: true, target: 'youtube' as const }
  wrapper = mount(ShareVideoComposer, { props: input })
  await settle()
  expect(wrapper.text()).toContain('视频生成任务较多')
  wrapper.unmount()
  wrapper = mount(ShareVideoComposer, { props: input })
  await settle()
  expect(api.create).toHaveBeenCalledTimes(1)
  await wrapper.findAll('button').find(button => button.text() === '重试')!.trigger('click')
  await settle()
  expect(api.create).toHaveBeenCalledTimes(2)
  expect(wrapper.get('video').attributes('src')).toBe('/clip/file')
})

it('moves a failed chorus to an opening 15-second preview only after manual retry', async () => {
  vi.stubGlobal('navigator', { userAgent: 'desktop' })
  api.lyrics.mockResolvedValue({ status: 'READY', text: '[Chorus]\nHold this moment\nSee it in the light', lines: [
    { text: 'Hold this moment', start: 7.8, end: 9 }, { text: 'See it in the light', start: 9, end: 10 },
  ] })
  api.create.mockResolvedValueOnce({ id: 'failed-chorus', state: 'FAILED' })
    .mockResolvedValueOnce({ id: 'ready-opening', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, contextKey: 'song-context', youtubePreparation: true, target: 'youtube' } })
  await settle()
  expect(api.create.mock.calls).toEqual([['work', 'asset', 7800]])
  expect(wrapper.text()).toContain('15 秒副歌')
  await wrapper.findAll('button').find(button => button.text() === '重试')!.trigger('click')
  await settle()
  expect(api.create.mock.calls).toEqual([['work', 'asset', 7800], ['work', 'asset', 0]])
  expect(wrapper.text()).toContain('15 秒试听')
})
