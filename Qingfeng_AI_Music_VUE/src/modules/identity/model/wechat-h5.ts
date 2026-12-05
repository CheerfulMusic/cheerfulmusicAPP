type BrowserSignals = Pick<Navigator, 'userAgent' | 'platform' | 'maxTouchPoints'>

export function supportsWeChatH5Browser(platformKind: string, browser: BrowserSignals): boolean {
  const agent = browser.userAgent
  if (platformKind !== 'web' || /MicroMessenger|WindowsWechat|MacWechat|\bWeChat\//i.test(agent)) return false
  return /Android|iPhone|iPad|iPod/i.test(agent) || (browser.platform === 'MacIntel' && browser.maxTouchPoints > 1)
}

export function wechatH5MerchantOrigin(value: unknown): string | undefined {
  if (typeof value !== 'string' || value.length > 512 || /[\s\\]/u.test(value) || !/^https:\/\/[^/?#]+\/?$/i.test(value)) return
  try {
    const url = new URL(value)
    if (!url.username && !url.password && url.pathname === '/') return url.origin
  } catch { /* Ignore an invalid merchant origin. */ }
}

export function wechatH5PaymentUrl(value: unknown): string | undefined {
  if (typeof value !== 'string' || value.length > 4096 || /[\s\u0000-\u001f\u007f\\]/u.test(value)) return
  if (!value.startsWith('https://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?')) return
  try {
    const url = new URL(value)
    if (url.origin === 'https://wx.tenpay.com' && url.pathname === '/cgi-bin/mmpayweb-bin/checkmweb'
      && url.search && !url.hash && !url.username && !url.password) return value
  } catch { /* Ignore an invalid payment URL. */ }
}

export function returnedWeChatOrderId(params: URLSearchParams): string | undefined {
  const ids = params.getAll('wechat_order')
  if (ids.length === 1 && /^[a-f\d]{8}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{12}$/.test(ids[0]!)) return ids[0]
}
