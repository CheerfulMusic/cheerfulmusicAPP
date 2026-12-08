// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, h, nextTick, reactive, type App } from 'vue'
import SharePanel from '../src/modules/works/components/SharePanel.vue'
import type { PlatformKind } from '../src/platform/contracts'
import { setLocale } from '../src/shared/i18n'
import type { PlayableTrack } from '../src/shared/player/store'
import type { Revision, AudioAsset } from '../src/modules/works/api/detail'

const mocks = vi.hoisted(() => ({ create: vi.fn(), get: vi.fn(), revoke: vi.fn(), revokeVersion: vi.fn(), internationalPoster: vi.fn(), shareCard: vi.fn(), qr: vi.fn(), lyrics: vi.fn(), createVideo: vi.fn(), youtubeAccount: vi.fn(), platformKind: 'web' as PlatformKind }))
vi.mock('../src/modules/works/api/detail', () => ({ createShare: mocks.create, getSongShareStatus: mocks.get,
  revokeShares: mocks.revoke, revokeSongShare: mocks.revokeVersion, getPlaybackLyrics: mocks.lyrics,
  createSongShareVideo: mocks.createVideo, songShareVideoSource: () => '/same-origin-render-audio', songShareVideoFile: () => '/fake-video.mp4' }))
vi.mock('../src/modules/works/api/youtube', () => ({ youtubeAccount: mocks.youtubeAccount }))
vi.mock('../src/platform', async importOriginal => {
  const { platform } = await importOriginal<typeof import('../src/platform')>()
  return { platform: { ...platform, get kind() { return mocks.platformKind } } }
})
vi.mock('../src/shared/http/api-client', () => ({
  currentCreatorId: () => 'owner-a',
  apiUrl: (s: string) => (mocks.platformKind === 'web' ? '' : location.origin) + '/api/' + s,
}))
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
const channelGrid = () => document.querySelector('.international-share-channels')!
const headerActions = () => document.querySelectorAll('.international-share-header :is(button, a, summary)')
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
  mocks.platformKind = 'web'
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
  it.each(['iPhone MicroMessenger/8.0', 'Android Chrome/130.0 MicroMessenger/8.0'])(
    'opens the HTTPS share entries on the first tap in %s', async userAgent => {
      vi.stubGlobal('navigator', { userAgent })
      mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
      mount(); await flush()

      const songUrl = new URL('/s/' + shortCode, location.origin).href
      const whatsapp = new URL(channel('whatsapp').href)
      const telegram = new URL(channel('telegram').href)
      expect(whatsapp.origin + whatsapp.pathname).toBe('https://wa.me/')
      expect(whatsapp.searchParams.get('text')).toBe(songUrl + '?card=whatsapp')
      expect(telegram.origin + telegram.pathname).toBe('https://t.me/share/url')
      expect(telegram.searchParams.get('url')).toBe(songUrl)
      expect(telegram.searchParams.get('text')).toContain('我的歌 · 公开艺名')
      for (const name of ['whatsapp', 'telegram']) {
        expect(channel(name).target).toBe('_blank')
        expect(clickChannel(name)).toBe(true)
        await nextTick()
        expect(document.body.textContent).not.toContain('应用未打开？')
      }
    },
  )

  it('uses app links and keeps the HTTPS fallback available in iPhone Safari', async () => {
    vi.stubGlobal('navigator', { userAgent: 'iPhone Version/18.7 Safari/604.1' })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()

    expect(channel('whatsapp').href).toMatch(/^whatsapp:\/\/send\?text=/)
    expect(channel('telegram').href).toMatch(/^tg:\/\/msg_url\?url=/)
    for (const [name, origin] of [['whatsapp', 'https://wa.me'], ['telegram', 'https://t.me']]) {
      expect(clickChannel(name)).toBe(true)
      await nextTick()
      const fallback = document.querySelector<HTMLAnchorElement>(`.international-story-guide a[href^="${origin}"]`)
      expect(fallback?.textContent).toContain('应用未打开？')
      expect(fallback?.target).toBe('_blank')
    }
  })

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
  it('prepares the chorus on the desktop sound-cover action and shares the video with the full song link', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const canShare = vi.fn(() => true)
    vi.stubGlobal('navigator', { userAgent: 'Macintosh', share, canShare })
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
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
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
    const videoJobs = mocks.createVideo.mock.calls.length
    const anchor = channel('wechat')
    expect(anchor.pathname).toBe('/s/' + shortCode)
    expect(anchor.hash).toBe('#share-friend')
    let navigates = false
    anchor.addEventListener('click', event => { navigates = !event.defaultPrevented; event.preventDefault() }, { once: true })
    anchor.click(); await flush()
    expect(navigates).toBe(true)
    expect(mocks.qr).not.toHaveBeenCalled()
    expect(mocks.createVideo).toHaveBeenCalledTimes(videoJobs)
    expect(share).not.toHaveBeenCalled()
    expect(writeText).not.toHaveBeenCalled()
  })
  it.each(['zh-CN', 'en'] as const)('prepares desktop Shorts without checking or exposing direct upload in %s', async language => {
    setLocale(language)
    mocks.youtubeAccount.mockResolvedValue({ enabled: true, channelId: 'channel', channelTitle: 'Channel' })
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    expect(channel('youtube').tagName).toBe('BUTTON')
    expect(clickChannel('youtube')).toBe(false)
    await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(document.querySelector('#share-video-composer')?.textContent).toContain('9:16')
    expect(document.querySelector('a[href="https://www.youtube.com/upload"]')).not.toBeNull()
    expect(mocks.youtubeAccount).not.toHaveBeenCalled()
    expect(button(language === 'en' ? 'Upload the full song to YouTube' : '站内上传完整歌曲视频')).toBeUndefined()
    expect(document.querySelector('.youtube-upload-controls')).toBeNull()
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
  it.each(['Windows NT 10.0 WindowsWechat/4.1', 'Macintosh MacWechat/4.1'])(
    'uses desktop poster downloads and keeps both video flows in %s', async userAgent => {
      const writeText = vi.fn().mockResolvedValue(undefined)
      const share = vi.fn()
      vi.stubGlobal('navigator', { userAgent, clipboard: { writeText }, share, canShare: () => true })
      mocks.get.mockResolvedValue(active())
      mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
      mount(); await flush()

      expect(richCard().querySelector('a[download]')?.getAttribute('href')).toBe('blob:share-card')
      expect(richCard().textContent).toContain('用默认浏览器打开此页后再下载')
      expect(richCard().textContent).not.toContain('长按')
      expect(button('更多选项', channelGrid())).toBeUndefined()
      expect(document.querySelector('.instagram-direct-action')).toBeNull()

      openPosterCustomization(); await flush()
      const custom = document.querySelector('.international-poster-workspace')!
      expect(custom.querySelector('a[download]')?.getAttribute('href')).toBe('blob:poster')
      expect(custom.textContent).not.toContain('长按')

      clickChannel('youtube'); await flush()
      expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
      expect(document.querySelector('.instagram-direct-action')).toBeNull()
      clickChannel('instagram'); await flush()
      const composer = document.querySelector('#share-video-composer')!
      expect(composer.querySelector('video')?.getAttribute('src')).toBe('/fake-video.mp4')
      expect(composer.querySelector('a[href="https://www.instagram.com/"]')).not.toBeNull()
      const direct = document.querySelector<HTMLAnchorElement>('.instagram-direct-action')!
      expect(composer.nextElementSibling?.contains(direct)).toBe(true)
      expect(direct.href).toBe('https://www.instagram.com/direct/new/')
      expect(clickAnchor(direct)).toBe(true)
      await flush()
      expect(writeText).toHaveBeenCalledExactlyOnceWith(shareLink()?.value)
      expect(direct.parentElement?.textContent).toContain('歌曲链接已复制')
      expect(share).not.toHaveBeenCalled()
    })
  it.each(['iPhone', 'Android'])('hands the prepared MP4 to the system picker on the original %s tap and allows retry after cancellation', async userAgent => {
    const share = vi.fn().mockRejectedValueOnce(new DOMException('Cancelled', 'AbortError')).mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true })
    const blob = new Blob(['clip'], { type: 'video/mp4' })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, headers: new Headers({ 'content-type': 'video/mp4' }), blob: async () => blob }))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    expect(document.querySelector('#share-video-composer.share-video-compact')).not.toBeNull()
    expect(mocks.youtubeAccount).not.toHaveBeenCalled()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    button('分享有声封面').click()
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.any(File)] })
    const file = share.mock.calls[0]![0].files[0]
    expect(file.name).toMatch(/\.mp4$/)
    expect(file.type).toBe('video/mp4')
    expect(file.size).toBe(blob.size)
    await flush()
    button('分享有声封面').click()
    expect(share.mock.lastCall![0].files[0]).toBe(file)
    expect(mocks.createVideo).toHaveBeenCalledTimes(1)
  })
  it('keeps video sharing disabled and discards the previous song’s late download', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare: () => true })
    const transfers: { finish: (response: Response) => void; signal: AbortSignal }[] = []
    vi.stubGlobal('fetch', vi.fn((_url, options) => new Promise<Response>(finish => transfers.push({ finish, signal: options.signal }))))
    mocks.get.mockResolvedValueOnce(active()).mockResolvedValueOnce(active('B'.repeat(43), '第二首'))
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    const props = mount(); await flush()
    expect(button('分享有声封面').disabled).toBe(true)
    props.asset = { ...props.asset, id: 'audio-b' }
    await flush()
    expect(transfers[0]!.signal.aborted).toBe(true)
    expect(mocks.createVideo).toHaveBeenLastCalledWith('work-a', 'audio-b', 0, false, cardImage)
    expect(button('分享有声封面').disabled).toBe(true)
    for (const item of [...transfers].reverse()) {
      item.finish(new Response('mp4', { headers: { 'content-type': 'video/mp4' } }))
    }
    await flush()
    expect(share).not.toHaveBeenCalled()
    expect(button('分享有声封面').disabled).toBe(false)
    button('分享有声封面').click()
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.objectContaining({ name: '第二首-music-video.mp4' })] })
  })
  it('prepares video in WeChat without the system share API and offers a download', async () => {
    vi.stubGlobal('navigator', { userAgent: 'iPhone MicroMessenger' })
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'rendered-clip', state: 'READY' })

    mount(); await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    const composer = document.querySelector('#share-video-composer')!
    expect(composer.textContent).toContain('此浏览器无法分享视频。')
    expect(composer.textContent).toContain('在 Safari 打开此页')
    expect(button('分享有声封面', composer).disabled).toBe(true)
    expect(button('保存视频', composer).disabled).toBe(true)
    expect(mocks.youtubeAccount).not.toHaveBeenCalled()
  })

  it('keeps desktop poster and Instagram DM links without a duplicate card share button', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const canShare = vi.fn(() => true)
    vi.stubGlobal('navigator', { userAgent: 'Windows NT 10.0', share, canShare })
    mocks.get.mockResolvedValue(active(token, '米仓山', shortCode))
    mount(); await flush()
    expect(button('分享图卡', richCard())).toBeUndefined()
    expect(richCard().querySelector('a[download]')?.textContent?.trim()).toBe('下载海报')
    expect(richCard().querySelector('a[href="https://www.instagram.com/direct/new/"]')?.textContent?.trim())
      .toBe('复制链接并打开 IG 私信')
    button('更多选项', channelGrid()).click()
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
    button('更多选项', channelGrid()).click(); await nextTick()
    expect(button('更多选项', channelGrid()).disabled).toBe(true)

    button('更新分享卡片').click(); await flush()
    expect(shareLink()?.value).toContain('/song/' + 'B'.repeat(43))
    expect(button('更多选项', channelGrid()).disabled).toBe(false)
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
  it.each(['iPhone MicroMessenger', 'iPhone Version/18.7 Safari/604.1'])('shares the poster PNG on the original tap in %s', async userAgent => {
    const share = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()

    button('下载海报', richCard()).click()
    expect(share).toHaveBeenCalledExactlyOnceWith({
      files: [expect.objectContaining({ type: 'image/png', size: cardImage.size, name: expect.stringMatching(/\.png$/) })],
    })
    expect(richCard().querySelector('a[download]')).toBeNull()
  })

  it.each(['iPhone MicroMessenger', 'iPhone Version/18.7 Safari/604.1'])('supports saving a custom poster and keeps the preview if sharing fails in %s', async userAgent => {
    const share = vi.fn().mockRejectedValue(new DOMException('Blocked by browser', 'NotAllowedError'))
    vi.stubGlobal('navigator', { userAgent, share, canShare: () => true })
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    openPosterCustomization(); await flush()

    const poster = document.querySelector('.international-poster-workspace')!
    const insideWechat = userAgent.includes('MicroMessenger')
    expect(poster.querySelector('img')?.getAttribute('src')).toMatch(insideWechat ? /^data:image\/png;base64,.+/ : /^blob:/)
    expect(poster.querySelector('a[download]')).toBeNull()
    expect(button('分享海报图片', poster)).toBeUndefined()
    button('保存海报', poster).click()
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.objectContaining({ type: 'image/png', size: 5 })] })
    await flush()
    const notice = document.querySelector('.notice[role="status"]')?.textContent
    expect(notice).toContain('请长按海报')
    expect(notice?.includes('Safari')).toBe(insideWechat)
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
    const shareStatus = panel.querySelector('.save-info')?.textContent?.replace(/\s+/g, ' ').trim()
    expect(shareStatus).toContain(
      english ? 'Public preview enabled · 5 visits' : '5 次访问',
    )
    expect(shareStatus).not.toMatch(/2 plays|2 次播放/)
    expect(panel.querySelector('.international-song-details h3')?.textContent).toBe('Live & Loud')
    expect(panel.querySelector('.international-song-artist')?.textContent).toBe('公开艺名')
    expect(panel.querySelector('.international-share-card-image')?.getAttribute('src')).toBe('blob:share-card')
    expect(mocks.shareCard).toHaveBeenCalledWith(expect.objectContaining({ cover: '/api/songs/' + token + '/cover' }))
    expect(panel.querySelectorAll('img[src="/brand/logo-symbol.svg"]')).toHaveLength(1)
    expect(panel.querySelector('header img[src="/brand/logo-symbol.svg"]')).not.toBeNull()
    const entries = [...panel.querySelectorAll<HTMLElement>('.international-share-channels > *')]
    const channels = [...panel.querySelectorAll<HTMLAnchorElement>('.international-share-channels > a')]
    expect(entries.map(item => item.textContent?.trim())).toEqual(english
      ? ['WeChat', 'YouTube', 'WhatsApp', 'Instagram', 'Facebook', 'Telegram', 'X', 'More Options']
      : ['微信', '油管', 'WhatsApp', '照片墙', '脸书', '电报', 'X', '更多选项'])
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
    expect(entries.at(-1)?.querySelector('.international-more-icon')).not.toBeNull()
    expect(headerActions()).toHaveLength(1)
    expect(headerActions()[0]?.getAttribute('aria-label')).toBe(english ? 'Close sharing' : '关闭分享')
    expect(shareLink()?.value).toBe(expectedUrl)
    const copyLabel = english ? 'Copy Link' : '复制本曲链接'
    expect(copyLinkButton().getAttribute('aria-label')).toBe(copyLabel)
    expect(panel.querySelectorAll(`button[aria-label="${copyLabel}"]`)).toHaveLength(1)
    expect(panel.querySelector('.international-share-actions')).toBeNull()
    expect(panel.querySelector('.share-email-dialog')).toBeNull()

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

  it.each(['iPhone', 'Android Chrome/130.0', 'iPhone MicroMessenger/8.0.60', 'WindowsWechat/test', 'X11; Linux x86_64'])(
    'keeps the poster and separates share management actions on %s', async userAgent => {
    vi.stubGlobal('navigator', { userAgent })
    mocks.get.mockResolvedValue(active(token, '夜 & Day 🎵', shortCode))
    mount(); await flush()
    const entries = channelGrid().querySelectorAll(':scope > :is(a, button)')
    const desktopWechat = userAgent.includes('WindowsWechat')
    const desktop = userAgent.startsWith('X11') || desktopWechat
    expect(entries).toHaveLength(desktopWechat ? 7 : desktop ? 8 : 5)
    expect(headerActions()).toHaveLength(1)
    const more = button(language === 'en' ? 'More Options' : '更多选项', channelGrid())
    if (desktop && !desktopWechat) expect(entries[entries.length - 1]).toBe(more)
    else expect(more).toBeUndefined()
    expect(channelGrid().querySelector('img[src$="/email.svg"]')).toBeNull()
    const downloads = document.querySelectorAll('a[download]')
    const posterLabel = language === 'en' ? 'Download Poster' : '下载海报'
    const insideWechat = /MicroMessenger|WindowsWechat/.test(userAgent)
    if (!desktopWechat && (insideWechat || userAgent.includes('iPhone'))) {
      expect(downloads).toHaveLength(0)
      expect(button(posterLabel, richCard())).toBeDefined()
      expect(richCard().querySelector('img.international-share-card-image')?.getAttribute('src'))
        .toMatch(insideWechat ? /^data:image\/png;base64,.+/ : /^blob:/)
    } else {
      expect(downloads).toHaveLength(1)
      const download = downloads[0]!
      expect(richCard().contains(download)).toBe(true)
      expect(download.textContent?.trim()).toBe(posterLabel)
      expect(download.getAttribute('href')).toBe('blob:share-card')
    }
    const manage = document.querySelector('.song-share-manage')!
    expect([...manage.querySelectorAll('.share-management-action')].map(item => item.textContent?.trim()))
      .toEqual(language === 'en'
        ? ['Update share card', 'Revoke sharing for this version', 'Revoke all shares for this song']
        : ['更新分享卡片', '撤销此版本分享', '撤销本作品全部分享'])
    if (desktop && !desktopWechat) {
      more.click(); await flush()
      expect(document.activeElement).toBe(richCard().querySelector('#rich-share-heading'))
    }
  })

  it.each(['REVOKED', 'EXPIRED'])('hides preview and sharing controls for %s status', async status => {
    mocks.get.mockResolvedValue({ ...privateState, status })
    mount(); await flush()
    expect(document.querySelector('.international-preview')).toBeNull()
    expect(document.querySelector('.international-share-channels')).toBeNull()
    expect(document.querySelector('.international-share-link')).toBeNull()
    expect(document.querySelector('.international-public-note')).toBeNull()
    expect(headerActions()).toHaveLength(1)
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

  it.each(['ios', 'android'] as const)('renders only the close action in the %s app share header', async kind => {
    mocks.platformKind = kind
    mocks.get.mockResolvedValue(active())
    mount(); await flush()

    expect(headerActions()).toHaveLength(1)
    expect(headerActions()[0]?.getAttribute('aria-label')).toBe('Close sharing')
    expect(channel('wechat')).toBeTruthy()
    expect(document.querySelector('.song-share-manage > summary')?.textContent).toBe('Manage sharing')
  })

  it('uses the trusted daily override for outbound short links', async () => {
    vi.stubEnv('VITE_SONG_SHARE_ORIGIN', 'https://cheerfulmusic.com')
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mount(); await flush()
    const publicAddress = 'https://cheerfulmusic.com/s/' + shortCode
    expect(shareLink()?.value).toBe(publicAddress + '?lang=en')
    expect(clickChannel('wechat')).toBe(false)
    await flush()
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(publicAddress + '?lang=en', undefined)
    const x = document.querySelector<HTMLAnchorElement>('.international-share-channels a[href^="https://twitter.com/"]')!
    expect(new URL(x.href).searchParams.get('url')).toBe(publicAddress + '?lang=en&card=x')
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

    button('More Options', channelGrid()).click(); await flush()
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
    button('More Options', channelGrid()).click(); await flush()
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
    'Mozilla/5.0 (iPhone) Safari/604.1',
    'Mozilla/5.0 (Linux; Android 15) Chrome/130.0',
  ])('shows the available video save action on %s without file sharing', async userAgent => {
    vi.stubGlobal('navigator', { userAgent })
    mocks.get.mockResolvedValue(active(token, '我的歌', shortCode))
    mocks.createVideo.mockResolvedValue({ id: 'clip', state: 'READY' })
    mount(); await flush()
    const composer = document.querySelector('#share-video-composer')!
    expect(button('Share music video', composer).disabled).toBe(true)
    if (userAgent.includes('iPhone')) {
      expect(button('Save video', composer).disabled).toBe(true)
      expect(composer.textContent).toContain('This browser can’t open the menu for saving to Photos.')
      expect(composer.querySelector('a.mobile-video-save')).toBeNull()
    } else {
      expect(composer.textContent).toContain('Save it and upload it in YouTube or Instagram.')
      expect(composer.querySelector('a.mobile-video-save')?.getAttribute('href')).toBe('/fake-video.mp4?download=true')
    }
  })

  it('waits for the prepared card before rendering the mobile video', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    let finish!: (blob: Blob) => void
    vi.stubGlobal('navigator', { userAgent: 'iPhone', share, canShare: () => true })
    mocks.shareCard.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    mocks.get.mockResolvedValue(active())
    mount(); await flush()
    expect(button('Share music video')).toBeUndefined()
    expect(mocks.createVideo).not.toHaveBeenCalled()
    finish(cardImage); await flush()
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(share).not.toHaveBeenCalled()
  })

  it.each(['Mozilla/5.0 (iPhone) Version/18.7 Mobile Safari/604.1', 'Android', 'iPhone MicroMessenger'])('shows a single video action and shares the MP4 on one tap on %s', async userAgent => {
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
    const composer = document.querySelector('#share-video-composer')!
    const shareButton = button('Share music video', composer)
    expect([...channelGrid().children].map(entry => entry.textContent?.trim())).toEqual([
      'WeChat', 'WhatsApp', 'Facebook', 'Telegram', 'X',
    ])
    expect(button('Music video')).toBeUndefined()
    expect(button('Share card', richCard())).toBeUndefined()
    expect(richCard().querySelector('.international-card-primary')?.textContent).toBe('Download Poster')
    expect(shareButton.nextElementSibling?.textContent).toBe('Save video')
    expect(composer.querySelector('#mobile-video-guide')?.textContent).toContain('Choose YouTube or Instagram in your phone’s share menu.')
    expect(composer.textContent?.includes('Swipe across the apps and tap More.')).toBe(userAgent.includes('iPhone'))
    expect(mocks.createVideo).toHaveBeenCalledExactlyOnceWith('work-a', 'audio-a', 0, false, cardImage)
    expect(shareButton.disabled).toBe(true)
    expect(composer.textContent).toContain('Creating the music video')
    shareButton.click()
    expect(share).not.toHaveBeenCalled()

    finishRender({ id: 'rendered-clip', state: 'READY' }); await flush()
    if (userAgent.includes('Safari')) {
      expect(button('Save video', composer).disabled).toBe(true)
      const audio = composer.querySelector('.share-video-audio')!
      expect(button('Save preview audio', audio)).toBeDefined()
      expect(audio.querySelector('a[download]')).toBeNull()
    }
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
    if (userAgent.includes('Safari')) {
      await flush()
      const save = button('Save video', composer)
      expect(save.disabled).toBe(false)
      const note = composer.querySelector('#' + save.getAttribute('aria-describedby'))
      expect(note?.textContent).toContain('Choose Save Video in the system share menu to save to Photos.')
      expect(composer.querySelector('a.mobile-video-save')).toBeNull()
      share.mockRejectedValueOnce(new DOMException('Blocked by browser', 'NotAllowedError'))
      save.click()
      expect(share).toHaveBeenLastCalledWith({ files: [share.mock.calls[0]![0].files[0]] })
      await flush()
      expect(composer.textContent).toContain('Could not open the menu for saving to Photos. Try again.')
      expect(save.disabled).toBe(false)
    }
  })

  it('offers a video download when WeChat rejects the share', async () => {
    const share = vi.fn().mockRejectedValue(new DOMException('Blocked by browser', 'NotAllowedError'))
    vi.stubGlobal('navigator', { userAgent: 'iPhone MicroMessenger', share, canShare: () => true })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('video data', {
      headers: { 'content-type': 'video/mp4' },
    })))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'rendered-clip', state: 'READY' })

    mount(); await flush()
    button('Share music video').click()
    expect(share).toHaveBeenCalledOnce()
    await flush()
    const composer = document.querySelector('#share-video-composer')!
    expect(button('Save video', composer)).toBeDefined()
    expect(composer.querySelector(':scope > [role="status"]')?.textContent).toBe('Save the video and upload it in the destination app.')
  })

  it('keeps saving available when preparing the share file fails', async () => {
    const share = vi.fn()
    vi.stubGlobal('navigator', { userAgent: 'Android', share, canShare: () => true })
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('Video download failed')))
    mocks.get.mockResolvedValue(active())
    mocks.createVideo.mockResolvedValue({ id: 'rendered-clip', state: 'READY' })

    mount(); await flush()
    const shareButton = button('Share music video')
    expect(shareButton.disabled).toBe(true)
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

})
