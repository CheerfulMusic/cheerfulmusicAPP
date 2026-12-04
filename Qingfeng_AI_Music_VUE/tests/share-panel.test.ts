// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, h, nextTick, reactive, type App } from 'vue'
import SharePanel from '../src/modules/works/components/SharePanel.vue'
import { setLocale } from '../src/shared/i18n'
import type { PlayableTrack } from '../src/shared/player/store'
import type { Revision, AudioAsset } from '../src/modules/works/api/detail'

const mocks = vi.hoisted(() => ({ create: vi.fn(), get: vi.fn(), revoke: vi.fn(), revokeVersion: vi.fn(), internationalPoster: vi.fn(), shareCard: vi.fn(), qr: vi.fn(), lyrics: vi.fn(), createVideo: vi.fn(), youtubeAccount: vi.fn() }))
vi.mock('../src/modules/works/api/detail', () => ({ createShare: mocks.create, getSongShareStatus: mocks.get,
  revokeShares: mocks.revoke, revokeSongShare: mocks.revokeVersion, getPlaybackLyrics: mocks.lyrics,
  createSongShareVideo: mocks.createVideo, songShareVideoFile: () => '/fake-video.mp4' }))
vi.mock('../src/modules/works/api/youtube', () => ({ youtubeAccount: mocks.youtubeAccount }))
vi.mock('../src/shared/http/api-client', () => ({ apiUrl: (s: string) => '/api/' + s }))
const player = reactive({
  current: null as PlayableTrack | null,
  playing: false,
  starting: false,
  toggle: vi.fn(),
  reset: vi.fn(),
})
vi.mock('../src/shared/player/store', () => ({ usePlayer: () => player }))
vi.mock('../src/modules/works/model/song-poster', () => ({ renderInternationalSongPoster: mocks.internationalPoster, renderSongShareCard: mocks.shareCard, wechatShareQr: mocks.qr }))
let app: App | undefined
const flush = async () => { for (let i = 0; i < 5; i++) { await nextTick(); await new Promise(r => setTimeout(r, 0)) } }
const token = 'A'.repeat(43)
const shortCode = token.slice(0, 22)
const privateState = { status: 'PRIVATE', card: null, views: 0, plays: 0 }
function active(songId = token, title = '我的歌', shortCode?: string | null) {
  return { status: 'SHAREABLE', views: 5, plays: 2, card: {
    songId, shortCode, title, creator: '公开艺名', lyrics: '[Verse]\n窗台那盆薄荷\nKeep the light on', hasCover: true,
    expiresAt: new Date(Date.now() + 86400000).toISOString(),
  } }
}
function mount(origin: AudioAsset['origin'] = 'GENERATED') {
  const revision = origin === 'GENERATED' ? { id: 'revision-a', confirmed: true } as Revision : null
  const props = reactive({ open: true, workId: 'work-a', revision, asset: { id: 'audio-a', origin } as AudioAsset })
  app = createApp({ setup: () => () => h(SharePanel, props) }); app.mount(document.body.appendChild(document.createElement('div')))
  return props
}
function button(text: string, root: ParentNode = document) {
  return [...root.querySelectorAll('button')].find(b => {
    const copy = b.cloneNode(true) as HTMLButtonElement
    copy.querySelectorAll('[aria-hidden=true], small').forEach(hint => hint.remove())
    return copy.textContent?.trim() === text
  })!
}
function channel(target: string) {
  return document.querySelector<HTMLImageElement>('.international-share-channels img[src*="/share-channels/' + target + '."]')!.closest('a, button')! as HTMLAnchorElement
}
function clickChannel(target: string) {
  return clickAnchor(channel(target))
}
function clickAnchor(anchor: HTMLAnchorElement) {
  let navigates = false
  anchor.addEventListener('click', event => {
    navigates = !event.defaultPrevented
    event.preventDefault()
  }, { once: true })
  anchor.click()
  return navigates
}
function loadWechatClient() {
  const clientWindow = { location: { assign: vi.fn() }, cheerfulWechat: undefined }
  runInNewContext(readFileSync('public/brand/wechat-handoff.js', 'utf8'), {
    navigator, window: clientWindow, location: clientWindow.location, URL,
  })
  vi.stubGlobal('cheerfulWechat', clientWindow.cheerfulWechat)
}
function harmonyMobileAgent(device: 'Phone' | 'Tablet') {
  return `Mozilla/5.0 (${device}; OpenHarmony 5.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36 ArkWeb/4.1.6.1${device === 'Phone' ? ' Mobile' : ''}`
}
const shareLink = () => document.querySelector<HTMLInputElement>('.international-share-link input#song-share-link')
const shareTitle = () => document.querySelector('.international-song-details h3')?.textContent
const shareActions = () => document.querySelector('.international-share-actions')!
const copyLinkButton = () => document.querySelector<HTMLButtonElement>('.international-share-link button')!
const richCard = () => document.querySelector('.international-rich-share')!
const cardImage = new Blob(['share card image'], { type: 'image/png' })
function openPosterCustomization() {
  const trigger = button('自定义海报')
  trigger.closest('details')!.open = true
  trigger.click()
}
beforeEach(() => {
  vi.clearAllMocks()
  player.current = null; player.playing = false; player.starting = false
  setLocale('zh-CN')
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value() { this.open = true } })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value() { this.open = false } })
  Object.defineProperty(URL, 'createObjectURL', { configurable: true, value: vi.fn((image: Blob) => image === cardImage ? 'blob:share-card' : 'blob:poster') })
  Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, value: vi.fn() })
  mocks.youtubeAccount.mockResolvedValue({ enabled: false })
  mocks.create.mockResolvedValue(undefined)
  mocks.get.mockResolvedValue(privateState)
  mocks.internationalPoster.mockResolvedValue(new Blob(['image'], { type: 'image/png' }))
  mocks.shareCard.mockResolvedValue(cardImage)
  mocks.qr.mockResolvedValue('data:image/png;base64,fixture')
  mocks.lyrics.mockResolvedValue({ status: 'UNAVAILABLE', text: '', lines: [] })
  mocks.createVideo.mockRejectedValue(new Error('No video fixture'))
})
afterEach(() => { app?.unmount(); app = undefined; document.body.innerHTML = ''; vi.unstubAllGlobals(); vi.unstubAllEnvs(); vi.restoreAllMocks() })
describe('share panel state and poster lifecycle', () => {
  it('prepares the first version automatically and keeps other versions private until enabled', async () => {
    mocks.get.mockResolvedValueOnce(privateState).mockResolvedValueOnce(active())
    const props = mount(); await flush()
    expect(mocks.create).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', undefined, undefined)
    expect(shareLink()?.value).toContain('/song/' + token)
    expect(document.querySelectorAll('.international-share-channels > :is(a, button)')).toHaveLength(8)
    expect(button('启用公开试听')).toBeUndefined()
    props.asset = { ...props.asset, id: 'audio-b' }; props.revision = null
    await flush()
    expect(mocks.get).toHaveBeenLastCalledWith('work-a', 'audio-b')
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(shareLink()).toBeNull()
    const secondId = 'B'.repeat(43)
    mocks.get.mockResolvedValueOnce(active(secondId))
    button('启用公开试听', document.querySelector('.song-share-manage')!).click(); await flush()
    expect(mocks.create).toHaveBeenLastCalledWith('work-a', 'audio-b', undefined, undefined)
    await vi.waitFor(() => expect(shareLink()?.value).toBe(new URL('/song/' + secondId, location.origin).href))
  })
  it('prepares imported audio only after lyric confirmation', async () => {
    const props = mount('IMPORTED')
    await flush()
    expect(button('启用公开试听')).toBeUndefined()
    expect(mocks.create).not.toHaveBeenCalled()
    mocks.get.mockResolvedValueOnce(privateState).mockResolvedValueOnce(active())
    props.revision = { id: 'revision-import', confirmed: true } as Revision
    await flush()
    expect(mocks.create).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 'revision-import', undefined)
    expect(shareLink()?.value).toContain('/song/' + token)
  })
  it('avoids creating a public link when the initial status arrives after closing', async () => {
    let resolveStatus!: (status: typeof privateState) => void
    mocks.get.mockImplementationOnce(() => new Promise(resolve => { resolveStatus = resolve }))
    const props = mount(); await flush()
    expect(mocks.get).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a')

    props.open = false; await flush()
    resolveStatus(privateState); await flush()

    expect(mocks.create).not.toHaveBeenCalled()
    expect(shareLink()).toBeNull()
  })
  it('prepares the chorus on the sound-cover action and shares the video with the full song link', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const canShare = vi.fn(() => true)
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, headers: new Headers({ 'content-type': 'video/mp4' }),
      blob: async () => new Blob(['video data'], { type: 'video/mp4' }),
    }))
    mocks.get.mockResolvedValue(active())
    mocks.lyrics.mockResolvedValue({ status: 'READY', text: '[Chorus]\nHold this moment\nSee it in the light', lines: [
      { text: 'Hold this moment', start: 7.8, end: 9 }, { text: 'See it in the light', start: 9, end: 10 },
    ] })
    mocks.createVideo.mockResolvedValue({ id: 'rendered-clip', state: 'READY' })

    mount(); await flush()
    button('有声封面').click()
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 7800, false, cardImage)
    expect(share).not.toHaveBeenCalled()
    const composer = document.querySelector('#share-video-composer')!
    expect(composer.querySelector('video')?.getAttribute('src')).toBe('/fake-video.mp4')
    expect(composer.querySelector('input[type=range], input[type=number]')).toBeNull()
    expect(button('生成有声封面', composer)).toBeUndefined()
    button('分享视频', composer).click()
    expect(share).toHaveBeenCalledExactlyOnceWith({ title: '我的歌', url: shareLink()?.value,
      files: [expect.objectContaining({ type: 'video/mp4', name: '我的歌-music-video.mp4' })] })
  })
  it('automatically renders an opening preview for songs without a timed chorus', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, headers: new Headers({ 'content-type': 'video/mp4' }),
      blob: async () => new Blob(['video data'], { type: 'video/mp4' }),
    }))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'rendered-preview', state: 'READY' })

    mount(); await flush()
    button('有声封面').click()
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(document.querySelector('#share-video-composer')?.textContent).toContain('15 秒试听')
    expect(document.querySelector('#share-video-composer video')).not.toBeNull()
  })
  it('retries a failed chorus render at the opening once without showing a segment picker', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, headers: new Headers({ 'content-type': 'video/mp4' }),
      blob: async () => new Blob(['video data'], { type: 'video/mp4' }),
    }))
    mocks.get.mockResolvedValue(active())
    mocks.lyrics.mockResolvedValue({ status: 'READY', text: '[Chorus]\nHold this moment\nSee it in the light', lines: [
      { text: 'Hold this moment', start: 56.3, end: 58 }, { text: 'See it in the light', start: 58, end: 60 },
    ] })
    mocks.createVideo.mockResolvedValueOnce({ id: 'failed-chorus', state: 'FAILED' })
      .mockResolvedValueOnce({ id: 'ready-opening', state: 'READY' })

    mount(); await flush()
    button('有声封面').click()
    await flush()
    expect(mocks.createVideo.mock.calls).toEqual([['work-a', 'audio-a', 56300, false, cardImage], ['work-a', 'audio-a', 0, false, cardImage]])
    const composer = document.querySelector('#share-video-composer')!
    expect(composer.textContent).toContain('15 秒试听')
    expect(button('重试', composer)).toBeUndefined()
  })
  it.each(['Macintosh; Intel Mac OS X', 'X11; Linux x86_64'])('offers the WeChat QR on %s without the client helper and clears it when switching to YouTube', async userAgent => {
    const share = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent, share, clipboard: { writeText } })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    expect(mocks.create).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('5 次访问')
    expect(shareTitle()).toBe('我的歌')
    expect(channel('wechat').textContent?.trim()).toBe('微信')
    expect(channel('wechat').hash).toBe('#wechat-friend-guide')
    expect(document.querySelector('.international-share-channels a[href$="#share-timeline"]')).toBeNull()
    const copy = copyLinkButton()
    const url = new URL('/s/' + shortCode, location.origin).href
    expect(shareLink()?.value).toBe(url)
    let finish!: (data: string) => void
    mocks.qr.mockImplementationOnce(() => new Promise<string>(resolve => { finish = resolve }))
    expect(clickChannel('wechat')).toBe(false)
    await flush()
    expect(share).not.toHaveBeenCalled()
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(url, undefined)
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    expect(mocks.qr).toHaveBeenCalledTimes(1)
    expect(document.querySelector('#share-video-composer')).not.toBeNull()
    finish('data:image/png;base64,stale'); await flush()
    expect(document.querySelector('#wechat-friend-guide img')).toBeNull()
    expect(writeText).not.toHaveBeenCalled()
    copy.click(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
    writeText.mockRejectedValueOnce(new Error('denied'))
    copy.click(); await flush()
    const input = shareLink()!
    expect(input.selectionEnd! - input.selectionStart!).toBe(input.value.length)
    expect(document.body.textContent).toContain('请选中链接手动复制。')
    expect(mocks.shareCard).toHaveBeenCalledWith(expect.objectContaining({
      cover: expect.stringContaining('/songs/' + token + '/cover'),
    }))
    expect(document.querySelector('.international-share-card-image')?.getAttribute('src')).toBe('blob:share-card')
  })
  it.each(['Windows NT 10.0', 'Macintosh; Intel Mac OS X'])('opens a single WeChat QR on %s without launching or copying', async userAgent => {
    const share = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent, share, clipboard: { writeText } })
    loadWechatClient()
    vi.stubEnv('VITE_SONG_SHARE_ORIGIN', 'https://cheerfulmusic.com')
    setLocale('en')
    mocks.get.mockResolvedValue(active(token, 'My Song', shortCode))
    mount(); await flush()
    expect(channel('wechat').getAttribute('href')).toBe('#wechat-friend-guide')
    expect(clickChannel('wechat')).toBe(false)
    await flush()
    const url = 'https://cheerfulmusic.com/s/' + shortCode + '?lang=en'
    const dialog = document.querySelector<HTMLDialogElement>('#wechat-friend-guide')!
    expect(dialog.open).toBe(true)
    expect(document.activeElement).toBe(dialog.querySelector('h2'))
    expect(dialog.textContent).toContain('Send to Chat or Share to Moments')
    expect(dialog.querySelectorAll('button')).toHaveLength(1)
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(url, undefined)
    expect(dialog.querySelector('img')?.getAttribute('src')).toBe('data:image/png;base64,fixture')
    dialog.querySelector('button')?.click()
    await flush()
    expect(document.querySelector('#wechat-friend-guide')).toBeNull()
    expect(document.activeElement).toBe(channel('wechat'))
    expect(share).not.toHaveBeenCalled()
    expect(writeText).not.toHaveBeenCalled()
    expect(document.querySelector('.destination-guide a[href="weixin://"]')).toBeNull()
    expect(mocks.createVideo).not.toHaveBeenCalled()
  })
  it.each(['iPhone', harmonyMobileAgent('Phone')])('shares the playable song URL on %s even when a PNG cover is ready', async userAgent => {
    const share = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn()
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true, clipboard: { writeText } })
    loadWechatClient()
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    expect(document.querySelector('.international-share-card-image')?.getAttribute('src')).toBe('blob:share-card')
    expect(clickChannel('wechat')).toBe(false)
    expect(share).toHaveBeenCalledExactlyOnceWith({
      title: '我的歌 · 公开艺名', text: '来听听我创作的歌曲', url: shareLink()?.value,
    })
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(mocks.qr).not.toHaveBeenCalled()
    expect(writeText).not.toHaveBeenCalled()
    button('微信扫码发送歌曲卡片').click()
    await flush()
    expect(document.querySelector<HTMLDetailsElement>('#wechat-friend-guide details')?.open).toBe(true)
    expect(document.querySelector('#wechat-friend-guide img')).not.toBeNull()
  })
  it('shares the listening page immediately while the image is pending and leaves a cancelled picker alone', async () => {
    const share = vi.fn().mockRejectedValue(new DOMException('Cancelled', 'AbortError'))
    vi.stubGlobal('navigator', { userAgent: 'Android', share })
    mocks.shareCard.mockImplementationOnce(() => new Promise(() => {}))
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    clickChannel('wechat')
    expect(share).toHaveBeenCalledExactlyOnceWith({ title: '我的歌 · 公开艺名', text: '来听听我创作的歌曲', url: shareLink()?.value })
    await flush()
    expect(mocks.createVideo).not.toHaveBeenCalled()
    expect(mocks.qr).not.toHaveBeenCalled()
    expect(document.querySelector('#wechat-friend-guide')).toBeNull()
  })
  it('keeps WeChat copy and open actions visible and folds the QR when mobile system sharing fails', async () => {
    const share = vi.fn().mockRejectedValue(new Error('unavailable'))
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, clipboard: { writeText } })
    loadWechatClient()
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    clickChannel('wechat'); await flush()

    const guide = document.querySelector('#wechat-friend-guide')!
    const qrDetails = guide.querySelector<HTMLDetailsElement>('details')!
    expect(share).toHaveBeenCalledOnce()
    expect(qrDetails.open).toBe(false)
    const copyDraft = button('复制发送内容', guide)
    expect(copyDraft.closest('details')).toBeNull()
    expect(guide.querySelector('a[href="weixin://"]')?.closest('details')).toBeNull()
    copyDraft.click(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith('我的歌 · 公开艺名\n' + shareLink()?.value)
    qrDetails.querySelector('summary')!.click()
    expect(qrDetails.open).toBe(true)
    expect(qrDetails.querySelector('img')?.getAttribute('src')).toBe('data:image/png;base64,fixture')
    expect(mocks.createVideo).not.toHaveBeenCalled()
  })

  it('shows the song QR on a HarmonyOS tablet when Web Share is unavailable', async () => {
    const writeText = vi.fn()
    vi.stubGlobal('navigator', { userAgent: harmonyMobileAgent('Tablet'), clipboard: { writeText } })
    loadWechatClient()
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    expect(channel('wechat').hash).toBe('#wechat-friend-guide')
    expect(clickChannel('wechat')).toBe(false)
    await flush()
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(shareLink()?.value, 'friend')
    expect(document.querySelector('#wechat-friend-guide img')).not.toBeNull()
    expect(writeText).not.toHaveBeenCalled()
  })

  it.each(['MicroMessenger', 'WindowsWechat/test', harmonyMobileAgent('Phone') + ' MicroMessenger/8.0'])('navigates in %s to the signed public song for WeChat friends', async userAgent => {
    const share = vi.fn()
    const writeText = vi.fn()
    vi.stubGlobal('navigator', { userAgent, share, clipboard: { writeText } })
    loadWechatClient()
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    const anchor = channel('wechat')
    expect(anchor.pathname).toBe('/s/' + shortCode)
    expect(anchor.hash).toBe('#share-friend')
    let navigates = false
    anchor.addEventListener('click', event => { navigates = !event.defaultPrevented; event.preventDefault() }, { once: true })
    anchor.click(); await flush()
    expect(navigates).toBe(true)
    expect(mocks.qr).not.toHaveBeenCalled()
    expect(mocks.createVideo).not.toHaveBeenCalled()
    expect(share).not.toHaveBeenCalled()
    expect(writeText).not.toHaveBeenCalled()
  })
  it.each(['zh-CN', 'en'] as const)('prepares desktop Shorts before resolving optional direct upload in %s', async language => {
    setLocale(language)
    let resolve!: (account: { enabled: boolean; channelId: null; channelTitle: null }) => void
    mocks.youtubeAccount.mockImplementationOnce(() => new Promise(done => { resolve = done }))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    expect(channel('youtube').tagName).toBe('BUTTON')
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(document.querySelector('#share-video-composer')?.textContent).toContain('9:16')
    expect(document.querySelector('a[href="https://www.youtube.com/upload"]')).not.toBeNull()
    resolve({ enabled: true, channelId: null, channelTitle: null })
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledTimes(1)
    button(language === 'en' ? 'Upload the full song to YouTube' : '站内上传完整歌曲视频').click()
    await flush()
    expect(button(language === 'en' ? 'Connect YouTube channel' : '连接 YouTube 频道')).toBeDefined()
    expect(mocks.createVideo).toHaveBeenLastCalledWith('work-a', 'audio-a', 0, true)
    expect(document.querySelector('a[href="https://www.youtube.com/upload"]')).toBeNull()
    expect(document.querySelector('input[type="file"]')).toBeNull()
  })
  it.each([
    { destination: 'youtube', label: '下载 Shorts 视频', uploader: 'https://www.youtube.com/upload' },
    { destination: 'instagram', label: '下载 Instagram 视频', uploader: 'https://www.instagram.com/' },
  ])('offers desktop $destination download, platform and link without a share picker', async ({ destination, label, uploader }) => {
    const share = vi.fn()
    const fetch = vi.fn()
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent: 'X11; Linux x86_64', share, canShare: () => true, clipboard: { writeText } })
    vi.stubGlobal('fetch', fetch)
    mocks.youtubeAccount.mockRejectedValueOnce({ status: 404 })
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    expect(mocks.createVideo).not.toHaveBeenCalled()
    clickChannel(destination); await flush()
    expect(document.querySelector('.youtube-share-guide')).toBeNull()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    const composer = document.querySelector('#share-video-composer')!
    expect(composer.textContent).toContain('9:16')
    const download = composer.querySelector('a[download]')!
    expect(download.getAttribute('href')).toBe('/fake-video.mp4?download=true')
    expect(download.textContent?.trim()).toBe(label)
    expect(composer.querySelector(`a[href="${uploader}"]`)).not.toBeNull()
    expect(button('重试', composer)).toBeUndefined()
    expect(button('分享视频', composer)).toBeUndefined()
    button('复制歌曲链接', composer).click(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(shareLink()?.value)
    expect(share).not.toHaveBeenCalled()
    expect(fetch).not.toHaveBeenCalled()
  })
  it('retries a failed channel check in the selected YouTube workflow', async () => {
    mocks.youtubeAccount.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ enabled: true, channelId: null, channelTitle: null })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    clickChannel('youtube'); await flush()
    const guide = document.querySelector('.youtube-share-guide')!
    expect(guide.textContent).toContain('暂时无法读取 YouTube 频道')
    guide.querySelector('button')!.click()
    await flush()
    expect(button('站内上传完整歌曲视频')).toBeDefined()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
  })
  it('ignores a previous channel response after close and reopen', async () => {
    let resolve!: (account: { enabled: boolean; channelId: null; channelTitle: null }) => void
    mocks.youtubeAccount.mockImplementationOnce(() => new Promise(done => { resolve = done }))
      .mockResolvedValueOnce({ enabled: false })
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    const props = mount(); await flush()
    props.open = false; await flush()
    props.open = true; await flush()
    clickChannel('youtube'); await flush()
    resolve({ enabled: true, channelId: null, channelTitle: null }); await flush()
    expect(document.querySelector('.youtube-share-guide')).toBeNull()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(document.querySelector('a[href="https://www.youtube.com/upload"]')).not.toBeNull()
  })
  it.each(['iPhone', 'Android'])('hands the prepared MP4 to the system picker on the original %s tap and allows retry after cancellation', async userAgent => {
    const share = vi.fn().mockRejectedValueOnce(new DOMException('Cancelled', 'AbortError')).mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true })
    const blob = new Blob(['clip'], { type: 'video/mp4' })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, headers: new Headers({ 'content-type': 'video/mp4' }), blob: async () => blob }))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    expect(document.querySelector('#share-video-composer')).toBeNull()
    expect(mocks.youtubeAccount).not.toHaveBeenCalled()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(clickChannel('youtube')).toBe(false)
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.any(File)] })
    const file = share.mock.calls[0]![0].files[0]
    expect(file.name).toMatch(/\.mp4$/)
    expect(file.type).toBe('video/mp4')
    expect(file.size).toBe(blob.size)
    await flush()
    button('继续分享到 YouTube').click()
    expect(share.mock.lastCall![0].files[0]).toBe(file)
    expect(mocks.createVideo).toHaveBeenCalledTimes(1)
  })
  it('keeps YouTube disabled and discards the previous song’s late download', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare: () => true })
    const transfers: { finish: (response: Response) => void; signal: AbortSignal }[] = []
    vi.stubGlobal('fetch', vi.fn((_url, options) => new Promise<Response>(finish => transfers.push({ finish, signal: options.signal }))))
    mocks.get.mockResolvedValueOnce(active()).mockResolvedValueOnce(active('B'.repeat(43), '第二首'))
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    const props = mount(); await flush()
    expect(button('油管').disabled).toBe(true)
    expect(document.querySelector('#share-video-composer')).toBeNull()
    props.asset = { ...props.asset, id: 'audio-b' }
    await flush()
    expect(transfers[0]!.signal.aborted).toBe(true)
    expect(mocks.createVideo).toHaveBeenLastCalledWith('work-a', 'audio-b', 0, false, cardImage)
    expect(button('油管').disabled).toBe(true)
    for (const item of [...transfers].reverse()) {
      item.finish(new Response('mp4', { headers: { 'content-type': 'video/mp4' } }))
    }
    await flush()
    expect(share).not.toHaveBeenCalled()
    expect(button('油管').disabled).toBe(false)
    clickChannel('youtube')
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.objectContaining({ name: '第二首-music-video.mp4' })] })
  })
  it('gives an embedded WeChat user browser instructions without opening either uploader', async () => {
    const share = vi.fn()
    vi.stubGlobal('navigator', { userAgent: 'iPhone MicroMessenger', share, canShare: () => true })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    expect(mocks.createVideo).not.toHaveBeenCalled()
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    expect(document.querySelector('#share-video-composer')?.textContent).toContain('请用手机系统浏览器打开此页面')
    expect(share).not.toHaveBeenCalled()
    expect(mocks.youtubeAccount).not.toHaveBeenCalled()
  })

  it('replaces the short clip composer with full-song rendering for desktop YouTube', async () => {
    mocks.get.mockResolvedValue(active())
    mocks.youtubeAccount.mockResolvedValue({ enabled: true, channelId: null, channelTitle: null })
    mount(); await flush()
    button('有声封面').click()
    await flush()
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    button('站内上传完整歌曲视频').click()
    await flush()
    expect(document.querySelector('#share-video-composer')).not.toBeNull()
    expect(mocks.createVideo).toHaveBeenLastCalledWith('work-a', 'audio-a', 0, true)
    expect(document.querySelector<HTMLAnchorElement>('.youtube-share-guide a')).toBeNull()
  })

  it('shares the real image and full short link when More Options is used', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const canShare = vi.fn(() => true)
    vi.stubGlobal('navigator', { share, canShare })
    mocks.get.mockResolvedValue(active(token, '米仓山', shortCode))
    mount(); await flush()
    button('更多选项', shareActions()).click()
    const expected = {
      title: '米仓山 · 公开艺名',
      text: '来听听我创作的歌曲',
      url: new URL('/s/' + shortCode, location.origin).href,
      files: [expect.objectContaining({ name: '米仓山-share-card.png', size: cardImage.size, type: 'image/png' })],
    }
    expect(canShare).toHaveBeenLastCalledWith(expected)
    expect(share).toHaveBeenCalledExactlyOnceWith(expected)
  })

  it('retries only the status read after a confirmed change', async () => {
    mocks.get.mockResolvedValueOnce(privateState).mockRejectedValueOnce(new Error('暂时无法读取'))
    mount(); await flush()
    mocks.get.mockResolvedValueOnce(active())
    button('重新读取分享状态').click(); await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(shareTitle()).toBe('我的歌')
  })
  it('reads the current status before retrying a create whose response was lost', async () => {
    mocks.create.mockRejectedValueOnce(new Error('连接中断'))
    mount(); await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(document.body.textContent).toContain('连接中断')
    mocks.get.mockResolvedValueOnce(active())

    button('重新读取分享状态').click(); await flush()

    expect(mocks.get).toHaveBeenCalledTimes(2)
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(shareTitle()).toBe('我的歌')
  })
  it('discards an old work response after switching songs', async () => {
    let finish!: () => void
    mocks.create.mockImplementationOnce(() => new Promise<void>(resolve => { finish = resolve }))
    const props = mount(); await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    mocks.get.mockResolvedValueOnce(active('B'.repeat(43),'第二首歌'))
    props.workId = 'work-b'
    await flush()
    finish(); await flush()
    expect(shareTitle()).toBe('第二首歌')
    expect(shareLink()?.value).toContain('B'.repeat(43))
    expect(mocks.create).toHaveBeenCalledTimes(1)
  })
  it('waits for a pending write across an immediate panel remount', async () => {
    let finish!: () => void
    mocks.create.mockImplementationOnce(() => new Promise<void>(resolve => { finish = resolve }))
    mount(); await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    app?.unmount()
    mount(); await flush()
    expect(mocks.get).toHaveBeenCalledTimes(1)
    expect(button('启用公开试听')).toBeUndefined()

    mocks.get.mockResolvedValueOnce(active())
    finish(); await flush()
    expect(mocks.get).toHaveBeenCalledTimes(2)
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(shareLink()?.value).toContain('/song/' + token)
  })

  it('releases the sharing lock after a new card replaces a pending system handoff', async () => {
    let finish!: () => void
    const share = vi.fn(() => new Promise<void>(resolve => { finish = resolve }))
    vi.stubGlobal('navigator', { share, canShare: () => true })
    mocks.get.mockResolvedValueOnce(active()).mockResolvedValueOnce(active('B'.repeat(43)))
    mount(); await flush()
    button('更多选项', shareActions()).click(); await nextTick()
    expect(button('更多选项', shareActions()).disabled).toBe(true)

    button('更新分享卡片').click(); await flush()
    expect(shareLink()?.value).toContain('/song/' + 'B'.repeat(43))
    expect(button('更多选项', shareActions()).disabled).toBe(false)
    finish(); await flush()
  })

  it('invalidates an old poster after editing the selected lyric and never publishes stale render results', async () => {
    let finish!: (blob: Blob) => void
    mocks.internationalPoster.mockImplementationOnce(() => new Promise(r => { finish = r }))
    mocks.get.mockResolvedValue(active())
    mount(); await flush(); openPosterCustomization(); await flush()
    expect(mocks.internationalPoster.mock.calls[0]![0]).toMatchObject({
      artist: '公开艺名', signature: '', quote: '',
      link: new URL('/song/' + token, location.origin).href,
    })
    const section = document.querySelector('.international-poster-workspace')!
    const select = section.querySelector<HTMLSelectElement>('select')!
    select.value = 'Keep the light on'; select.dispatchEvent(new Event('change')); await flush()
    const signature = section.querySelector<HTMLInputElement>('input[maxlength="24"]')!
    signature.value = '  青风  '; signature.dispatchEvent(new Event('input')); await flush()
    finish(new Blob(['stale'], { type: 'image/png' })); await flush()
    expect(section.querySelector('img')).toBeNull()
    button('生成海报预览').click(); await flush()
    expect(mocks.internationalPoster.mock.calls[1]![0]).toMatchObject({ quote: 'Keep the light on', signature: '青风' })
    expect(section.querySelector('img')).not.toBeNull()
    app?.unmount(); app = undefined; expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:poster')
  })
  it('revocation clears the card, link and generated poster', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true); mocks.revoke.mockResolvedValue(undefined)
    mocks.get.mockResolvedValue(active())
    mount(); await flush(); openPosterCustomization(); await flush()
    mocks.get.mockResolvedValue({ ...privateState, status: 'REVOKED' })
    button('撤销本作品全部分享').click(); await flush()
    expect(mocks.revoke).toHaveBeenCalledWith('work-a')
    expect(document.querySelector('.share-song-card')).toBeNull(); expect(shareLink()).toBeNull()
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:poster')
  })
  it('revokes a single version and keeps it revoked when the panel is reopened', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    mocks.get.mockResolvedValueOnce(active()).mockResolvedValue({ ...privateState, status: 'REVOKED' })
    const props = mount(); await flush()
    button('撤销此版本分享').click(); await flush()
    expect(mocks.revokeVersion).toHaveBeenCalledExactlyOnceWith('work-a','audio-a')
    expect(mocks.revoke).not.toHaveBeenCalled()
    props.open = false; await flush()
    props.open = true; await flush()
    expect(mocks.create).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('已撤销公开试听')
    expect(shareLink()).toBeNull()
    expect(button('启用公开试听').closest('.song-share-manage')).not.toBeNull()
  })
})

