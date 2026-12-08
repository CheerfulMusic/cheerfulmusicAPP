// @vitest-environment happy-dom
// @vitest-environment-options {"url": "https://cheerfulmusic.com/"}
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import DiscoverSongPage from '../src/modules/artist/pages/DiscoverSongPage.vue'
import type { DiscoverSongDetail } from '../src/modules/artist/api/discover-song'
import { setLocale } from '../src/shared/i18n'

const mocks = vi.hoisted(() => ({ detail: vi.fn(), like: vi.fn(), comment: vi.fn(), description: vi.fn(), login: vi.fn(), qr: vi.fn() }))
vi.mock('../src/modules/artist/api/discover-song', async original => ({
  ...await original<typeof import('../src/modules/artist/api/discover-song')>(),
  getDiscoverSong: mocks.detail, setDiscoverLike: mocks.like, postDiscoverComment: mocks.comment,
  setDiscoverDescription: mocks.description,
}))
vi.mock('../src/shared/identity/login-dialog', () => ({ showLoginDialog: mocks.login }))
vi.mock('../src/modules/works/model/song-poster', () => ({ wechatShareQr: mocks.qr }))
vi.mock('../src/shared/player/store', () => ({
  usePlayer: () => ({ current: null, playing: false, starting: false, time: 0, duration: 0, tracks: [], selectIfEmpty: vi.fn() }),
}))

const song = { id: '21282ee4-0645-4a38-aa08-3ba3b79be197', version: 2, title: '晚风车站', hasCover: false }
function detail(signedIn = true): DiscoverSongDetail {
  return {
    release: { song, artistId: 'artist-1', stageName: '青风音乐', genre: 'folk', publishedAt: '2026-11-24T01:00:00Z' },
    durationSeconds: 223, lyrics: '第一行\n第二行\n第三行\n第四行', description: '一首木吉他民谣。', signedIn, canEditDescription: false,
    likes: { count: 6, liked: false }, commentCount: 0, comments: { items: [], nextCursor: null },
  }
}

let wrapper: VueWrapper | undefined
async function open(release = song) {
  const idle = { template: '<div />' }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/', component: idle }, { path: '/discover', component: idle },
    { path: '/discover/songs/:id/:version', name: 'discover-song', component: DiscoverSongPage },
    { path: '/artist/:id', name: 'artist-home', component: idle },
  ] })
  await router.push(`/discover/songs/${release.id}/${release.version}`)
  wrapper = mount(DiscoverSongPage, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

beforeEach(() => { vi.resetAllMocks(); setLocale('zh-CN'); mocks.detail.mockResolvedValue(detail()) })
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  delete window.cheerfulWechatCard
  window.history.replaceState({}, '', '/')
})

