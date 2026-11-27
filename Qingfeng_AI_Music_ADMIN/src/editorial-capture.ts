import type { Layout } from './model'

export function captureEditorialLayout(key: string, signal: AbortSignal): Promise<Layout> {
  const local = ['127.0.0.1', 'localhost'].includes(window.location.hostname)
  const defaultOrigin = local
    ? 'http://127.0.0.1:' + (import.meta.env.MODE === 'integration' ? '15177' : '5173')
    : 'https://cheerfulmusic.com'
  const origin = import.meta.env.VITE_EDITORIAL_SOURCE_ORIGIN || defaultOrigin
  const path = key === 'summit.new-york' ? '/newyork' : key.startsWith('home.') ? '/' : '/discover'
  const target = new URL(path, origin)
  const token = crypto.randomUUID()
  target.search = new URLSearchParams({ takeover: token, placement: key, replyTo: window.location.origin }).toString()
  const popup = window.open(target, '_blank', 'popup')
  if (!popup) return Promise.reject(new Error('浏览器拦截了前台窗口，请允许弹窗后重试。'))
  return new Promise((resolve, reject) => {
    function finish(error: Error | undefined, layout?: Layout) {
      window.clearInterval(check)
      window.removeEventListener('message', receive)
      signal.removeEventListener('abort', abort)
      popup?.close()
      if (error) reject(error)
      else if (layout) resolve(layout)
    }
    function abort() { finish(new Error('已取消导入。')) }
    function receive(event: MessageEvent) {
      const value = event.data
      if (event.origin !== target.origin || event.source !== popup || value?.kind !== 'qingfeng-editorial-capture'
          || value.token !== token || value.key !== key) return
      const layout = value.layout as Layout | undefined
      if (!layout || typeof layout.enabled !== 'boolean' || !Array.isArray(layout.items) || layout.items.length > 64) {
        finish(new Error('前台栏目未完整加载，请确认打开的是对应前台版本、已通过访问验证，再重试。'))
        return
      }
      if (key === 'discover.carousel' && (!Array.isArray(layout.publicItems) || layout.publicItems.length > 10)) {
        finish(new Error('前台未返回完整的公开轮播，请使用支持双轮播采集的前台版本后重试。'))
        return
      }
      finish(undefined, layout)
    }
    const deadline = Date.now() + 45_000
    const check = window.setInterval(() => {
      if (popup.closed) finish(new Error('前台窗口已关闭，请重试导入。'))
      else if (Date.now() >= deadline) finish(new Error('读取前台栏目超时，请检查前台地址或访问状态。'))
    }, 250)
    window.addEventListener('message', receive)
    signal.addEventListener('abort', abort, { once: true })
    if (signal.aborted) abort()
  })
}