describe.each(['zh-CN', 'en'] as const)('shared share panel in %s', language => {
  beforeEach(() => setLocale(language))

  it('shows the selected public card and real API counts with the channels in order', async () => {
    const english = language === 'en'
    mocks.get.mockResolvedValue(active(token, 'Live & Loud', shortCode))
    mount(); await flush()
    const panel = document.querySelector('.international-share-dialog')!
    expect(panel.querySelector('.save-info')?.textContent?.replace(/\s+/g, ' ')).toContain(
      english ? 'Public preview enabled · 5 visits · 2 plays' : '5 次访问 · 2 次播放',
    )
    expect(panel.querySelector('.international-song-details h3')?.textContent).toBe('Live & Loud')
    expect(panel.querySelector('.international-song-artist')?.textContent).toBe('公开艺名')
    expect(panel.querySelector('.international-share-card-image')?.getAttribute('src')).toBe('blob:share-card')
    expect(mocks.shareCard).toHaveBeenCalledWith(expect.objectContaining({ cover: '/api/songs/' + token + '/cover' }))
    expect(panel.querySelectorAll('img[src="/brand/logo-symbol.svg"]')).toHaveLength(1)
    expect(panel.querySelector('header img[src="/brand/logo-symbol.svg"]')).not.toBeNull()
    const entries = [...panel.querySelectorAll<HTMLElement>('.international-share-channels > *')]
    const channels = [...panel.querySelectorAll<HTMLAnchorElement>('.international-share-channels > a')]
    expect(entries.map(item => item.textContent?.trim())).toEqual(english
      ? ['WeChat', 'YouTube', 'WhatsApp', 'Instagram', 'Facebook', 'Telegram', 'X', 'Email']
      : ['微信', '油管', 'WhatsApp', '照片墙', '脸书', '电报', 'X', '邮件'])
    const baseUrl = new URL('/s/' + shortCode, location.origin).href
    const expectedUrl = english ? baseUrl + '?lang=en' : baseUrl
    expect(channels).toHaveLength(5)
    expect(channel('wechat').hash).toBe('#wechat-friend-guide')
    expect(entries[1]?.tagName).toBe('BUTTON')
    expect(entries[3]?.tagName).toBe('BUTTON')
    expect(entries[1]?.querySelector('img')?.getAttribute('src')).toBe('/brand/share-channels/youtube.png')
    expect(channels[1]?.href).toMatch(/^https:\/\/wa\.me\/\?text=/)
    expect(channels[1]?.target).toBe('_blank')
    expect(new URL(channels[1]!.href).searchParams.get('text')).toContain(expectedUrl)
    expect(new URL(channels[2]!.href).searchParams.get('u')).toBe(expectedUrl)
    expect(channels[3]?.href).toMatch(/^https:\/\/t\.me\/share\/url\?url=/)
    expect(channels[3]?.target).toBe('_blank')
    expect(new URL(channels[3]!.href).searchParams.get('url')).toBe(expectedUrl)
    expect(new URL(channels[4]!.href).searchParams.get('url')).toBe(expectedUrl + (english ? '&card=x' : '?card=x'))
    expect(entries.at(-1)?.tagName).toBe('BUTTON')
    expect(entries.at(-1)?.getAttribute('aria-haspopup')).toBe('dialog')
    const xPreview = panel.querySelector<HTMLAnchorElement>('.international-brand-menu a[href*="/x-player"]')!
    expect(xPreview.textContent?.trim()).toBe(english ? 'Preview X player' : '预览 X 播放器')
    expect(xPreview.href).toBe(new URL('/song/' + token + '/x-player' + (english ? '?lang=en' : ''), location.origin).href)
    expect(shareLink()?.value).toBe(expectedUrl)
    const copyLabel = english ? 'Copy Link' : '复制本曲链接'
    expect(copyLinkButton().getAttribute('aria-label')).toBe(copyLabel)
    expect(panel.querySelectorAll(`button[aria-label="${copyLabel}"]`)).toHaveLength(1)
    expect(button(copyLabel, shareActions())).toBeUndefined()
    expect(button(english ? 'More Options' : '更多选项', shareActions())).toBeDefined()

    const preview = panel.querySelector<HTMLButtonElement>('.international-preview')!
    expect(preview.textContent).toContain(english ? 'Preview song' : '播放试听')
    preview.click()
    expect(player.toggle).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      audio: '/api/songs/' + token + '/audio', lyrics: active().card.lyrics,
    }))
    player.current = player.toggle.mock.calls[0]![0]
    player.starting = true
    await nextTick()
    expect(preview.textContent).toContain(english ? 'Loading preview…' : '正在加载试听…')
    player.starting = false
    player.playing = true
    await nextTick()
    expect(preview.textContent).toContain(english ? 'Pause preview' : '暂停试听')
    preview.click()
    expect(player.toggle).toHaveBeenCalledTimes(2)
  })

  it.each([
    { userAgent: 'iPhone', client: 'ios' },
    { userAgent: 'Android Chrome/130.0', client: 'android' },
    { userAgent: 'iPhone MicroMessenger/8.0.60', client: 'wechat' },
    { userAgent: 'X11; Linux x86_64', client: 'desktop' },
  ])('opens the email chooser with a prefilled draft and restores focus on $userAgent', async ({ userAgent, client }) => {
    vi.stubGlobal('navigator', { userAgent })
    mocks.get.mockResolvedValue(active(token, '夜 & Day 🎵', shortCode))
    mount(); await flush()
    const emailButton = button(language === 'en' ? 'Email' : '邮件')
    const chooser = document.querySelector<HTMLDialogElement>('.share-email-dialog')!
    const expectedUrl = new URL('/s/' + shortCode + (language === 'en' ? '?lang=en' : ''), location.origin).href
    const expectedMessage = language === 'en' ? 'Come listen to my song' : '来听听我创作的歌曲'
    expect(chooser.open).toBe(false)
    expect(document.querySelector('a[href^="mailto:"]')).toBeNull()
    emailButton.click()
    await flush()
    expect(chooser.open).toBe(true)
    expect(chooser.querySelector('h2')?.textContent).toBe(language === 'en' ? 'Choose an email service' : '选择邮箱')
    expect(chooser.closest('.song-share-dialog')).toBeNull()
    expect(document.querySelector<HTMLDialogElement>('.song-share-dialog')?.open).toBe(true)
    const links = [...chooser.querySelectorAll<HTMLAnchorElement>('a')]
    const gmailWeb = { label: 'Gmail', destination: 'https://mail.google.com', subject: 'su', target: '_blank' }
    const expectedProviders = {
      ios: [
        { label: 'Gmail', destination: 'googlegmail:', subject: 'subject', target: '' },
        { ...gmailWeb, label: language === 'en' ? 'Gmail on the web' : 'Gmail 网页版' },
      ],
      android: [{ label: 'Gmail', destination: 'intent:', subject: 'subject', target: '' }],
      wechat: [gmailWeb],
      desktop: [gmailWeb, { label: 'Outlook', destination: 'https://outlook.live.com', subject: 'subject', target: '_blank' }],
    }[client as 'ios' | 'android' | 'wechat' | 'desktop']
    expect(links.map(link => [link.textContent, link.target])).toEqual(expectedProviders.map(provider => [provider.label, provider.target]))
    expect(links.map(link => {
      const url = new URL(link.href)
      return url.origin === 'null' ? url.protocol : url.origin
    })).toEqual(expectedProviders.map(provider => provider.destination))
    const subjects = links.map((link, index) => new URL(link.href).searchParams.get(expectedProviders[index]!.subject))
    expect(subjects).toEqual(expectedProviders.map(() => '夜 & Day 🎵 · 公开艺名'))
    expect(links.map(link => new URL(link.href).searchParams.get('body'))).toEqual(Array(expectedProviders.length).fill(`${expectedMessage}\r\n\r\n${expectedUrl}`))
    expect(document.activeElement).toBe(links[0])
    chooser.dispatchEvent(new Event('cancel', { cancelable: true }))
    await flush()
    expect(chooser.open).toBe(false)
    expect(document.activeElement).toBe(emailButton)
    emailButton.click(); await flush()
    button(language === 'en' ? 'Back to sharing' : '返回分享', chooser).click(); await flush()
    expect(chooser.open).toBe(false)
    expect(document.activeElement).toBe(emailButton)
  })

  it.each(['REVOKED', 'EXPIRED'])('hides preview and sharing controls for %s status', async status => {
    mocks.get.mockResolvedValue({ ...privateState, status })
    mount(); await flush()
    expect(document.querySelector('.international-preview')).toBeNull()
    expect(document.querySelector('.international-share-channels')).toBeNull()
    expect(document.querySelector('.international-share-link')).toBeNull()
    expect(document.querySelector('.international-public-note')).toBeNull()
    expect(document.querySelector('.international-brand-menu a[href*="/x-player"]')).toBeNull()
    expect(mocks.create).not.toHaveBeenCalled()
    expect(button(language === 'en' ? 'Enable public listening' : '启用公开试听').closest('.song-share-manage')).not.toBeNull()
  })

  it('removes all share actions and clears its current preview when the open grant expires', async () => {
    vi.useFakeTimers()
    try {
      const song = active()
      song.card.expiresAt = new Date(Date.now() + 3000).toISOString()
      mocks.get.mockResolvedValue(song)
      mount()
      await vi.advanceTimersByTimeAsync(10)
      const preview = document.querySelector<HTMLButtonElement>('.international-preview')!
      preview.click()
      player.current = player.toggle.mock.calls[0]![0]
      player.playing = true

      await vi.advanceTimersByTimeAsync(3000)
      expect(player.reset).toHaveBeenCalledOnce()
      expect(document.querySelector('.international-preview')).toBeNull()
      expect(document.querySelector('.international-share-channels')).toBeNull()
      expect(shareLink()).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })

  it('retires a card whose public preview has already expired', async () => {
    const expired = active()
    expired.card.expiresAt = new Date(Date.now() - 1000).toISOString()
    mocks.get.mockResolvedValue(expired)
    mount(); await flush()
    expect(document.querySelector('.international-preview')).toBeNull()
    expect(shareLink()).toBeNull()
    expect(mocks.create).not.toHaveBeenCalled()
  })
})

