// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ShareVideoComposer from '../src/modules/works/components/ShareVideoComposer.vue'
import WechatMediaDownload from '../src/modules/works/components/WechatMediaDownload.vue'

const api = vi.hoisted(() => ({
  lyrics: vi.fn(), create: vi.fn(), status: vi.fn(), record: vi.fn(),
}))
vi.mock('../src/modules/works/api/detail', () => ({
  getPlaybackLyrics: api.lyrics, createSongShareVideo: api.create, getSongShareVideo: api.status,
  songShareVideoSource: () => '/same-origin-render-audio', songShareVideoFile: () => '/clip/file',
}))
vi.mock('../src/modules/works/model/browser-song-share-video', () => ({
  browserSongVideoType: () => 'video/mp4', recordBrowserSongVideo: api.record,
}))
vi.mock('../src/shared/i18n/index', async () => ({
  locale: (await import('vue')).ref('zh-CN'), t: (message: string) => message,
}))

const props = {
  work: 'work', asset: 'asset', artist: 'Artist', lyrics: '', link: 'https://example.com/s/fixture',
  card: new Blob(['card'], { type: 'image/png' }), insideWechat: false, track: { id: 'track', title: 'Song', cover: '/cover', audio: '/audio' },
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
  await vi.advanceTimersByTimeAsync(123_000)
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
  expect(api.record).toHaveBeenCalledWith(props.card, '/same-origin-render-audio', 0, expect.any(AbortSignal))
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

const mediaHeader = Uint8Array.of(0, 0, 0, 16, 102, 116, 121, 112, 105, 115, 111, 109, 0, 0, 0, 1)

it.each([
  { type: 'video/mp4', label: '保存视频', filename: 'Song-music-video.mp4', url: '/clip/file?download=true', insideWechat: true, userAgent: 'Android MicroMessenger' },
  { type: 'audio/mp4', label: '保存试听音频', filename: 'Song-preview.m4a', url: '/clip/file?audio=true&download=true', insideWechat: true, userAgent: 'iPhone Quark/7.0 MicroMessenger' },
  { type: 'audio/mp4', label: '保存试听音频', filename: 'Song-preview.m4a', url: '/clip/file?audio=true&download=true', insideWechat: false },
])('validates $type before download with insideWechat=$insideWechat', async ({ type, label, filename, url, insideWechat, userAgent }) => {
  const fetch = vi.fn().mockResolvedValue(new Response(mediaHeader, {
    headers: { 'content-type': type, 'content-length': String(mediaHeader.byteLength) },
  }))
  vi.stubGlobal('navigator', { userAgent: userAgent || 'iPhone Safari/604.1' })
  vi.stubGlobal('fetch', fetch)
  const createUrl = vi.spyOn(URL, 'createObjectURL')
  const revokeUrl = vi.spyOn(URL, 'revokeObjectURL')
  api.create.mockResolvedValue({ id: 'job', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, insideWechat, mobileVideoShare: true, ios: true } })
  await settle()

  expect(wrapper.find('a[download]').exists()).toBe(false)
  await wrapper.findAll('button').find(button => button.text() === label)!.trigger('click')
  await settle()
  expect(fetch).toHaveBeenCalledExactlyOnceWith(url, expect.objectContaining({ credentials: 'same-origin', redirect: 'error' }))
  expect(createUrl).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ size: mediaHeader.byteLength, type }))
  expect(wrapper.get('a[download="' + filename + '"]').attributes('href')).toBe('blob:local-video')
  expect(wrapper.text()).toContain(insideWechat ? '如果微信无法保存' : '点击上方按钮保存到「文件」')
  wrapper.unmount()
  wrapper = undefined
  expect(revokeUrl).toHaveBeenCalledExactlyOnceWith('blob:local-video')
})

it.each([
  { userAgent: 'iPhone Quark/7.0', ios: true, status: 200 },
  { userAgent: 'Android Quark/7.0', ios: false, status: 200 },
  { userAgent: 'iPhone Quark/7.0', ios: true, status: 401 },
])('prepares a one-click HTTPS attachment in $userAgent (HTTP $status)', async ({ userAgent, ios, status }) => {
  const url = '/clip/file?audio=true&download=true'
  let finish!: (response: Response) => void
  const fetch = vi.fn(() => new Promise<Response>(resolve => { finish = resolve }))
  vi.stubGlobal('navigator', { userAgent })
  vi.stubGlobal('fetch', fetch)
  const createUrl = vi.spyOn(URL, 'createObjectURL')
  const revokeUrl = vi.spyOn(URL, 'revokeObjectURL')
  api.create.mockResolvedValue({ id: 'job', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, mobileVideoShare: true, ios } })
  await settle()

  const audio = wrapper.get('.share-video-audio')
  expect(audio.find('a').exists()).toBe(false)
  expect(audio.get('button').attributes('disabled')).toBeDefined()
  expect(fetch).toHaveBeenCalledExactlyOnceWith(url, expect.objectContaining({ credentials: 'same-origin', redirect: 'error' }))
  await audio.get('button').trigger('click')
  expect(fetch).toHaveBeenCalledOnce()
  finish(new Response(mediaHeader, {
    status, headers: { 'content-type': 'audio/mp4', 'content-length': String(mediaHeader.byteLength) },
  }))
  await settle()
  expect(createUrl).not.toHaveBeenCalled()
  if (status === 200) {
    const save = audio.get('a')
    expect(save.attributes('href')).toBe(url)
    expect(save.attributes('download')).toBeUndefined()
    expect(save.text()).toBe('保存试听音频')
    expect(audio.find('button').exists()).toBe(false)
  } else {
    expect(audio.find('a').exists()).toBe(false)
    expect(audio.text()).toContain('文件下载失败')
    expect(audio.get('button').text()).toBe('重试')
    expect(audio.get('button').attributes('disabled')).toBeUndefined()
  }

  wrapper.unmount()
  wrapper = undefined
  expect(revokeUrl).not.toHaveBeenCalled()
})

