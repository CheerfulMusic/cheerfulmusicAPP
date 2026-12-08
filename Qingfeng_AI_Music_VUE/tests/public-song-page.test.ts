// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { describe, expect, it, vi } from 'vitest'

const script = readFileSync('public/brand/song-share.js', 'utf8')
const player = readFileSync('public/brand/song-player.js', 'utf8')
const community = readFileSync('public/brand/song-community.js', 'utf8')
const wechatCard = readFileSync('public/brand/wechat-card.js', 'utf8')
const handoff = readFileSync('public/brand/wechat-handoff.js', 'utf8')
const template = readFileSync('../Qingfeng_AI_Music/qf-server/src/main/resources/song.html', 'utf8')
const wechatGuideTemplate = readFileSync('../Qingfeng_AI_Music/qf-server/src/main/resources/wechat-song-share.html', 'utf8')
const wechatGuideScript = readFileSync('public/brand/wechat-song-share.js', 'utf8')
const description = '我在 Cheerful Music 创作了一首歌曲，邀请你来听听'

function openSong(id: string, inWechat = false, agent = 'WebTest', canShare = true, englishShare = false,
  { shortCode, xCard = false, ipadDesktop = false }: { shortCode?: string; xCard?: boolean; ipadDesktop?: boolean } = {}) {
  const site = 'https://cheerfulmusic.com'
  const url = site + (shortCode ? '/s/' + shortCode : '/song/' + id)
  const api = site + '/api/songs/' + id
  const fields: Record<string, string> = {
    title: '歌曲 ' + id, creator: '青风', url, image: api + '/cover',
    siteName: '青风音乐 Cheerful Music', timelineTitle: '青风音乐 Cheerful Music｜歌曲 ' + id + ' · 青风',
    lyricLines: '<p>第一句</p>', duration: '', durationLabel: '–:––', artistId: '',
    thumbnail: api + '/thumbnail.png', audio: api + '/audio',
    wechatUrl: url, wechatDescription: description,
    wechatButtonLabel: englishShare ? 'WeChat' : '微信',
    wechatQrAlt: englishShare ? 'WeChat sharing QR code' : '微信分享二维码',
    shareUrl: englishShare ? url + '?lang=en' : url,
    shareLocale: englishShare ? 'en_US' : 'zh_CN',
    description: englishShare ? 'Come listen to this song on Cheerful Music.' : description,
  }
  fields.shareSiteName = englishShare ? 'Cheerful Music' : fields.siteName
  fields.shareTitle = englishShare ? fields.title + ' · ' + fields.creator : fields.timelineTitle
  fields.canonical = fields.shareUrl + (xCard ? (englishShare ? '&card=x' : '?card=x') : '')
  fields.richImage = fields.thumbnail + '?card=rich'
  fields.richImageType = 'image/png'
  fields.richImageWidth = '1200'
  fields.richImageHeight = '630'
  fields.imageAlt = 'Song artwork'
  fields.twitterCard = xCard ? 'player' : 'summary_large_image'
  fields.twitterImage = xCard ? fields.thumbnail + '?card=x' : fields.richImage
  fields.xPlayerMeta = ''
  const page = new DOMParser().parseFromString(template.replace(/\{\{(\w+)}}/g, (_, key) => fields[key]), 'text/html')
  document.head.innerHTML = page.head.innerHTML
  document.body.innerHTML = page.body.innerHTML
  const location = new URL(fields.canonical)
  location.searchParams.set('from', 'timeline')
  location.searchParams.set('isappinstalled', '0')
  location.hash = 'player'
  const config = { appId: 'fixture', timestamp: 9, nonceStr: 'nonce', signature: 'signature' }
  const fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => config })
  const navigator = {
    userAgent: inWechat && agent === 'WebTest' ? 'MicroMessenger/test' : agent,
    platform: ipadDesktop ? 'MacIntel' : '', maxTouchPoints: ipadDesktop ? 5 : 0,
    clipboard: { writeText: vi.fn().mockResolvedValue(undefined) }, share: vi.fn().mockResolvedValue(undefined),
    canShare: vi.fn().mockReturnValue(canShare),
  }
  const wx = { ready: vi.fn(), error: vi.fn(), config: vi.fn(), updateAppMessageShareData: vi.fn(), updateTimelineShareData: vi.fn() }
  const assign = vi.fn()
  const browserLocation = Object.assign(location, { assign })
  const globals = {
    window: { location: browserLocation, wx, addEventListener: vi.fn() },
    document, navigator, location: browserLocation, URL, fetch, wx, console: { warn: vi.fn() },
    setTimeout: vi.fn((_handler: () => void, _milliseconds: number) => 1), clearTimeout: vi.fn(),
  }
  runInNewContext(handoff, globals)
  runInNewContext(wechatCard, globals)
  const qr = vi.fn().mockResolvedValue('data:image/png;base64,fixture')
  runInNewContext(script.replace("import('/brand/song-poster.js')", 'loadSongPoster()'),
    { ...globals, loadSongPoster: async () => ({ wechatShareQr: qr }) })
  return { fields, api, navigator, location, assign, config, fetch, wx, globals, qr }
}

