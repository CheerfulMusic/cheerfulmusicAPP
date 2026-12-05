// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest'
import QRCode from 'qrcode'
import {
  copyInternationalShareLink, internationalAppShareRoute, internationalShareClient, internationalShareChannels, internationalShareHref, shareInternationalPoster, shareInternationalSong, webmailShareLinks,
} from '../src/modules/works/model/international-song-sharing'
import { renderInternationalSongPoster, textLines } from '../src/modules/works/model/song-poster'
import { wechatShareEntry } from '../src/modules/works/model/song-sharing'

const payload = {
  title: '夜 & Day 🎵',
  text: 'Come listen to my song',
  url: `https://cheerfulmusic.com/song/${'A'.repeat(43)}?lang=en`,
}

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  document.body.replaceChildren()
})

describe('international share destinations', () => {
  it('builds a single desktop sharing address and keeps the mobile QR on the song page', () => {
    expect(wechatShareEntry(payload.url + '#player')).toBe(payload.url + '&wechatShare=1')
    expect(wechatShareEntry(payload.url, 'friend')).toBe(payload.url + '#share-friend')
  })
  it('provides a direct destination for each channel and keeps the song link in supported composers', () => {
    const ios = Object.fromEntries(internationalShareChannels.map(({ id }) => [id, internationalAppShareRoute(id, payload, 'ios').href]))
    expect(ios.wechat).toBe('weixin://')
    expect(ios.youtube).toBe('https://www.youtube.com/upload')
    expect(ios.whatsapp).toMatch(/^whatsapp:\/\/send\?/)
    expect([...new URL(ios.whatsapp).searchParams]).toEqual([['text', payload.url + '&card=whatsapp']])
    expect(ios.instagram).toBe('https://www.instagram.com/')
    expect(new URL(ios.facebook).searchParams.get('u')).toBe(payload.url)
    expect(ios.telegram).toMatch(/^tg:\/\/msg_url\?/)
    expect(new URL(ios.telegram).searchParams.get('url')).toBe(payload.url)
    expect(new URL(ios.x).origin).toBe('https://x.com')
    expect(new URL(new URL(ios.x).searchParams.get('url')!).searchParams.get('card')).toBe('x')
    expect(new URL(ios.email).searchParams.get('body')).toContain(payload.url)
    expect(internationalAppShareRoute('youtube', payload, 'desktop').href).toBe('https://www.youtube.com/upload')
  })

  it('distinguishes HarmonyOS phones and tablets from PCs and Android-compatible browsers', () => {
    const phone = internationalShareClient('Mozilla/5.0 (Phone; OpenHarmony 5.0) Chrome/114.0 ArkWeb/4.1 Mobile')
    expect(phone).toBe('harmony')
    expect(internationalShareClient('Mozilla/5.0 (Tablet; OpenHarmony 5.0) ArkWeb/4.1')).toBe('harmony')
    expect(internationalShareClient('Mozilla/5.0 (Phone; OpenHarmony 5.0; Android 12) ArkWeb/4.1 Mobile')).toBe('harmony')
    expect(internationalShareClient('Mozilla/5.0 (PC; OpenHarmony 5.0; Android 12) ArkWeb/4.1 Mobile')).toBe('desktop')
    expect(internationalShareClient('Mozilla/5.0 (Linux; Android 12; HUAWEI) HuaweiBrowser/15 Mobile')).toBe('android')
    expect(internationalAppShareRoute('whatsapp', payload, phone, true).href).toMatch(/^whatsapp:/)
  })

  it('targets Android apps with explicit web fallbacks where available', () => {
    expect(internationalShareClient('Mozilla (Android 15) Chrome/140.0')).toBe('android')
    expect(internationalShareClient('Mozilla (Macintosh) Safari/605.1', true)).toBe('ios')
    const youtube = internationalAppShareRoute('youtube', payload, 'android', true)
    expect(youtube.href).toContain('intent://www.youtube.com/upload#Intent;')
    expect(youtube.href).toContain('S.browser_fallback_url=https%3A%2F%2Fwww.youtube.com%2Fupload;')
    expect(youtube.fallback).toBe('https://www.youtube.com/upload')
    const instagram = internationalAppShareRoute('instagram', payload, 'android', true)
    expect(instagram.href).toBe('intent://www.instagram.com/#Intent;scheme=https;package=com.instagram.android;S.browser_fallback_url=https%3A%2F%2Fwww.instagram.com%2F;end')
    const x = internationalAppShareRoute('x', payload, 'android', true)
    expect(x.href).toContain('package=com.twitter.android;')
    expect(x.href).toContain(encodeURIComponent(x.fallback!))
    const whatsapp = internationalAppShareRoute('whatsapp', payload, 'android', true)
    expect(whatsapp.href).toContain('scheme=whatsapp;')
    expect(whatsapp.href).not.toContain('package=com.whatsapp;') // Either WhatsApp client can handle its scheme.
    expect(whatsapp.href).toContain(`S.browser_fallback_url=${encodeURIComponent(whatsapp.fallback!)};`)
    expect([...new URL(whatsapp.href).searchParams]).toEqual([['text', payload.url + '&card=whatsapp']])
    expect(whatsapp.fallback).toBe(internationalShareHref('whatsapp', payload))
    const telegram = internationalAppShareRoute('telegram', payload, 'android', true)
    expect(telegram.href).toContain('scheme=tg;')
    expect(telegram.href).toContain(`S.browser_fallback_url=${encodeURIComponent(telegram.fallback!)};`)
  })

  it('prefills WhatsApp with only the preview link, preserving the language for the receiver', () => {
    const url = payload.url + '&card=x#lyrics'
    const whatsapp = new URL(internationalAppShareRoute('whatsapp', { ...payload, url }, 'desktop').href)
    expect(whatsapp.origin).toBe('https://wa.me')
    expect([...whatsapp.searchParams]).toEqual([['text', payload.url + '&card=whatsapp']])
    expect(internationalShareHref('whatsapp', { ...payload, url: '' })).toBeUndefined()
    expect(internationalShareHref('whatsapp', { ...payload, url: 'mailto:invalid@example.test' })).toBeUndefined()
  })

  it('passes the current link and Unicode invitation to the corresponding platform endpoints', () => {

    const facebook = new URL(internationalShareHref('facebook', payload)!)
    expect(facebook.origin + facebook.pathname).toBe('https://www.facebook.com/sharer/sharer.php')
    expect([...facebook.searchParams]).toEqual([['u', payload.url]])

    const telegram = new URL(internationalAppShareRoute('telegram', payload, 'desktop').href)
    const x = new URL(internationalShareHref('x', payload)!)
    expect(telegram.origin + telegram.pathname).toBe('https://t.me/share/url')
    expect(x.origin + x.pathname).toBe('https://twitter.com/intent/tweet')
    expect(telegram.searchParams.get('url')).toBe(payload.url)
    expect(x.searchParams.get('url')).toBe(payload.url + '&card=x')
    for (const destination of [telegram, x]) {
      expect(destination.searchParams.get('text')).toBe(`${payload.title}\n${payload.text}`)
    }

    const email = new URL(internationalShareHref('email', { ...payload, title: `${payload.title}\r\nBcc:test` })!)
    expect(email.protocol).toBe('mailto:')
    expect([...email.searchParams]).toEqual([
      ['subject', `${payload.title}  Bcc:test`], ['body', `${payload.text}\r\n\r\n${payload.url}`],
    ])
  })

  it('prefills the same subject and body for the default email client and both webmail options', () => {
    const draft = { ...payload, title: `${payload.title}\r\nBcc:test`, text: 'First line\nSecond & third' }
    const email = new URL(internationalAppShareRoute('email', draft, 'desktop').href)
    const subject = email.searchParams.get('subject')
    const body = email.searchParams.get('body')
    const links = webmailShareLinks(draft, 'desktop')
    for (const client of ['android', 'ios', 'harmony'] as const) {
      expect(webmailShareLinks(draft, client)).toEqual(links.slice(0, 1))
    }
    expect(links.map(({ label }) => label)).toEqual(['Gmail', 'Outlook'])
    const [gmail, outlook] = links.map(({ href }) => new URL(href))
    expect(gmail!.origin + gmail!.pathname).toBe('https://mail.google.com/mail/')
    expect([...gmail!.searchParams]).toEqual([['view', 'cm'], ['fs', '1'], ['su', subject], ['body', body]])
    expect(outlook!.origin + outlook!.pathname).toBe('https://outlook.live.com/mail/0/deeplink/compose')
    expect([...outlook!.searchParams]).toEqual([['subject', subject], ['body', body]])
    expect(subject).toBe(`${payload.title}  Bcc:test`)
    expect(body).toBe(`First line\r\nSecond & third\r\n\r\n${payload.url}`)

    const [ios] = webmailShareLinks(draft, 'ios', true)
    expect(ios).toMatchObject({ label: 'Gmail', app: true, fallback: gmail!.href })
    const iosDraft = new URL(ios!.href)
    expect(iosDraft.protocol).toBe('googlegmail:')
    expect(iosDraft.pathname).toBe('/co')
    expect([...iosDraft.searchParams]).toEqual([['subject', subject], ['body', body]])

    const [android] = webmailShareLinks(draft, 'android', true)
    expect(android).toMatchObject({ label: 'Gmail', app: true })
    const androidDraft = new URL(android!.href)
    expect(androidDraft.protocol).toBe('intent:')
    expect([...androidDraft.searchParams]).toEqual([['subject', subject], ['body', body]])
    expect(androidDraft.hash).toBe('#Intent;scheme=mailto;action=android.intent.action.SENDTO;package=com.google.android.gm;'
      + 'S.browser_fallback_url=' + encodeURIComponent(gmail!.href) + ';end')
  })

  it('preserves other X URL parameters, overwrites the single card selector and strips fragments', () => {
    const address = payload.url + '&tag=cafe%20music&card=other&card=other#share-friend'
    const destination = new URL(internationalShareHref('x', { ...payload, url: address })!)
    const card = new URL(destination.searchParams.get('url')!)
    expect(card.origin + card.pathname).toBe(payload.url.split('?')[0])
    expect([...card.searchParams]).toEqual([['lang', 'en'], ['tag', 'cafe music'], ['card', 'x']])
    expect(card.hash).toBe('')
    expect(internationalShareHref('x', { ...payload, url: 'invalid' })).toBeUndefined()
  })

  it('keeps the invitation and link when a multilingual X title exceeds the compose budget', () => {
    const title = '夜'.repeat(140) + '🎵'
    const destination = new URL(internationalShareHref('x', { ...payload, title })!)
    const [shortTitle, invitation] = destination.searchParams.get('text')!.split('\n')
    expect(shortTitle).toMatch(/^夜+…$/u)
    expect(invitation).toBe(payload.text)
    expect(shortTitle.length * 2 + 1 + invitation.length + 1 + 23).toBeLessThanOrEqual(280)
    expect(destination.searchParams.get('url')).toBe(payload.url + '&card=x')
  })

  it('encodes malformed text safely and normalizes mail-body newlines', () => {
    const input = { ...payload, title: '夜\ud800 🎵', text: 'First\nSecond\rThird\r\nFourth' }
    const telegram = new URL(internationalShareHref('telegram', input)!)
    expect(telegram.searchParams.get('text')).toBe('夜� 🎵\n' + input.text)
    const email = new URL(internationalShareHref('email', input)!)
    expect(email.searchParams.get('subject')).toBe('夜� 🎵')
    expect(email.searchParams.get('body')).toBe(`First\r\nSecond\r\nThird\r\nFourth\r\n\r\n${payload.url}`)
  })

  it('uses the legacy copy command with a selected full link when clipboard access is denied', async () => {
    const input = document.body.appendChild(document.createElement('input'))
    input.value = payload.url
    input.readOnly = true
    const copy = vi.fn(() => {
      expect(document.activeElement).toBe(input)
      expect(input.selectionStart).toBe(0)
      expect(input.selectionEnd).toBe(payload.url.length)
      return true
    })
    const systemClipboard = vi.fn().mockRejectedValue(new DOMException('blocked', 'NotAllowedError'))
    vi.stubGlobal('navigator', { clipboard: { writeText: systemClipboard } })
    vi.stubGlobal('document', { get activeElement() { return input.ownerDocument.activeElement }, execCommand: copy })
    await expect(copyInternationalShareLink(payload.url, input)).resolves.toBe(true)
    expect(copy).toHaveBeenCalledExactlyOnceWith('copy')
    expect(systemClipboard).toHaveBeenCalledExactlyOnceWith(payload.url)
  })

  it('abandons DOM fallback when the song changes during the clipboard request', async () => {
    const input = document.body.appendChild(document.createElement('input'))
    input.value = payload.url
    const focus = vi.spyOn(input, 'focus')
    let reject!: (error: Error) => void
    const writeText = vi.fn(() => new Promise<void>((_, fail) => { reject = fail }))
    vi.stubGlobal('navigator', { clipboard: { writeText } })
    let current = true
    const pending = copyInternationalShareLink(payload.url, input, () => current)
    current = false
    reject(new Error('Clipboard permission denied'))
    await expect(pending).resolves.toBe(false)
    expect(focus).not.toHaveBeenCalled()
  })

  it('treats an unavailable file target and a dismissed share sheet as distinct results', async () => {
    const share = vi.fn().mockRejectedValue(new DOMException('dismissed', 'AbortError'))
    const canShare = vi.fn(() => false)
    vi.stubGlobal('navigator', { share, canShare })
    await expect(shareInternationalPoster(new Blob(['poster'], { type: 'image/png' }), payload.title)).resolves.toBe('unavailable')
    expect(canShare).toHaveBeenCalledOnce()
    expect(share).not.toHaveBeenCalled()
    await expect(shareInternationalSong(payload)).resolves.toBe('cancelled')
    expect(share).toHaveBeenCalledExactlyOnceWith(payload)
  })

  it('hands off only a nonempty PNG and keeps its filename valid at a surrogate boundary', async () => {
    const share = vi.fn().mockResolvedValue(undefined)
    const canShare = vi.fn(() => true)
    vi.stubGlobal('navigator', { share, canShare })
    await expect(shareInternationalPoster(new Blob([], { type: 'image/png' }), payload.title)).resolves.toBe('unavailable')
    await expect(shareInternationalPoster(new Blob(['text'], { type: 'text/plain' }), payload.title)).resolves.toBe('unavailable')
    expect(canShare).not.toHaveBeenCalled()
    const title = 'a'.repeat(69)
    const poster = new Blob(['poster image'], { type: 'image/png' })
    await expect(shareInternationalPoster(poster, title + '🎵')).resolves.toBe('shared')
    expect(share).toHaveBeenCalledExactlyOnceWith({ files: [expect.objectContaining({ name: title + '-poster.png', size: poster.size })] })
  })
})