describe('Discover song detail', () => {
  const url = 'https://cheerfulmusic.com/discover/songs/' + song.id + '/' + song.version

  it.each([202, 0])('hides the public play count %i without leaving empty song metadata', async plays => {
    const response = detail(false)
    mocks.detail.mockResolvedValue({
      ...response, durationSeconds: null, release: { ...response.release, genre: undefined, plays },
    })
    const view = await open()
    expect(view.find('.song-detail-meta').exists()).toBe(false)
  })

  it('keeps the published song description visible while a replacement is under review', async () => {
    const original = detail().description
    mocks.detail.mockResolvedValue({ ...detail(), canEditDescription: true })
    mocks.description.mockResolvedValue({ text: original, review: { kind: 'SONG_DESCRIPTION', status: 'PENDING' } })
    const view = await open()
    await view.get('.song-detail-about .song-detail-text-action').trigger('click')
    await view.get('.song-detail-description-form textarea').setValue('待审核的歌曲简介')
    await view.get('.song-detail-description-form').trigger('submit')
    await flushPromises()

    expect(mocks.description).toHaveBeenCalledWith(song, '待审核的歌曲简介')
    expect(view.get('.song-detail-about .song-detail-words').text()).toBe(original)
    expect(view.get('.song-detail-about [role="status"]').text()).toContain('新内容正在审核')
    expect(view.get('.song-detail-about').text()).not.toContain('待审核的歌曲简介')
  })

  it('shows genre and duration even when the detail response includes a play count', async () => {
    const response = detail()
    mocks.detail.mockResolvedValue({ ...response, release: { ...response.release, plays: 202 } })
    const view = await open()
    expect(view.findAll('.song-detail-meta dt').map(label => label.text())).toEqual(['曲风', '时长'])
  })

  it.each(['zh-CN', 'en'] as const)('shares the published song from the desktop dialog in %s', async language => {
    setLocale(language)
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { userAgent: 'Windows NT 10.0', clipboard: { writeText } })
    const title = '晚风车站 & Day'
    const response = detail(false)
    mocks.detail.mockResolvedValue({ ...response, release: { ...response.release, song: { ...song, title } } })
    mocks.qr.mockResolvedValue('data:image/png;base64,dGVzdA==')
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    expect(panel.open).toBe(true)
    expect(panel.textContent).toContain('晚风车站')
    const buttons = panel.querySelectorAll<HTMLButtonElement>('.share-destinations button')
    expect(buttons).toHaveLength(1)
    expect(buttons[0].textContent).toContain(language === 'en' ? 'WeChat' : '微信')
    const sharedUrl = language === 'en' ? url.replace('/discover/', '/en/discover/') : url
    const links = [...panel.querySelectorAll<HTMLAnchorElement>('.share-destinations a')]
    expect(links.map(link => link.textContent?.trim())).toEqual(language === 'en'
      ? ['WhatsApp', 'Facebook', 'Telegram', 'X'] : ['WhatsApp', '脸书', '电报', 'X'])
    expect(links.every(link => link.target === '_blank' && link.rel.includes('noopener'))).toBe(true)
    expect(links.map(link => {
      const target = new URL(link.href)
      return [target.origin + target.pathname, Object.fromEntries(target.searchParams)]
    })).toEqual([
      ['https://wa.me/', { text: sharedUrl }],
      ['https://www.facebook.com/sharer/sharer.php', { u: sharedUrl }],
      ['https://t.me/share/url', { url: sharedUrl, text: title + ' · 青风音乐' }],
      ['https://twitter.com/intent/tweet', { url: sharedUrl, text: title + ' · 青风音乐' }],
    ])
    const instagram = panel.querySelector<HTMLAnchorElement>('.discover-share-link a')!
    expect(instagram.href).toBe('https://www.instagram.com/direct/new/')
    expect(instagram.target).toBe('_blank')
    expect(instagram.textContent?.trim()).toBe(language === 'en' ? 'Copy link and open Instagram Direct' : '复制链接并打开 IG 私信')
    instagram.addEventListener('click', event => {
      expect(event.defaultPrevented).toBe(false)
      event.preventDefault()
    }, { once: true })
    instagram.click()
    expect(writeText).toHaveBeenCalledExactlyOnceWith(sharedUrl)
    await flushPromises()
    buttons[0].click()
    await flushPromises()
    expect(mocks.qr).toHaveBeenCalledExactlyOnceWith(sharedUrl, undefined)
    expect(panel.querySelector('[role="status"]')?.textContent).toContain(language === 'en'
      ? 'Send to Chat or Share to Moments' : '「发送给朋友」或「分享到朋友圈」')
    expect(panel.querySelector('[role="status"] img')?.getAttribute('src')).toBe('data:image/png;base64,dGVzdA==')
    expect(mocks.login).not.toHaveBeenCalled()
  })

  it.each([
    ['iPhone Mobile Safari', '_blank', ['微信']],
    ['iPhone Mobile MicroMessenger', null, ['微信']],
    ['Android Mobile MicroMessenger', null, ['微信']],
  ] as const)('offers HTTPS links and the appropriate WeChat actions on %s', async (agent, target, wechatActions) => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(agent)
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const destinations = document.querySelector('.discover-share-dialog .share-destinations')!
    expect([...destinations.querySelectorAll('button')].map(button => button.textContent?.trim())).toEqual(wechatActions)
    const links = [...destinations.querySelectorAll<HTMLAnchorElement>('a')]
    expect(links.map(link => link.textContent?.trim())).toEqual(['WhatsApp', '脸书', '电报', 'X'])
    expect(links.map(link => {
      const href = new URL(link.href)
      return [link.getAttribute('target'), href.protocol, href.searchParams.get('url') ?? href.searchParams.get('u') ?? href.searchParams.get('text')]
    })).toEqual(Array.from({ length: 4 }, () => [target, 'https:', url]))
    expect(document.querySelector('.discover-share-link button')?.textContent).toBe('复制本曲链接')
    expect(document.querySelectorAll('.discover-share-link a')).toHaveLength(1)
  })

  it.each([true, false])('opens iOS system sharing from WeChat or copies the song link when unavailable (%s)', async available => {
    const share = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', {
      userAgent: 'iPhone Mobile Safari', clipboard: { writeText }, ...(available ? { share } : {}),
    })
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    panel.querySelector<HTMLButtonElement>('.share-destinations button')!.click()
    await flushPromises()
    if (available) {
      expect(share).toHaveBeenCalledExactlyOnceWith({ title: '晚风车站 · 青风音乐', text: '一首木吉他民谣。', url })
      expect(writeText).not.toHaveBeenCalled()
    } else {
      expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
      expect(panel.querySelector('.discover-share-link [role="status"]')?.textContent).toBe('复制成功')
    }
    expect(mocks.qr).not.toHaveBeenCalled()
  })

  it.each(['iPhone Mobile Safari', 'iPhone Mobile MicroMessenger', 'Android Mobile MicroMessenger'])(
    'copies the canonical song link before opening Instagram Direct on %s', async agent => {
      let finishCopy!: () => void
      const writeText = vi.fn(() => new Promise<void>(resolve => { finishCopy = resolve }))
      vi.stubGlobal('navigator', { userAgent: agent, clipboard: { writeText } })
      const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {})
      const view = await open()
      await view.get('[aria-haspopup="dialog"]').trigger('click')
      const instagram = document.querySelector<HTMLAnchorElement>('.discover-share-link a')!
      expect(instagram.href).toBe('https://www.instagram.com/direct/new/')
      expect(instagram.textContent).toBe('复制链接并打开 IG 私信')
      const click = new MouseEvent('click', { bubbles: true, cancelable: true })
      expect(instagram.dispatchEvent(click)).toBe(false)
      expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
      expect(assign).not.toHaveBeenCalled()
      finishCopy()
      await flushPromises()
      expect(assign).toHaveBeenCalledExactlyOnceWith(instagram.href)
    },
  )

  it('keeps the song link selected and offers Instagram Direct when mobile copying fails', async () => {
    vi.stubGlobal('navigator', {
      userAgent: 'iPhone Mobile MicroMessenger',
      clipboard: { writeText: vi.fn().mockRejectedValue(new Error('Clipboard denied')) },
    })
    const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {})
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    panel.querySelector<HTMLAnchorElement>('.discover-share-link a')!.click()
    await flushPromises()
    const input = panel.querySelector<HTMLInputElement>('.discover-share-link input')!
    expect(document.activeElement).toBe(input)
    expect(input.selectionEnd! - input.selectionStart!).toBe(url.length)
    expect(assign).not.toHaveBeenCalled()
    const fallback = panel.querySelector<HTMLAnchorElement>('.discover-share-link a:last-child')!
    expect(fallback.textContent).toBe('打开 IG 私信')
    expect(fallback.href).toBe('https://www.instagram.com/direct/new/')
  })

  it('prepares the public card and opens the chosen guide when reached from a WeChat QR code', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('iPhone Mobile MicroMessenger')
    const releasedSong = { ...song, id: '00000000-0000-4000-8000-000000000001', hasCover: true, coverVersion: 'stamp' }
    const resolvedUrl = url.replace(song.id, releasedSong.id)
    const entryUrl = resolvedUrl + '?from=timeline'
    window.history.replaceState({}, '', entryUrl + '#share-timeline')
    const cleanup = vi.fn()
    const prepare = vi.fn<NonNullable<Window['cheerfulWechatCard']>['prepare']>((_card, update) => {
      update('ready')
      return cleanup
    })
    window.cheerfulWechatCard = { entryUrl, prepare }
    const response = detail(false)
    mocks.detail.mockResolvedValue({ ...response, release: { ...response.release, song: releasedSong } })
    const view = await open(releasedSong)
    expect(prepare).toHaveBeenCalledOnce()
    expect(prepare.mock.calls[0][0]).toMatchObject({
      link: resolvedUrl, friendTitle: '晚风车站 · 青风音乐',
      timelineTitle: '青风音乐 Cheerful Music｜晚风车站 · 青风音乐',
      imgUrl: `https://cheerfulmusic.com/api/public/discover/songs/${releasedSong.id}/${releasedSong.version}/thumbnail.png?v=stamp`,
      description: '一首木吉他民谣。',
    })
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    expect(panel.open).toBe(true)
    expect(panel.classList.contains('wechat-menu-guiding')).toBe(true)
    expect(panel.querySelector('.wechat-menu-step')?.textContent).toBe('② 选择「分享到朋友圈」')
    expect(panel.querySelector('.share-destinations')).toBeNull()
    expect(mocks.qr).not.toHaveBeenCalled()
    view.unmount()
    wrapper = undefined
    expect(cleanup).toHaveBeenCalledOnce()
  })

  it.each([
    ['iPhone Mobile MicroMessenger', 'zh-CN', '② 选择「发送给朋友」或「分享到朋友圈」'],
    ['Android Mobile MicroMessenger', 'zh-CN', '② 选择「发送给朋友」或「分享到朋友圈」'],
    ['iPhone Mobile MicroMessenger', 'en', '② Choose “Send to Chat” or “Share to Moments”'],
  ] as const)('guides both WeChat destinations on %s in %s and restores the song on dismiss', async (agent, language, menuStep) => {
    setLocale(language)
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(agent)
    const entryUrl = language === 'en' ? url.replace('/discover/', '/en/discover/') : url
    window.history.replaceState({}, '', entryUrl)
    let update!: (state: 'loading' | 'ready' | 'failed') => void
    window.cheerfulWechatCard = { entryUrl, prepare: (_card, feedback) => { update = feedback; return vi.fn() } }
    const view = await open()
    const trigger = view.get('[aria-haspopup="dialog"]')
    await trigger.trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    const choose = () => panel.querySelector<HTMLButtonElement>('.share-destinations button')!.click()
    choose()
    await flushPromises()
    expect(panel.classList.contains('wechat-menu-guiding')).toBe(true)
    expect(panel.getAttribute('aria-labelledby')).toBe('discover-wechat-menu-title')
    expect(panel.querySelector('.wechat-menu-step')?.textContent).toBe(menuStep)
    expect(panel.querySelector('.share-destinations')).toBeNull()
    expect(document.activeElement).toBe(panel.querySelector('.wechat-menu-close'))
    expect(panel.querySelector('[role="status"]')?.textContent).toContain(language === 'en' ? 'Preparing' : '正在准备')
    update('ready')
    await flushPromises()
    expect(panel.querySelector('[role="status"]')?.textContent?.trim()).toBe('')
    update('failed')
    await flushPromises()
    expect(panel.querySelector('[role="status"]')?.textContent).toContain(language === 'en' ? 'could not be prepared' : '暂时无法准备')
    expect(mocks.qr).not.toHaveBeenCalled()
    panel.querySelector<HTMLButtonElement>('.wechat-menu-close')!.click()
    await flushPromises()
    expect(panel.open).toBe(false)
    expect(document.activeElement).toBe(trigger.element)
    await trigger.trigger('click')
    expect(panel.classList.contains('wechat-menu-guiding')).toBe(false)
    expect(panel.querySelector('.share-destinations')).not.toBeNull()
    choose()
    await flushPromises()
    panel.querySelector<HTMLElement>('.wechat-menu-guide')!.click()
    await flushPromises()
    expect(panel.open).toBe(false)
    expect(document.activeElement).toBe(trigger.element)
  })

  it('copies the canonical song version when device sharing is unavailable', async () => {
    const writeText = vi.fn().mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('Clipboard denied'))
    const share = vi.fn().mockRejectedValue(new Error('No share target'))
    vi.stubGlobal('navigator', { userAgent: 'Chromium', clipboard: { writeText }, share })
    mocks.detail.mockResolvedValue(detail(false))
    const view = await open()
    const trigger = view.get('[aria-haspopup="dialog"]')
    await trigger.trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    const actions = panel.querySelectorAll<HTMLButtonElement>('.discover-share-link button')
    actions[1].click()
    await flushPromises()
    expect(share).toHaveBeenCalledExactlyOnceWith({ title: '晚风车站 · 青风音乐', text: '一首木吉他民谣。', url })
    expect(writeText).toHaveBeenCalledExactlyOnceWith(url)
    expect(panel.querySelector('.discover-share-link [role="status"]')?.textContent).toBe('复制成功')

    actions[0].click()
    await flushPromises()
    const input = panel.querySelector<HTMLInputElement>('.discover-share-link input')!
    expect(input.value).toBe(url)
    expect(document.activeElement).toBe(input)
    expect(input.selectionEnd! - input.selectionStart!).toBe(url.length)
    expect(panel.querySelector('.discover-share-link [role="status"]')?.textContent).toBe('请选中链接手动复制。')
    expect(mocks.login).not.toHaveBeenCalled()

    panel.dispatchEvent(new Event('cancel', { cancelable: true }))
    expect(panel.open).toBe(false)
    expect(document.activeElement).toBe(trigger.element)
  })

  it('loads the canonical song entry before showing a mobile WeChat menu guide', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('iPhone Mobile MicroMessenger')
    window.history.replaceState({}, '', '/discover')
    const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {})
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    panel.querySelector<HTMLButtonElement>('.share-destinations button')!.click()
    await flushPromises()
    expect(assign).toHaveBeenCalledExactlyOnceWith(url + '?wechatShare=1')
    expect(panel.classList.contains('wechat-menu-guiding')).toBe(false)
  })

  it.each(['Windows NT 10.0 WindowsWechat', 'Macintosh MacWechat'])('keeps desktop WeChat guidance in the share dialog on %s', async agent => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(agent)
    window.history.replaceState({}, '', url)
    const view = await open()
    await view.get('[aria-haspopup="dialog"]').trigger('click')
    const panel = document.querySelector<HTMLDialogElement>('.discover-share-dialog')!
    panel.querySelector<HTMLButtonElement>('.share-destinations button')!.click()
    await flushPromises()
    expect(panel.classList.contains('wechat-menu-guiding')).toBe(false)
    expect(panel.querySelector('.share-destinations')).not.toBeNull()
    expect(panel.querySelector('[role="status"]')?.textContent).toContain('发送给朋友')
    expect(mocks.qr).not.toHaveBeenCalled()
  })

  it('shows the song and playback while community storage is unavailable', async () => {
    mocks.detail.mockResolvedValue({ ...detail(), communityAvailable: false })
    const view = await open()
    expect(view.get('h1').text()).toBe(song.title)
    expect(view.get('.song-detail-words').text()).toContain('第一行')
    expect(view.get('.song-detail-primary').text()).toBe('播放')
    expect(view.get('.song-detail-like').attributes('disabled')).toBeDefined()
    expect(view.find('.song-detail-comment-form').exists()).toBe(false)
    expect(view.get('#discover-song-comments').text()).toContain('点赞和评论暂未开放。')
  })

  it('opens the comment section and keeps guest actions read-only until login', async () => {
    mocks.detail.mockResolvedValue(detail(false))
    const view = await open()
    expect(view.get('h1').text()).toBe(song.title)
    expect(view.get('.song-detail-words').text()).not.toContain('第四行')
    await view.get('[aria-controls="discover-song-words"]').trigger('click')
    expect(view.get('.song-detail-words').text()).toContain('第四行')
    await view.get('[aria-controls="discover-song-comments"]').trigger('click')
    expect(document.activeElement).toBe(view.get('#discover-song-comments').element)
    await view.get('.song-detail-like').trigger('click')
    expect(mocks.login).toHaveBeenCalledOnce()
    expect(mocks.like).not.toHaveBeenCalled()
  })

  it('displays the server like state and retries a failed comment with the same request ID', async () => {
    mocks.like.mockResolvedValue({ count: 7, liked: true })
    mocks.comment.mockRejectedValueOnce(new Error('Network issue')).mockResolvedValueOnce({
      comment: { id: 'comment-1', author: '听众', text: '很喜欢前奏', createdAt: '2026-11-24T02:00:00Z', removable: true }, count: 1,
    })
    const view = await open()
    await view.get('.song-detail-like').trigger('click')
    await flushPromises()
    expect(mocks.like).toHaveBeenCalledWith(song, true)
    expect(view.get('.song-detail-like').attributes('aria-pressed')).toBe('true')
    expect(view.get('.song-detail-like').text()).toContain('7')
    const composer = view.get('.song-detail-comment-form')
    await composer.get('textarea').setValue('很喜欢前奏')
    await composer.trigger('submit')
    await flushPromises()
    expect(view.get('#discover-song-comments [role="alert"]').text()).toBe('Network issue')
    await composer.trigger('submit')
    await flushPromises()
    expect(mocks.comment.mock.calls[1]).toEqual(mocks.comment.mock.calls[0])
    expect(view.get('.song-detail-comment-list li').text()).toContain('很喜欢前奏')
    expect(view.get('#discover-song-comments .song-detail-muted').text()).toBe('1 条评论')
  })
})
