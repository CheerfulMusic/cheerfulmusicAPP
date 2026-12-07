import { posterFilename, shareCancelled } from './song-sharing'

const iconPath = '/brand/share-channels/'
export const internationalShareChannels = [
  { id: 'wechat', label: 'WeChat', chineseLabel: '微信', icon: `${iconPath}wechat.png` },
  { id: 'youtube', label: 'YouTube', chineseLabel: '油管', icon: `${iconPath}youtube.png` },
  { id: 'whatsapp', label: 'WhatsApp', chineseLabel: 'WhatsApp', icon: `${iconPath}whatsapp.svg` },
  { id: 'instagram', label: 'Instagram', chineseLabel: '照片墙', icon: `${iconPath}instagram.png` },
  { id: 'facebook', label: 'Facebook', chineseLabel: '脸书', icon: `${iconPath}facebook.png` },
  { id: 'telegram', label: 'Telegram', chineseLabel: '电报', icon: `${iconPath}telegram.svg` },
  { id: 'x', label: 'X', chineseLabel: 'X', icon: `${iconPath}x.svg` },
  { id: 'email', label: 'Email', chineseLabel: '邮件', icon: `${iconPath}email.svg` },
] as const

export type InternationalShareChannel = typeof internationalShareChannels[number]['id']
interface SongSharePayload { title: string; text: string; url: string; usePagePreview?: boolean }
type ShareResult = 'shared' | 'cancelled' | 'unavailable'

function encodeShareValue(value: string): string {
  // JavaScript's encoder rejects lone surrogates. Keep valid astral characters intact.
  return encodeURIComponent(value.replace(/[\uD800-\uDFFF]/gu, '\ufffd'))
}

function xWeight(text: string): number {
  let weight = 0
  // Count code points conservatively under X's twitter-text v3 rules.
  for (const character of text) {
    const point = character.codePointAt(0)!
    const single = point <= 0x10ff || (point >= 0x2000 && point <= 0x200d)
      || (point >= 0x2010 && point <= 0x201f) || (point >= 0x2032 && point <= 0x2037)
    weight += single ? 1 : 2
  }
  return weight
}

function fitXText(text: string, limit: number): string {
  if (limit <= 0) return ''
  const normalized = text.normalize('NFC')
  if (xWeight(normalized) <= limit) return normalized
  const ellipsis = '…'
  let weight = xWeight(ellipsis)
  if (weight > limit) return ''
  const segments = typeof Intl.Segmenter === 'function'
    ? Array.from(new Intl.Segmenter().segment(normalized), entry => entry.segment) : Array.from(normalized)
  let result = ''
  for (const segment of segments) {
    weight += xWeight(segment)
    if (weight > limit) break
    result += segment
  }
  return result.trimEnd() + ellipsis
}

function emailDraft({ title, text, url }: SongSharePayload) {
  const subject = title.replace(/[\x00-\x1f\x7f]/g, ' ').trim()
  const description = text.replace(/\r\n|\r|\n/g, '\r\n')
  return { subject: encodeShareValue(subject), body: encodeShareValue(`${description}\r\n\r\n${url}`) }
}

export function webmailShareLinks(payload: SongSharePayload, client: ShareClient, openApp = false):
  { label: string; href: string; app?: boolean; fallback?: string }[] {
  const { subject, body } = emailDraft(payload)
  const gmail = { label: 'Gmail', href: `https://mail.google.com/mail/?view=cm&fs=1&su=${subject}&body=${body}` }
  if (openApp && client === 'ios') {
    return [{ label: gmail.label, href: `googlegmail:///co?subject=${subject}&body=${body}`, app: true, fallback: gmail.href }]
  }
  if (openApp && client === 'android') {
    const fallback = encodeShareValue(gmail.href)
    const href = `intent:?subject=${subject}&body=${body}#Intent;scheme=mailto;action=android.intent.action.SENDTO;package=com.google.android.gm;S.browser_fallback_url=${fallback};end`
    return [{ label: gmail.label, href, app: true }]
  }
  if (client !== 'desktop') return [gmail]
  return [
    gmail,
    { label: 'Outlook', href: `https://outlook.live.com/mail/0/deeplink/compose?subject=${subject}&body=${body}` },
  ]
}

function songCardUrl(url: string, card: 'whatsapp' | 'x', usePagePreview: boolean): string | undefined {
  let address: URL
  try { address = new URL(url) } catch { return undefined }
  if (address.protocol !== 'http:' && address.protocol !== 'https:') return undefined
  if (!usePagePreview) address.searchParams.set('card', card)
  address.hash = ''
  return address.href
}

export function internationalShareHref(channel: InternationalShareChannel,
  { title, text, url, usePagePreview = false }: SongSharePayload): string | undefined {
  if (!url) return undefined
  const invitation = [title, text].filter(Boolean).join('\n')
  const encodedUrl = encodeShareValue(url)
  switch (channel) {
    case 'whatsapp': {
      const cardUrl = songCardUrl(url, 'whatsapp', usePagePreview)
      // Send a single URL so WhatsApp can show the link preview without a caption.
      return cardUrl ? `https://wa.me/?text=${encodeShareValue(cardUrl)}` : undefined
    }
    // Facebook reads the link preview fields from the public song HTML.
    case 'facebook': return `https://www.facebook.com/sharer/sharer.php?u=${encodedUrl}`
    case 'telegram': return `https://t.me/share/url?url=${encodedUrl}&text=${encodeShareValue(invitation)}`
    case 'x': {
      const cardUrl = songCardUrl(url, 'x', usePagePreview)
      if (!cardUrl) return undefined
      const captionLimit = 280 - 23 - 1 // X's shortened song URL and separator.
      const caption = fitXText(text, captionLimit)
      const shortTitle = fitXText(title, captionLimit - (caption ? xWeight(caption) + 1 : 0))
      return `https://twitter.com/intent/tweet?url=${encodeShareValue(cardUrl)}&text=${encodeShareValue([shortTitle, caption].filter(Boolean).join('\n'))}`
    }
    case 'email': {
      const { subject, body } = emailDraft({ title, text, url })
      return `mailto:?subject=${subject}&body=${body}`
    }
  }
}