it.each(['empty', 'html', 'truncated', 'partial', 'expired'])('keeps a %s WeChat response off the save path', async failure => {
  const response = new Response(failure === 'empty' ? null : mediaHeader, {
    status: failure === 'partial' ? 206 : failure === 'expired' ? 401 : 200,
    headers: {
      'content-type': failure === 'html' ? 'text/html' : 'audio/mp4',
      'content-length': String(failure === 'truncated' ? mediaHeader.byteLength + 1 : mediaHeader.byteLength),
    },
  })
  vi.stubGlobal('navigator', {})
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response))
  const createUrl = vi.spyOn(URL, 'createObjectURL')
  api.create.mockResolvedValue({ id: 'job', state: 'READY' })
  wrapper = mount(ShareVideoComposer, { props: { ...props, insideWechat: true } })
  await settle()
  await wrapper.findAll('button').find(button => button.text() === '保存试听音频')!.trigger('click')
  await settle()

  expect(wrapper.find('a[download]').exists()).toBe(false)
  expect(createUrl).not.toHaveBeenCalled()
  expect(wrapper.text()).toContain('文件下载失败')
  expect(wrapper.text()).toContain('Safari')
})

it.each(['shared', 'denied', 'unsupported'])('offers only iPhone Photos saving when sharing is %s', async result => {
  const share = result === 'denied'
    ? vi.fn().mockRejectedValue(new DOMException('Permission denied', 'NotAllowedError'))
    : vi.fn().mockResolvedValue(undefined)
  vi.stubGlobal('navigator', { userAgent: 'iPhone MicroMessenger', canShare: () => result !== 'unsupported', share })
  const fetch = vi.fn().mockResolvedValue(new Response(mediaHeader, { headers: { 'content-type': 'video/mp4' } }))
  vi.stubGlobal('fetch', fetch)
  wrapper = mount(WechatMediaDownload, {
    props: { type: 'video/mp4', url: '/clip/file?download=true', filename: 'Song-music-video.mp4', label: '保存视频', insideWechat: true },
  })

  expect(wrapper.get('button').attributes('disabled')).toBeDefined()
  await settle()
  expect(fetch).toHaveBeenCalledOnce()
  expect(share).not.toHaveBeenCalled()

  if (result !== 'unsupported') {
    wrapper.get('button').element.click()
    expect(share).toHaveBeenCalledExactlyOnceWith({
      files: [expect.objectContaining({ name: 'Song-music-video.mp4', type: 'video/mp4', size: mediaHeader.byteLength })],
    })
    await settle()
  }
  expect(wrapper.find('a[download]').exists()).toBe(false)
  expect(wrapper.text()).not.toContain('下载视频到文件')
  if (result === 'shared') {
    expect(wrapper.get('button').attributes('disabled')).toBeUndefined()
    expect(wrapper.text()).toContain('在系统分享菜单里选择「保存视频」')
  } else {
    expect(wrapper.get('button').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('在 Safari 打开')
  }
})

it('keeps iPhone WeChat preview audio on the Files flow', async () => {
  const share = vi.fn()
  vi.stubGlobal('navigator', { userAgent: 'iPhone MicroMessenger', canShare: () => true, share })
  const fetch = vi.fn().mockResolvedValue(new Response(mediaHeader, { headers: { 'content-type': 'audio/mp4' } }))
  vi.stubGlobal('fetch', fetch)
  wrapper = mount(WechatMediaDownload, {
    props: { type: 'audio/mp4', url: '/clip/file?audio=true&download=true', filename: 'Song-preview.m4a', label: '保存试听音频', insideWechat: true },
  })
  await settle()
  expect(fetch).not.toHaveBeenCalled()

  await wrapper.get('button').trigger('click')
  await settle()
  expect(wrapper.get('a[download="Song-preview.m4a"]').attributes('href')).toBe('blob:local-video')
  expect(share).not.toHaveBeenCalled()
})