describe('international poster', () => {
  it.each([
    [{}, ['Come listen to my song', 'Scan to listen']],
    [{ quote: '歌词摘句', signature: '手写署名', scanLabel: '扫码试听' }, ['歌词摘句', '手写署名', '扫码试听']],
  ] as const)('renders a 1080 × 1920 PNG with the exact song QR and poster text', async (options, expected) => {
    const sources: string[] = []
    class PosterImage {
      naturalWidth = 1200
      naturalHeight = 800
      onload?: () => void
      set src(url: string) { sources.push(url); queueMicrotask(() => this.onload?.()) }
    }
    vi.stubGlobal('Image', PosterImage)
    const drawImage = vi.fn()
    const fillText = vi.fn()
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(() => ({
      drawImage, createLinearGradient: () => ({ addColorStop: vi.fn() }), measureText: () => ({ width: 100 }),
      fillRect: vi.fn(), fillText, save: vi.fn(), restore: vi.fn(), beginPath: vi.fn(), rect: vi.fn(),
      clip: vi.fn(), fill: vi.fn(),
    } as unknown as CanvasRenderingContext2D))
    const output = new Blob(['rendered test canvas'], { type: 'image/png' })
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(function (this: HTMLCanvasElement, callback, type) {
      expect([this.width, this.height, type]).toEqual([1080, 1920, 'image/png'])
      callback(output)
    })
    const qr = vi.spyOn(QRCode, 'toCanvas').mockImplementation(() => undefined)
    const cover = `/api/songs/${'A'.repeat(43)}/cover`
    await expect(renderInternationalSongPoster({ title: payload.title, artist: 'Artist', cover, link: payload.url, ...options }))
      .resolves.toBe(output)
    expect(sources).toEqual([cover, '/brand/logo-symbol.svg'])
    expect(drawImage).toHaveBeenNthCalledWith(2, expect.any(PosterImage), 200, 0, 800, 800, 72, 202, 936, 936)
    expect(fillText.mock.calls.map(args => args[0])).toEqual(expect.arrayContaining([payload.title, 'Artist', ...expected]))
    expect(qr).toHaveBeenCalledExactlyOnceWith(expect.any(HTMLCanvasElement), payload.url, {
      width: 236, margin: 4, errorCorrectionLevel: 'M',
    })
  })

  it('stops measuring a long lyric line once the available poster lines are filled', () => {
    const measure = vi.fn((text: string) => text.length)
    expect(textLines('a'.repeat(10_000), measure, 100, 2)).toEqual(['a'.repeat(100), 'a'.repeat(99) + '…'])
    expect(measure.mock.calls.length).toBeLessThan(220)
  })
})