type ShareClient = 'android' | 'ios' | 'harmony' | 'desktop'
interface AppShareRoute { href: string; fallback?: string }
export const youtubeUploadUrl = 'https://www.youtube.com/upload'
const appEntryPages: Partial<Record<InternationalShareChannel, string>> = {
  youtube: youtubeUploadUrl,
  instagram: 'https://www.instagram.com/',
}
const androidAppIds: Partial<Record<InternationalShareChannel, string>> = {
  wechat: 'com.tencent.mm', youtube: 'com.google.android.youtube',
  instagram: 'com.instagram.android', facebook: 'com.facebook.katana', x: 'com.twitter.android',
}

export function internationalShareClient(userAgent: string, ipadDesktop = false): ShareClient {
  // HarmonyOS browsers can also advertise Android for compatibility.
  if (/\b(?:OpenHarmony|HarmonyOS|ArkWeb)\b/i.test(userAgent)) {
    if (/\bPC\b/i.test(userAgent)) return 'desktop'
    if (/\b(?:Phone|Tablet|Mobile)\b/i.test(userAgent)) return 'harmony'
  }
  if (/Android/i.test(userAgent)) return 'android'
  return ipadDesktop || /iPhone|iPad|iPod/i.test(userAgent) ? 'ios' : 'desktop'
}

export function internationalAppShareRoute(channel: InternationalShareChannel, payload: SongSharePayload,
  client: ShareClient, androidIntent = false): AppShareRoute {
  const web = internationalShareHref(channel, payload) ?? appEntryPages[channel]
  // Desktop systems may have no protocol handler. Use the official sharing page as the entry point.
  if (channel === 'email') return { href: web ?? 'mailto:' }
  if (client === 'desktop' && channel !== 'wechat') return { href: web ?? '' }
  const caption = [payload.title, payload.text].filter(Boolean).join('\n')
  const native: Partial<Record<InternationalShareChannel, string>> = {
    wechat: 'weixin://',
    youtube: web,
    whatsapp: web?.replace('https://wa.me/', 'whatsapp://send'),
    instagram: web,
    facebook: web,
    telegram: 'tg://msg_url?url=' + encodeShareValue(payload.url) + '&text=' + encodeShareValue(caption),
  }

  // X's canonical host associates the composer URL with the app.
  const app = channel === 'x' ? web?.replace('https://twitter.com/', 'https://x.com/') : native[channel]
  if (!app) return { href: web ?? '' }
  if (client === 'android' && androidIntent) {
    const split = app.indexOf(':')
    const pkg = androidAppIds[channel]
    const fallback = web ? 'S.browser_fallback_url=' + encodeShareValue(web) + ';' : ''
    return {
      href: 'intent:' + app.slice(split + 1) + '#Intent;scheme=' + app.slice(0, split) + ';'
        + (pkg ? 'package=' + pkg + ';' : '') + fallback + 'end',
      fallback: web,
    }
  }
  return { href: app, fallback: web !== app ? web : undefined }
}

export async function copyInternationalShareLink(
  url: string, input?: HTMLInputElement, current: () => boolean = () => true,
): Promise<boolean> {
  if (!url || !current()) return false
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(url)
      return current()
    } catch {
      // Embedded browsers can deny clipboard access even when the API is present.
    }
  }
  if (!current() || !input?.isConnected || input.value !== url) return false
  const previous = document.activeElement
  input.focus({ preventScroll: true })
  input.select()
  input.setSelectionRange(0, url.length)
  try {
    if (typeof document.execCommand === 'function' && document.execCommand('copy')) {
      if (previous instanceof HTMLElement) previous.focus({ preventScroll: true })
      return true
    }
  } catch {
    // Leave the link selected so the listener can copy it manually.
  }
  return false
}

async function openSystemShare(data: ShareData): Promise<ShareResult> {
  try {
    if (typeof navigator.share !== 'function') return 'unavailable'
    if (data.files && !navigator.canShare?.(data)) return 'unavailable'
    await navigator.share(data)
    return 'shared'
  } catch (cause) {
    return shareCancelled(cause) ? 'cancelled' : 'unavailable'
  }
}

export function shareInternationalSong(payload: SongSharePayload): Promise<ShareResult> {
  return openSystemShare(payload)
}

export function shareInternationalPoster(poster: Blob, title: string): Promise<ShareResult> {
  if (typeof File !== 'function' || !poster.size || poster.type !== 'image/png') return Promise.resolve('unavailable')
  const file = new File([poster], posterFilename(title), { type: 'image/png' })
  return openSystemShare({ files: [file] })
}

export function shareCardFilename(title: string): string {
  return posterFilename(title).replace(/-poster\.png$/, '-share-card.png')
}

export function availableSongCardShare(image: Blob, title: string, payload?: SongSharePayload): ShareData | undefined {
  if (typeof File !== 'function' || typeof navigator.share !== 'function' || !image.size || image.type !== 'image/png') return
  const data = { ...payload, files: [new File([image], shareCardFilename(title), { type: 'image/png' })] }
  try { return navigator.canShare?.(data) ? data : undefined } catch { return undefined }
}

export function shareInternationalCard(data: ShareData): Promise<ShareResult> {
  return openSystemShare(data)
}
