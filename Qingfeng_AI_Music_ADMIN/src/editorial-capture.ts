import { PUBLIC_EDITORIAL_ORIGIN, type EditorialAudience, type FrontPublication, type Layout } from './model'

function editorialTarget(key: string) {
  const local = ['127.0.0.1', 'localhost'].includes(window.location.hostname)
  const defaultOrigin = local
    ? 'http://127.0.0.1:' + (import.meta.env.MODE === 'integration' ? '15177' : '5173')
    : PUBLIC_EDITORIAL_ORIGIN
  const origin = import.meta.env.VITE_EDITORIAL_SOURCE_ORIGIN || defaultOrigin
  const path = key === 'summit.new-york' ? '/newyork' : key.startsWith('home.') ? '/' : '/discover'
  return new URL(path, origin)
}

export function verifyEditorialPublication(key: string, audience: EditorialAudience, signal: AbortSignal): Promise<FrontPublication> {
  const target = editorialTarget(key)
  const token = crypto.randomUUID()
  target.search = new URLSearchParams({ verify: token, audience, placement: key, replyTo: window.location.origin }).toString()
  const popup = window.open(target, '_blank', 'popup')
  if (!popup) return Promise.reject(new Error('浏览器拦截了前台窗口，请允许弹窗后重试。'))
  return new Promise((resolve, reject) => {
    function finish(result?: FrontPublication, error?: string) {
      window.clearInterval(timer)
      window.removeEventListener('message', receive)
      signal.removeEventListener('abort', cancel)
      popup?.close()
      if (result) resolve(result)
      else reject(new Error(error ?? '前台核验已取消。'))
    }
    function cancel() { finish() }
    function receive(event: MessageEvent) {
      const value = event.data
      if (event.origin !== target.origin || event.source !== popup || value?.kind !== 'qingfeng-editorial-verification'
          || value.token !== token || value.key !== key) return
      if (value.status === 'loaded' && Number.isSafeInteger(value.version) && value.version > 0
          && Number.isSafeInteger(value.count) && value.count >= 0 && typeof value.enabled === 'boolean') {
        const images = value.images
        const checked = images && Number.isSafeInteger(images.checked) && images.checked >= 0 && images.checked <= 192
          && Number.isSafeInteger(images.failed) && images.failed >= 0 && images.failed <= images.checked
          ? { checked: images.checked, failed: images.failed } : undefined
        finish({ status: 'loaded', version: value.version, enabled: value.enabled, count: value.count, images: checked })
      } else if (['fallback', 'invite-required', 'unavailable'].includes(value.status)) {
        finish({ status: value.status })
      } else {
        finish({ status: 'unavailable' })
      }
    }
    const deadline = Date.now() + 35_000
    const timer = window.setInterval(() => {
      if (popup.closed) finish(undefined, '前台窗口已关闭，请重试。')
      else if (Date.now() >= deadline) finish(undefined, '前台未回复，请检查前台地址及当前前台版本。')
    }, 250)
    window.addEventListener('message', receive)
    signal.addEventListener('abort', cancel, { once: true })
    if (signal.aborted) cancel()
  })
}

export function captureEditorialLayout(key: string, signal: AbortSignal): Promise<Layout> {
  const target = editorialTarget(key)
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