const button = (id: string) => document.getElementById(id) as HTMLButtonElement

describe('WeChat song sharing handoff', () => {
  it.each([
    ['iPhone MicroMessenger/8.0', true, true],
    ['Android Mobile MicroMessenger/8.0', true, true],
    ['Windows NT 10.0 MicroMessenger/8.0', false, true],
    ['iPhone Safari/18.0', false, false],
  ])('sets the correct guide on %s while preserving card preparation', (userAgent, mobileWechat, inWechat) => {
    const page = new DOMParser().parseFromString(wechatGuideTemplate, 'text/html')
    const prepare = vi.fn()
    runInNewContext(wechatGuideScript, { document: page, navigator: { userAgent }, window: { cheerfulWechatCard: { prepare } } })

    expect(page.querySelector('.wechat-menu-arrow')).toBeTruthy()
    expect(page.getElementById('wechat-menu-guide')?.hidden).toBe(!mobileWechat)
    expect(page.getElementById('wechat-share-instruction')?.hidden).toBe(mobileWechat)
    expect(prepare).toHaveBeenCalledTimes(inWechat ? 1 : 0)
  })
})

describe('public song listener page', () => {
  function clickDestination(id: string) {
    document.getElementById('share-sheet')!.setAttribute('open', '')
    const target = button(id)
    target.onclick!.call(target, { isTrusted: true } as PointerEvent)
  }

  it.each([
    'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0)',
    'Mozilla/5.0 (Linux; Android 14) Mobile',
  ])('hands off either destination on %s without waiting for the clipboard', async agent => {
    const { fields, navigator, assign } = openSong('song-direct', false, agent)
    for (const target of ['friend', 'timeline']) {
      assign.mockClear()
      navigator.clipboard.writeText.mockClear()
      let permit!: () => void
      navigator.clipboard.writeText.mockImplementationOnce(() => new Promise<void>(resolve => { permit = resolve }))
      button(target).click()
      expect(assign).not.toHaveBeenCalled()
      expect(navigator.clipboard.writeText).not.toHaveBeenCalled()

      clickDestination(target)
      const title = target === 'friend' ? fields.title + ' · ' + fields.creator : fields.timelineTitle
      expect(assign).toHaveBeenCalledExactlyOnceWith('weixin://')
      expect(navigator.clipboard.writeText).toHaveBeenCalledExactlyOnceWith(title + '\n' + fields.url)
      expect(navigator.share).not.toHaveBeenCalled()
      permit()
      await Promise.resolve()
      expect(assign).toHaveBeenCalledTimes(1)
    }
  })

  it.each([['Windows NT 10.0', false], ['Macintosh; Intel Mac OS X', true]] as const)('shows a localized desktop QR on %s', async (agent, english) => {
    const { fields, navigator, assign, qr } = openSong('song-desktop', false, agent, true, english)
    expect(button('wechat').hidden).toBe(false)
    expect(button('friend').hidden).toBe(true)
    expect(button('timeline').hidden).toBe(true)
    clickDestination('wechat')
    expect(button('wechat').textContent).toBe(english ? 'WeChat' : '微信')
    expect(document.getElementById('wechat-feedback')?.textContent).toBe(english ? 'Generating QR code…' : '正在生成二维码…')
    await vi.waitFor(() => expect(qr).toHaveBeenCalledExactlyOnceWith(fields.shareUrl, undefined))
    await vi.waitFor(() => expect((document.getElementById('wechat-qr') as HTMLImageElement).hidden).toBe(false))
    expect(button('wechat').getAttribute('aria-pressed')).toBe('true')
    expect(document.getElementById('wechat-qr')?.getAttribute('alt')).toBe(fields.wechatQrAlt)
    expect(document.getElementById('channel-instruction')?.textContent).toContain(english
      ? 'Send to Chat or Share to Moments' : '「发送给朋友」或「分享到朋友圈」')
    expect(document.getElementById('desktop-draft')?.hidden).toBe(true)
    expect(assign).not.toHaveBeenCalled()
    expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
    expect(navigator.share).not.toHaveBeenCalled()
  })

  it.each([
    ['friend', '转发…', 'WindowsWechat/test'],
    ['timeline', '分享到朋友圈', 'Windows NT 10.0 MicroMessenger/test'],
  ])('opens the selected %s guidance from the song link in Windows WeChat even when card setup fails', (target, menuItem, agent) => {
    const { fields } = openSong('song-' + target)
    const entry = fields.url + '#share-' + target
    const inside = openSong('song-' + target, true, agent)
    expect(new URL(entry).pathname).toBe(new URL(fields.url).pathname)
    inside.location.href = entry
    Object.defineProperty(document.getElementById('artist-audio'), 'pause', { value: vi.fn() })
    const history = { state: null, replaceState: vi.fn() }
    runInNewContext(player, { ...inside.globals, history, CustomEvent })

    expect(history.replaceState).toHaveBeenCalledExactlyOnceWith(null, '', new URL(fields.url).pathname)
    expect(document.getElementById('share-sheet')?.hasAttribute('open')).toBe(true)
    expect(button(target).getAttribute('aria-pressed')).toBe('true')
    const guide = document.getElementById('desktop-wechat-guide')!
    expect(guide.hidden).toBe(false)
    expect(document.activeElement).toBe(guide)
    expect(document.getElementById('desktop-wechat-menu-item')?.textContent).toBe('选「' + menuItem + '」')
    expect(document.getElementById('desktop-wechat-confirm')?.textContent).toBe(target === 'friend' ? '选好友或群聊' : '确认发表')
    expect(document.getElementById('wechat-menu-guide')?.hidden).toBe(true)
    expect(document.getElementById('wechat-feedback')?.textContent).toBe('')
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:url"]')?.content).toBe(fields.url)
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:title"]')?.content).toBe(fields.timelineTitle)
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:image"]')?.content).toBe(fields.richImage)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    sdk.onerror?.call(sdk, new Event('error'))
    expect(inside.fetch).toHaveBeenCalledWith('/api/wechat/jssdk-error?reason=SDK_LOAD&stage=SDK_LOAD&detail=NETWORK', expect.anything())
    expect(document.getElementById('wechat-feedback')?.textContent).toBe('')
    expect(inside.assign).not.toHaveBeenCalled()
    expect(inside.navigator.share).not.toHaveBeenCalled()

    button('close-share').click()
    button('open-share').click()
    expect(guide.hidden).toBe(true)
    expect(button('friend').getAttribute('aria-pressed')).toBe('false')
    expect(button('timeline').getAttribute('aria-pressed')).toBe('false')
  })

  it.each([
    ['friend', '发送给朋友', 'iPhone Mobile MicroMessenger/test', false, false],
    ['timeline', '分享到朋友圈', 'Android Mobile MicroMessenger/test', false, false],
    ['friend', '发送给朋友', 'Macintosh MicroMessenger/test', true, false],
    ['timeline', 'Share to Moments', 'iPhone Mobile MicroMessenger/test', false, true],
  ] as const)('guides %s from a mobile WeChat handoff on %s', (target, menuItem, agent, ipadDesktop, english) => {
    const inside = openSong('mobile-guide', true, agent, true, english, { ipadDesktop })
    inside.location.hash = '#share-' + target
    Object.defineProperty(document.getElementById('artist-audio'), 'pause', { value: vi.fn() })
    const history = { state: null, replaceState: vi.fn() }
    runInNewContext(player, { ...inside.globals, history, CustomEvent })
    const sheet = document.getElementById('share-sheet')!
    const menu = document.getElementById('wechat-menu-guide')!
    const body = document.querySelector<HTMLElement>('.sheet-body')!
    expect(sheet.classList.contains('wechat-menu-guiding')).toBe(true)
    expect(sheet.getAttribute('aria-labelledby')).toBe('wechat-menu-heading')
    expect(body.hidden).toBe(true)
    expect(menu.hidden).toBe(false)
    expect(document.getElementById('desktop-wechat-guide')?.hidden).toBe(true)
    expect(document.getElementById('wechat-menu-destination')?.textContent).toContain(menuItem)
    expect(document.activeElement).toBe(button('close-wechat-menu'))
    const tab = new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true })
    sheet.dispatchEvent(tab)
    expect(tab.defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(button('close-wechat-menu'))
    expect(document.getElementById('wechat-menu-feedback')?.textContent).toContain(english ? 'Preparing' : '正在准备')

    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    sdk.onerror?.call(sdk, new Event('error'))
    expect(document.getElementById('wechat-menu-feedback')?.textContent).toContain(english ? 'could not be prepared' : '暂时无法准备')
    expect(inside.assign).not.toHaveBeenCalled()
    expect(inside.navigator.share).not.toHaveBeenCalled()

    button('close-wechat-menu').click()
    expect(sheet.hasAttribute('open')).toBe(false)
    expect(sheet.classList.contains('wechat-menu-guiding')).toBe(false)
    expect(menu.hidden).toBe(true)
    expect(body.hidden).toBe(false)
    expect(document.activeElement).toBe(button('open-share'))
    button('open-share').click()
    expect(sheet.hasAttribute('open')).toBe(true)
    expect(menu.hidden).toBe(false)
    expect(body.hidden).toBe(true)
    expect(document.getElementById('wechat-menu-destination')?.textContent).toContain(english ? 'Share to Moments' : '分享到朋友圈')
    expect(document.activeElement).toBe(button('close-wechat-menu'))
    menu.click()
    expect(sheet.hasAttribute('open')).toBe(false)
    expect(document.activeElement).toBe(button('open-share'))
    button('open-share').click()
    sheet.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    expect(sheet.hasAttribute('open')).toBe(false)
    expect(sheet.classList.contains('wechat-menu-guiding')).toBe(false)
  })

  it('records a started listen once across preloading, seeking and resuming, then counts a replay after the end', () => {
    const { fetch, api } = openSong('song-a')
    const audio = document.querySelector('audio')!
    const fire = (name: string) => audio.dispatchEvent(new Event(name))
    for (const name of ['loadedmetadata', 'canplay', 'progress', 'play']) fire(name)
    expect(fetch).not.toHaveBeenCalled()
    for (const name of ['playing', 'waiting', 'playing', 'pause', 'play', 'playing', 'seeking', 'seeked', 'playing']) fire(name)
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(fetch.mock.calls[0][0].href).toBe(api + '/play')
    expect(fetch.mock.calls[0][1]).toMatchObject({ method: 'POST', mode: 'same-origin', credentials: 'omit', keepalive: true })
    fire('ended')
    fire('playing')
    expect(fetch).toHaveBeenCalledTimes(2)
  })

  it('signs the current URL and supplies separate friend and timeline cards for each song', async () => {
    for (const id of ['song-a', 'song-b']) {
      const { fields, location, wx, fetch, config, navigator, assign } = openSong(id, true)
      const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
      await sdk.onload?.call(sdk, new Event('load'))
      expect(fetch).toHaveBeenCalledWith('/api/wechat/jssdk-config?url=' + encodeURIComponent(location.href.split('#')[0]))
      expect(wx.config).toHaveBeenCalledWith({ ...config, debug: false, jsApiList: ['updateAppMessageShareData', 'updateTimelineShareData'] })
      wx.ready.mock.calls[0][0]()
      expect(document.title).toBe(fields.timelineTitle)
      expect(document.querySelector<HTMLMetaElement>('meta[property="og:site_name"]')?.content).toBe(fields.siteName)
      expect(document.querySelector<HTMLMetaElement>('meta[property="og:title"]')?.content).toBe(fields.timelineTitle)
      expect(document.querySelector('h1')?.textContent).toBe(fields.title)
      expect(document.querySelector('.wordmark img')?.getAttribute('src')).toBe('/brand/logo-symbol.svg')
      const common = { link: fields.url, imgUrl: fields.thumbnail }
      const friend = wx.updateAppMessageShareData.mock.calls[0][0]
      const timeline = wx.updateTimelineShareData.mock.calls[0][0]
      expect(friend).toMatchObject({ ...common, title: fields.title + ' · ' + fields.creator, desc: description })
      expect(timeline).toMatchObject({ ...common, title: fields.timelineTitle })
      expect(timeline).not.toHaveProperty('desc')
      expect(button('friend').textContent).toContain('右上角菜单发送')
      clickDestination('friend')
      expect(document.getElementById('desktop-wechat-menu-item')?.textContent).toBe('选「发送给朋友」')
      expect(document.getElementById('timeline-menu-hint')?.hidden).toBe(false)
      clickDestination('timeline')
      expect(document.getElementById('desktop-wechat-menu-item')?.textContent).toBe('选「分享到朋友圈」')
      expect(navigator.share).not.toHaveBeenCalled()
      expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
      expect(assign).not.toHaveBeenCalled()
      expect(button('timeline').getAttribute('aria-pressed')).toBe('true')
      expect(button('friend').getAttribute('aria-pressed')).toBe('false')
      expect((document.getElementById('more-share') as HTMLDetailsElement).open).toBe(false)
      const feedback = document.getElementById('wechat-feedback')
      expect(feedback?.textContent).toContain('正在准备歌曲卡片')
      friend.success()
      expect(feedback?.textContent).toContain('正在准备歌曲卡片')
      timeline.success()
      expect(feedback?.textContent).toBe('')
      wx.error.mock.calls[0][0]({ errMsg: 'config:invalid signature' })
      timeline.fail({ errMsg: 'updateTimelineShareData:permission denied' })
      expect(fetch.mock.calls.slice(1).map(([url]) => url)).toEqual([
        '/api/wechat/jssdk-error?reason=INVALID_SIGNATURE&stage=SDK_CONFIG&detail=INVALID_SIGNATURE',
        '/api/wechat/jssdk-error?reason=PERMISSION_DENIED&stage=SHARE_DATA&detail=PERMISSION_DENIED',
      ])
    }
  })

  it('uses the WeChat title and link when an English preview is opened in WeChat', async () => {
    const { fields, location, wx, fetch } = openSong('song-a', true, 'WebTest', true, true)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    await sdk.onload?.call(sdk, new Event('load'))
    expect(fetch).toHaveBeenCalledWith('/api/wechat/jssdk-config?url=' + encodeURIComponent(location.href.split('#')[0]))
    wx.ready.mock.calls[0][0]()
    expect(wx.updateAppMessageShareData).toHaveBeenCalledWith(expect.objectContaining({
      title: fields.shareTitle, link: fields.url, imgUrl: fields.thumbnail, desc: description,
    }))
    expect(wx.updateTimelineShareData).toHaveBeenCalledWith(expect.objectContaining({
      title: fields.timelineTitle, link: fields.url, imgUrl: fields.thumbnail,
    }))
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:url"]')?.content).toBe(fields.shareUrl)
  })

  it('reports a card acknowledgment timeout and accepts its later success', async () => {
    const { fetch, globals, wx } = openSong('song-timeout', true)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    await sdk.onload?.call(sdk, new Event('load'))
    wx.ready.mock.calls[0][0]()
    clickDestination('timeline')
    const feedback = document.getElementById('wechat-feedback')!
    wx.updateAppMessageShareData.mock.calls[0][0].success()
    expect(feedback.textContent).toContain('正在准备歌曲卡片')
    const [deadline, ms] = globals.setTimeout.mock.calls.at(-1)!
    expect(ms).toBe(12000)
    deadline()
    expect(feedback.textContent).toContain('歌曲卡片暂时无法准备')
    expect(fetch).toHaveBeenCalledWith('/api/wechat/jssdk-error?reason=CONFIG_FAILED&stage=SHARE_DATA&detail=TIMEOUT', expect.anything())
    wx.updateTimelineShareData.mock.calls[0][0].success()
    expect(feedback.textContent).toBe('')
  })

  it('disposes a WeChat card without accepting callbacks from the previous song', async () => {
    const { fields, globals, wx, fetch } = openSong('song-cleanup')
    const update = vi.fn()
    const bridge = (globals.window as unknown as Window).cheerfulWechatCard!
    const cleanup = bridge.prepare({ link: fields.url, imgUrl: fields.thumbnail,
      friendTitle: fields.title, timelineTitle: fields.timelineTitle, description }, update)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    await sdk.onload?.call(sdk, new Event('load'))
    wx.ready.mock.calls[0][0]()
    cleanup()
    expect(sdk.isConnected).toBe(false)
    expect(globals.clearTimeout).toHaveBeenCalledWith(1)
    wx.updateAppMessageShareData.mock.calls[0][0].success()
    wx.updateTimelineShareData.mock.calls[0][0].success()
    globals.setTimeout.mock.calls[0][0]()
    expect(update).not.toHaveBeenCalled()
    expect(fetch).toHaveBeenCalledTimes(1)
  })

  it('offers system sharing and copying outside WeChat, with a manual fallback', async () => {
    const { fields, navigator } = openSong('song-c')
    document.getElementById('share-sheet')!.setAttribute('open', '')
    expect(document.querySelector('script[src*="jweixin"]')).toBeNull()
    expect(document.getElementById('wechat-actions')?.hidden).toBe(false)
    expect(button('copy').closest('details')?.open).toBe(false)
    button('wechat').click()
    expect(document.getElementById('channel-instruction')?.textContent).toContain('微信扫描二维码')
    expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
    expect(navigator.share).not.toHaveBeenCalled()
    button('copy').closest('details')!.open = true
    button('system-share').click()
    expect(navigator.share).toHaveBeenCalledWith({ title: fields.timelineTitle, url: fields.url, text: description })
    button('copy').click()
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith(fields.url)
    navigator.clipboard.writeText.mockRejectedValueOnce(new Error('clipboard unavailable'))
    button('copy').click()
    await vi.waitFor(() => expect(document.getElementById('manual')?.hidden).toBe(false))
    expect((document.getElementById('manual') as HTMLInputElement).value).toBe(fields.url)
  })

  it('copies the English preview address and retains a selected fallback if the clipboard is denied', async () => {
    const { fields, navigator } = openSong('song-c', false, 'WebTest', true, true)
    document.getElementById('share-sheet')!.setAttribute('open', '')
    navigator.clipboard.writeText.mockRejectedValueOnce(new Error('clipboard unavailable'))
    button('copy').click()
    const manual = document.getElementById('manual') as HTMLInputElement
    await vi.waitFor(() => expect(document.getElementById('status')?.textContent).toBe('Select and copy the link manually.'))
    expect(manual.hidden).toBe(false)
    expect(manual.value).toBe(fields.shareUrl)
    expect(manual.selectionEnd! - manual.selectionStart!).toBe(manual.value.length)
    button('copy').click()
    await vi.waitFor(() => expect(document.getElementById('status')?.textContent).toBe('Link copied.'))
    expect(navigator.clipboard.writeText).toHaveBeenLastCalledWith(fields.shareUrl)
    expect(manual.hidden).toBe(true)
  })

  it('copies and shares the localized short song link from an X card preview', () => {
    const id = 'X'.repeat(43)
    const { fields, navigator } = openSong(id, false, 'WebTest', true, true, { shortCode: id.slice(0, 22), xCard: true })
    document.getElementById('share-sheet')!.setAttribute('open', '')
    button('system-share').click()
    expect(navigator.share).toHaveBeenCalledWith({ title: fields.shareTitle, url: fields.shareUrl, text: fields.description })
    button('copy').click()
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith(fields.shareUrl)
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:url"]')?.content).toBe(fields.shareUrl + '&card=x')
  })

  it('prepares a WeChat card pointing to the short page and full-song cover', async () => {
    const id = 'X'.repeat(43)
    const { fields, location, wx, fetch } = openSong(id, true, 'WebTest', true, true, { shortCode: id.slice(0, 22) })
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    await sdk.onload?.call(sdk, new Event('load'))
    expect(fetch).toHaveBeenCalledWith('/api/wechat/jssdk-config?url=' + encodeURIComponent(location.href.split('#')[0]))
    wx.ready.mock.calls[0][0]()
    expect(wx.updateAppMessageShareData).toHaveBeenCalledWith(expect.objectContaining({
      link: fields.url, imgUrl: fields.thumbnail,
    }))
  })

  it('loads interactions by the complete song ID from a short page', () => {
    const id = 'X'.repeat(43)
    const { globals } = openSong(id, false, 'WebTest', true, true, { shortCode: id.slice(0, 22) })
    const audio = document.getElementById('audio')!
    audio.setAttribute('src', '/api/songs/' + id + '/audio')
    const fetch = vi.fn(() => new Promise(() => {}))
    runInNewContext(community, { ...globals, fetch })
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/songs/' + id + '/community?sort=hot&page=0', { cache: 'no-store' })
  })
})