describe('share panel system actions', () => {
  beforeEach(() => setLocale('en'))

  it('uses the trusted daily override for outbound short links and opens the short route locally', async () => {
    vi.stubEnv('VITE_SONG_SHARE_ORIGIN', 'https://cheerfulmusic.com')
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    const publicAddress = 'https://cheerfulmusic.com/s/' + shortCode
    expect(shareLink()?.value).toBe(publicAddress + '?lang=en')
    expect(clickChannel('wechat')).toBe(false)
    await flush()
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(publicAddress + '?lang=en', undefined)
    const listening = [...document.querySelectorAll<HTMLAnchorElement>('.international-brand-menu a')]
      .find(anchor => anchor.textContent?.trim() === 'Open listening page')
    expect(listening?.href).toBe(new URL('/s/' + shortCode + '?lang=en', location.origin).href)
    const x = document.querySelector<HTMLAnchorElement>('.international-share-channels a[href^="https://twitter.com/"]')!
    expect(new URL(x.href).searchParams.get('url')).toBe(publicAddress + '?lang=en&card=x')
    const xPreview = document.querySelector<HTMLAnchorElement>('.international-brand-menu a[href*="/x-player"]')!
    expect(xPreview.href).toBe(new URL('/song/' + token + '/x-player?lang=en', location.origin).href)
  })

  it('keeps the same-origin link when the share origin override is untrusted', async () => {
    vi.stubEnv('VITE_SONG_SHARE_ORIGIN', 'https://example.com')
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    expect(shareLink()?.value).toBe(new URL('/song/' + token + '?lang=en', location.origin).href)
  })

  it('does not report clipboard completion for a different locale link', async () => {
    let finish!: () => void
    const writeText = vi.fn(() => new Promise<void>(resolve => { finish = resolve }))
    vi.stubGlobal('navigator', { clipboard: { writeText } })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    copyLinkButton().click()
    setLocale('zh-CN')
    finish(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(new URL('/song/' + token + '?lang=en', location.origin).href)
    expect(shareLink()?.value).toBe(new URL('/song/' + token, location.origin).href)
    expect(document.body.textContent).not.toContain('复制成功')
  })

  it('offers image download and the single link-bar copy when image-plus-link sharing is unavailable', async () => {
    const share = vi.fn()
    const canShare = vi.fn(() => false)
    const writeText = vi.fn().mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('unavailable'))
    vi.stubGlobal('navigator', { share, canShare, clipboard: { writeText } })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()

    button('More Options', shareActions()).click(); await flush()
    expect(share).not.toHaveBeenCalled()
    expect(writeText).not.toHaveBeenCalled()
    const image = richCard().querySelector<HTMLImageElement>('.international-share-card-image')!
    const download = richCard().querySelector<HTMLAnchorElement>('a[download]')!
    expect(download.href).toBe(image.src)
    expect(download.download).toBe('我的歌-share-card.png')

    expect(button('Copy song link', richCard())).toBeUndefined()
    copyLinkButton().click(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(new URL('/s/' + shortCode + '?lang=en', location.origin).href)
    expect(document.body.textContent).toContain('Copy successful')
    copyLinkButton().click(); await flush()
    const input = shareLink()!
    expect(input.selectionEnd! - input.selectionStart!).toBe(input.value.length)
    expect(document.body.textContent).toContain('Select the link and copy it manually.')
  })

  it('does not fall back to link-only sharing when the share sheet rejects the card', async () => {
    const share = vi.fn().mockRejectedValue(new DOMException('blocked', 'NotAllowedError'))
    const writeText = vi.fn()
    vi.stubGlobal('navigator', { share, canShare: () => true, clipboard: { writeText } })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    button('Share card', richCard()).click(); await flush()
    expect(share).toHaveBeenCalledOnce()
    expect(writeText).not.toHaveBeenCalled()
    expect(button('Share card', richCard())).toBeUndefined()
    expect(richCard().querySelector('a[download]')).not.toBeNull()
    expect(button('Copy song link', richCard())).toBeUndefined()
    expect(copyLinkButton()).toBeDefined()
  })

  it('copies the public song link and opens Instagram Direct from the friends action', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    const share = vi.fn()
    vi.stubGlobal('navigator', { clipboard: { writeText }, share, canShare: () => true })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()

    const direct = richCard().querySelector<HTMLAnchorElement>('a[href="https://www.instagram.com/direct/new/"]')!
    expect(direct.textContent?.trim()).toBe('Copy link and open Instagram Direct')
    expect(direct.target).toBe('_blank')
    expect(clickAnchor(direct)).toBe(true)
    const url = new URL('/s/' + shortCode + '?lang=en', location.origin).href
    expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
    expect(share).not.toHaveBeenCalled()
    await flush()
    expect(richCard().textContent).toContain('Song link copied. Choose a friend on Instagram')
  })

  it('keeps the song URL available for manual copying when Instagram Direct clipboard access fails', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('Clipboard denied'))
    vi.stubGlobal('navigator', { clipboard: { writeText } })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()

    expect(clickAnchor(richCard().querySelector<HTMLAnchorElement>('a[href="https://www.instagram.com/direct/new/"]')!)).toBe(true)
    await flush()
    const input = richCard().querySelector('input[readonly]') as HTMLInputElement
    expect(input.value).toBe(new URL('/s/' + shortCode + '?lang=en', location.origin).href)
    expect(input.selectionEnd).toBe(input.value.length)
    expect(richCard().textContent).not.toContain('Song link copied')
  })

  it('keeps the prepared Instagram Story image available as an explicit alternative', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { share, canShare: () => true, clipboard: { writeText } })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    const imageUrl = richCard().querySelector<HTMLImageElement>('.international-share-card-image')?.src
    button('Instagram').click(); await flush()
    button('Share Story image', document.querySelector('#share-video-composer')!.parentElement!).click()
    expect(share).toHaveBeenCalledExactlyOnceWith({
      files: [expect.objectContaining({ name: '我的歌-share-card.png', size: cardImage.size, type: 'image/png' })],
    })
    await flush()
    const url = new URL('/s/' + shortCode + '?lang=en', location.origin).href
    expect(mocks.shareCard).toHaveBeenCalledExactlyOnceWith({
      title: '我的歌', artist: '公开艺名', cover: '/api/songs/' + token + '/cover', link: url, scanLabel: 'Scan to listen',
    })
    expect(richCard().querySelector<HTMLImageElement>('.international-share-card-image')?.src).toBe(imageUrl)
    expect(richCard().textContent).toContain('Link sticker')
    expect(richCard().textContent).not.toContain('Open Instagram')
    copyLinkButton().click(); await flush()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
  })

  it.each([
    ['Mozilla/5.0 (iPhone) Safari/604.1', 'https://www.instagram.com/'],
    ['Mozilla/5.0 (Linux; Android 15) Chrome/130.0', 'intent://www.instagram.com/#Intent;'],
  ])('offers a manual Instagram upload on %s without file sharing', async (userAgent, instagram) => {
    vi.stubGlobal('navigator', { userAgent })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    expect(document.querySelector('#share-video-composer a[download]')?.getAttribute('href')).toBe('/fake-video.mp4?download=true')
    expect(button('Continue sharing to YouTube')).toBeUndefined()
    button('Instagram').click()
    await flush()
    const composer = document.querySelector('#share-video-composer')!
    expect(composer.textContent).toContain('link sticker')
    expect(composer.querySelector('a[download]')?.getAttribute('href')).toBe('/fake-video.mp4?download=true')
    expect([...composer.querySelectorAll('a')].find(link => link.textContent === 'Open Instagram')
      ?.getAttribute('href')).toContain(instagram)
  })

  it('waits for a fresh click if the Story image is still rendering', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    let finish!: (blob: Blob) => void
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare: () => true })
    mocks.shareCard.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    expect(button('Instagram').disabled).toBe(true)
    expect(mocks.createVideo).not.toHaveBeenCalled()
    finish(cardImage); await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(share).not.toHaveBeenCalled()
    button('Instagram').click(); await flush()
    button('Share Story image', document.querySelector('#share-video-composer')!.parentElement!).click()
    await flush()
    expect(share).toHaveBeenCalledOnce()
  })

  it.each([
    ['Instagram', 'iPhone'],
    ['Instagram', 'Android'],
    ['YouTube', 'iPhone'],
    ['YouTube', 'Android'],
  ])('enables %s after preloading and shares the MP4 on one tap on %s', async (destination, userAgent) => {
    const share = vi.fn().mockResolvedValue(undefined)
    let finishRender!: (value: { id: string; state: 'READY' }) => void
    let finishDownload!: (value: Blob) => void
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, headers: new Headers({ 'content-type': 'video/mp4' }),
      blob: () => new Promise<Blob>(resolve => { finishDownload = resolve }),
    }))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockImplementation(() => new Promise(resolve => { finishRender = resolve }))

    mount(); await flush()
    const shareButton = button(destination)
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(shareButton.disabled).toBe(true)
    expect(document.querySelector('.international-share-dialog')?.textContent).toContain('Preparing the video file for sharing')
    shareButton.click()
    expect(share).not.toHaveBeenCalled()
    expect(document.querySelector('#share-video-composer')).toBeNull()

    finishRender({ id: 'rendered-clip', state: 'READY' }); await flush()
    expect(shareButton.disabled).toBe(true)
    shareButton.click()
    expect(share).not.toHaveBeenCalled()
    finishDownload(new Blob(['video data'], { type: 'video/mp4' })); await flush()
    expect(shareButton.disabled).toBe(false)
    expect(share).not.toHaveBeenCalled()
    shareButton.click()
    expect(share).toHaveBeenCalledExactlyOnceWith({
      files: [expect.objectContaining({ type: 'video/mp4', name: '我的歌-music-video.mp4' })],
    })
  })

  it.each(['Instagram', 'YouTube'])('enables manual %s sharing when preparing the share file fails', async destination => {
    const share = vi.fn()
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare: () => true })
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('Video download failed')))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'rendered-clip', state: 'READY' })

    mount(); await flush()
    const shareButton = button(destination)
    expect(shareButton.disabled).toBe(false)
    shareButton.click(); await flush()
    expect(document.querySelector('#share-video-composer a[download]')?.getAttribute('href')).toBe('/fake-video.mp4?download=true')
    expect(share).not.toHaveBeenCalled()
  })

  it('discards an exported PNG that still belonged to the previous song', async () => {
    let finish!: (blob: Blob) => void
    mocks.shareCard.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    mocks.get.mockResolvedValueOnce(active()).mockResolvedValueOnce(active('B'.repeat(43), 'New song'))
    const props = mount(); await flush()
    expect(richCard().querySelector('.international-share-card-image')).toBeNull()

    props.asset = { ...props.asset, id: 'new-audio' }; await flush()
    finish(new Blob(['previous song'], { type: 'image/png' })); await flush()
    expect(URL.createObjectURL).toHaveBeenCalledExactlyOnceWith(cardImage)
    expect(shareTitle()).toBe('New song')
    expect(richCard().querySelector<HTMLAnchorElement>('a[download]')?.download).toBe('New song-share-card.png')
  })

  it('opens and closes an accessible fallback when the browser lacks native dialog methods', async () => {
    Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value: undefined })
    Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value: undefined })
    const opener = document.body.appendChild(document.createElement('button'))
    opener.focus()
    const props = mount(); await flush()
    const dialog = document.querySelector<HTMLDialogElement>('.international-share-dialog')!
    expect(dialog.classList.contains('dialog-fallback')).toBe(true)
    expect(dialog.hasAttribute('open')).toBe(true)
    expect(document.querySelector('.song-share-fallback-backdrop')).not.toBeNull()
    expect(document.activeElement).toBe(dialog.querySelector('#song-share-title'))
    const firstButton = dialog.querySelector<HTMLButtonElement>('.international-round-control')!
    const lastButton = [...dialog.querySelectorAll<HTMLElement>(
      'a[href], button:enabled, input:enabled, select:enabled, textarea:enabled, summary',
    )].at(-1)!
    const rect = new DOMRect()
    const visibleRects: DOMRectList = Object.assign([rect], { item: (index: number) => index === 0 ? rect : null })
    vi.spyOn(firstButton, 'getClientRects').mockReturnValue(visibleRects)
    vi.spyOn(lastButton, 'getClientRects').mockReturnValue(visibleRects)
    lastButton.focus()
    const event = new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true })
    lastButton.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(firstButton)
    props.open = false; await flush()
    expect(dialog.hasAttribute('open')).toBe(false)
    expect(document.querySelector('.song-share-fallback-backdrop')).toBeNull()
    expect(document.activeElement).toBe(opener)
  })

  it('returns from the email chooser to the active share dialog in legacy browsers', async () => {
    Object.defineProperty(HTMLDialogElement.prototype, 'showModal', { configurable: true, value: undefined })
    Object.defineProperty(HTMLDialogElement.prototype, 'close', { configurable: true, value: undefined })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    const shareDialog = document.querySelector<HTMLDialogElement>('.international-share-dialog')!
    const emailDialog = document.querySelector<HTMLDialogElement>('.share-email-dialog')!
    const emailButton = button('Email')
    emailButton.click(); await flush()
    expect(emailDialog.open).toBe(true)
    expect(shareDialog.getAttribute('aria-hidden')).toBe('true')
    expect(document.activeElement).toBe(emailDialog.querySelector('a'))
    const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
    document.activeElement!.dispatchEvent(escape); await flush()
    expect(escape.defaultPrevented).toBe(true)
    expect(emailDialog.open).toBe(false)
    expect(shareDialog.open).toBe(true)
    expect(shareDialog.hasAttribute('aria-hidden')).toBe(false)
    expect(document.activeElement).toBe(emailButton)
  })
})
