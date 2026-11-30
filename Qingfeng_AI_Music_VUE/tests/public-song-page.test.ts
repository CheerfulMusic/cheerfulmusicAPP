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
const description = '我在 Cheerful Music 创作了一首歌曲，邀请你来听听'

function openSong(id: string, inWechat = false, agent = 'WebTest', canShare = true, englishShare = false,
  { shortCode, xCard = false }: { shortCode?: string; xCard?: boolean } = {}) {
  const site = 'https://cheerfulmusic.com'
  const url = site + (shortCode ? '/s/' + shortCode : '/song/' + id)
  const api = site + '/api/songs/' + id
  const fields: Record<string, string> = {
    title: '歌曲 ' + id, creator: '青风', url, image: api + '/cover',
    siteName: '青风音乐 Cheerful Music', timelineTitle: '青风音乐 Cheerful Music｜歌曲 ' + id + ' · 青风',
    lyricLines: '<p>第一句</p>', duration: '', durationLabel: '–:––', artistId: '',
    thumbnail: api + '/thumbnail.png', audio: api + '/audio',
    wechatUrl: url, wechatDescription: description,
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
  runInNewContext(script, globals)
  return { fields, api, navigator, location, assign, config, fetch, wx, globals }
}

const button = (id: string) => document.getElementById(id) as HTMLButtonElement

describe('public song listener page', () => {
  function clickDestination(id: string) {
    document.getElementById('share-sheet')!.setAttribute('open', '')
    const target = button(id)
    target.onclick!.call(target, { isTrusted: true } as PointerEvent)
  }

  it.each([
    'Mozilla/5.0 (Macintosh; Intel Mac OS X)',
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

  it.each(['friend', 'timeline'])('opens Windows WeChat for %s and offers a separate address copy action', async target => {
    const { fields, navigator, assign } = openSong('song-w2', false, 'Windows NT 10.0', false)
    navigator.clipboard.writeText.mockRejectedValueOnce(new Error('denied'))
    clickDestination(target)
    expect(assign).toHaveBeenCalledExactlyOnceWith('weixin://')
    expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
    expect(button(target).textContent).toContain('发网页卡片')
    const input = document.querySelector<HTMLTextAreaElement>('.destination-guide textarea')!
    expect(input.hidden).toBe(true)
    const copy = button('copy-draft')
    expect(copy.textContent).toBe('复制到电脑微信打开')
    copy.click()
    expect(navigator.clipboard.writeText).toHaveBeenCalledExactlyOnceWith(fields.url + '#share-' + target)
    await vi.waitFor(() => expect(document.activeElement).toBe(input))
    expect(input.value).toBe(fields.url + '#share-' + target)
    expect(input.selectionEnd - input.selectionStart).toBe(input.value.length)
    expect(input.closest('[hidden]')).toBeNull()
    expect(document.querySelector<HTMLAnchorElement>('.destination-guide a[href="weixin://"]')?.closest('[hidden]')).toBeNull()
    expect(document.getElementById('channel-instruction')?.textContent).toContain('文件传输助手')
    expect(navigator.share).not.toHaveBeenCalled()
  })

  it('keeps the song address available when opening Windows WeChat is blocked', async () => {
    const { fields, navigator, assign } = openSong('song-blocked', false, 'Windows NT 10.0')
    assign.mockImplementationOnce(() => { throw new DOMException('blocked', 'SecurityError') })
    clickDestination('timeline')
    const draft = fields.url + '#share-timeline'
    expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(document.getElementById('handoff-status')?.textContent).toContain('浏览器未能打开微信'))
    expect(document.querySelector<HTMLTextAreaElement>('.destination-guide textarea')?.value).toBe(draft)
    button('copy-draft').click()
    expect(navigator.clipboard.writeText).toHaveBeenCalledExactlyOnceWith(draft)
    await vi.waitFor(() => expect(document.getElementById('handoff-status')?.textContent).toContain('地址已复制'))
    expect(document.querySelector<HTMLTextAreaElement>('.destination-guide textarea')?.hidden).toBe(true)
    expect(navigator.share).not.toHaveBeenCalled()
  })

  it('ignores stale clipboard feedback when the listener changes destinations', async () => {
    const { fields, navigator, assign } = openSong('song-race', false, 'Windows NT 10.0')
    let deny!: (reason: Error) => void
    navigator.clipboard.writeText.mockImplementationOnce(() => new Promise<void>((_, reject) => { deny = reject }))
    clickDestination('friend')
    button('copy-draft').click()
    clickDestination('timeline')
    const input = document.querySelector<HTMLTextAreaElement>('.destination-guide textarea')!
    expect(input.value).toBe(fields.url + '#share-timeline')
    deny(new Error('old request'))
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(document.activeElement).not.toBe(input)
    expect(button('timeline').getAttribute('aria-pressed')).toBe('true')
    expect(assign).toHaveBeenCalledTimes(2)
  })

  it.each([
    ['friend', '转发…', 'WindowsWechat/test'],
    ['timeline', '分享到朋友圈', 'Windows NT 10.0 MicroMessenger/test'],
  ])('opens the selected %s guidance from the song link in Windows WeChat even when card setup fails', (target, menuItem, agent) => {
    const { fields, navigator } = openSong('song-' + target, false, 'Windows NT 10.0')
    clickDestination(target)
    button('copy-draft').click()
    const [entry] = navigator.clipboard.writeText.mock.calls[0]
    const inside = openSong('song-' + target, true, agent)
    expect(new URL(entry).pathname).toBe(new URL(fields.url).pathname)
    inside.location.href = entry
    Object.defineProperty(document.getElementById('artist-audio'), 'pause', { value: vi.fn() })
    const history = { state: null, replaceState: vi.fn() }
    runInNewContext(player, { ...inside.globals, history, CustomEvent })

    expect(history.replaceState).toHaveBeenCalledExactlyOnceWith(null, '', new URL(fields.url).pathname)
    expect(document.getElementById('share-sheet')?.hasAttribute('open')).toBe(true)
    expect(button(target).getAttribute('aria-pressed')).toBe('true')
    expect(document.getElementById('channel-instruction')?.textContent).toBe('在微信浏览器的「…」菜单选择「' + menuItem + '」，即可发送网页卡片。')
    expect(document.getElementById('wechat-feedback')?.textContent).toBe('')
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:url"]')?.content).toBe(fields.url)
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:title"]')?.content).toBe(fields.timelineTitle)
    expect(document.querySelector<HTMLMetaElement>('meta[property="og:image"]')?.content).toBe(fields.richImage)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    sdk.onerror?.call(sdk, new Event('error'))
    expect(inside.fetch).toHaveBeenCalledWith('/api/wechat/jssdk-error?reason=SDK_LOAD', expect.anything())
    expect(document.getElementById('wechat-feedback')?.textContent).toBe('')
    expect(inside.assign).not.toHaveBeenCalled()
    expect(inside.navigator.share).not.toHaveBeenCalled()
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
      expect(document.getElementById('channel-instruction')?.textContent).toContain('发送给朋友')
      expect(document.getElementById('timeline-menu-hint')?.hidden).toBe(false)
      clickDestination('timeline')
      expect(document.getElementById('channel-instruction')?.textContent).toContain('分享到朋友圈')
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
        '/api/wechat/jssdk-error?reason=INVALID_SIGNATURE', '/api/wechat/jssdk-error?reason=PERMISSION_DENIED',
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

  it('reports configuration failure when a WeChat card acknowledgment times out', async () => {
    const { fetch, globals, wx } = openSong('song-timeout', true)
    const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
    await sdk.onload?.call(sdk, new Event('load'))
    wx.ready.mock.calls[0][0]()
    clickDestination('timeline')
    const feedback = document.getElementById('wechat-feedback')!
    wx.updateAppMessageShareData.mock.calls[0][0].success()
    expect(feedback.textContent).toContain('正在准备歌曲卡片')
    const [deadline, ms] = globals.setTimeout.mock.calls[0]
    expect(ms).toBe(12000)
    deadline()
    expect(feedback.textContent).toContain('歌曲卡片暂时无法准备')
    expect(fetch).toHaveBeenCalledWith('/api/wechat/jssdk-error?reason=CONFIG_FAILED', expect.anything())
    wx.updateTimelineShareData.mock.calls[0][0].success()
    expect(feedback.textContent).toContain('歌曲卡片暂时无法准备')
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
    button('timeline').click()
    expect(document.getElementById('channel-instruction')?.textContent).toContain('微信扫一扫')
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
