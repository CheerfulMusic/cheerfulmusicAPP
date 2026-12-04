import { apiUrl } from '../http/api-client'

/**
 * 站内用户行为采集，移植自 tk-tracking v1.1/v1.2 的前端方案：
 * 匿名 visitor/session 标识、pageview 自动上报、sendBeacon 优先 + fetch keepalive 回退。
 *
 * 与原实现的差异（青风音乐适配）：
 * - 只上报脱敏后的 pathname，绝不带上 query/hash（OAuth code、礼物 token 都不会进日志）。
 * - 事件名与 payload 键白名单由后端二次校验，不采集故事、歌词、邮箱、手机号。
 * - 尊重 navigator.doNotTrack，并提供 setAnalyticsEnabled(false) 供同意管理接入后调用。
 * - 任何异常都静默吞掉，埋点失败绝不影响业务与播放。
 */

export const ANALYTICS_EVENTS = [
  'pageview', 'page_leave', 'gift_view', 'creation_start', 'lyrics_generated', 'song_generated',
  'checkout_start', 'purchase', 'audio_play', 'gift_download', 'gift_card_ready', 'gift_play_result',
] as const
export type AnalyticsEvent = typeof ANALYTICS_EVENTS[number]
export type AnalyticsPayload = Record<string, string | number | boolean>

const VID_KEY = 'qf.analytics.vid'
const VID_AT_KEY = 'qf.analytics.vid.at'
const SID_KEY = 'qf.analytics.sid'
const SID_AT_KEY = 'qf.analytics.sid.at'
const OPT_OUT_KEY = 'qf.analytics.optout'
const YEAR_MS = 365 * 24 * 60 * 60 * 1000
const SESSION_MS = 30 * 60 * 1000
const ALLOWED = new Set<string>(ANALYTICS_EVENTS)
// 浏览器禁用存储时的进程内兜底，避免每次调用都生成新访客、也保证开关仍然生效。
let memoryVid = '', memorySid = ''
let memoryDecision: boolean | null = null
let memoryOnlyDecision = false
// 当前页面的路径在进入时就固定下来：离开事件必须算在「离开的那一页」上，
// 不能等到路由切换后再从 location 取，那时已经是新页面的地址了。
let pageEnteredAt = 0, pageVisibleMs = 0, currentRoute = '', currentPath = '', leaveReported = true

function local(key: string): string {
  try { return localStorage.getItem(key) || '' } catch { return '' }
}
function setLocal(key: string, value: string): boolean {
  try { localStorage.setItem(key, value); return true } catch { return false }
}
function session(key: string): string {
  try { return sessionStorage.getItem(key) || '' } catch { return '' }
}
function setSession(key: string, value: string): boolean {
  try { sessionStorage.setItem(key, value); return true } catch { return false }
}
function uuid(): string {
  try {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  } catch { /* 退化标识。 */ }
  return 'v' + Date.now().toString(36) + Math.random().toString(36).slice(2, 12)
}

/** 一年有效的匿名访客标识；localStorage 不可用时退化为本次调用生成的一次性值。 */
export function visitorId(): string {
  const saved = local(VID_KEY), at = Number(local(VID_AT_KEY)) || 0
  if (saved && Date.now() - at < YEAR_MS) return saved
  const id = uuid()
  const stored = setLocal(VID_KEY, id) && setLocal(VID_AT_KEY, String(Date.now()))
  if (!stored) { memoryVid ||= id; return memoryVid }
  return id
}

/** 30 分钟有效的会话标识；sessionStorage 关闭标签即失效。 */
export function sessionId(): string {
  const saved = session(SID_KEY), at = Number(session(SID_AT_KEY)) || 0
  if (saved && Date.now() - at < SESSION_MS) return saved
  const id = uuid()
  const stored = setSession(SID_KEY, id) && setSession(SID_AT_KEY, String(Date.now()))
  if (!stored) { memorySid ||= id; return memorySid }
  return id
}

/** 只保留路径，并把礼物 token / 作品 id 替换为占位符。 */
export function sanitizePagePath(path: string): string {
  const clean = path.split('?')[0].split('#')[0].slice(0, 512)
  if (!clean.startsWith('/')) return ''
  return clean
    .replace(/\/gift\/[A-Za-z0-9_-]{20,}/g, '/gift/:token')
    .replace(/\/works\/[A-Za-z0-9_-]{8,}/g, '/works/:id')
}

/** 来源只保留 origin + pathname，去掉 query/hash，避免把授权码写进库。 */
export function sanitizeReferrer(referrer: string): string {
  if (!referrer) return ''
  try {
    const url = new URL(referrer)
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return ''
    return (url.origin + sanitizePagePath(url.pathname)).slice(0, 512)
  } catch { return '' }
}

// 同意状态用现有 OPT_OUT_KEY 持久化，避免重复弹窗：
//   ''  未决定 → 默认不采集（绝不默认视为已同意）
//   '0' 已同意 → 允许采集
//   '1' 已拒绝 → 不采集
// memoryDecision 仅在存储不可用时作为内存兜底，初始为 null（即未决定 = 不采集）。
export function analyticsDecision(): boolean | null {
  if (memoryOnlyDecision) return memoryDecision
  try {
    const value = localStorage.getItem(OPT_OUT_KEY)
    return value === '0' ? true : value === '1' ? false : null
  } catch { return memoryDecision }
}

export function syncAnalyticsStorage(): void {
  memoryOnlyDecision = false
  memoryDecision = null
}

export function analyticsEnabled(): boolean {
  // 浏览器级 DNT 永远最高优先级：用户已全局拒绝跟踪，任何业务同意都不覆盖。
  try {
    const nav = navigator as Navigator & { doNotTrack?: string }
    if (nav.doNotTrack === '1') return false
    if ((globalThis as unknown as { doNotTrack?: string }).doNotTrack === '1') return false
  } catch { return false }
  return analyticsDecision() === true
}

/**
 * 接入 Cookie 同意组件：true=接受分析、false=拒绝/撤回。
 * 未明确同意前（未决定）不要调用，或调用即视为已做出选择；绝不在用户无操作时默认开启。
 */
export function setAnalyticsEnabled(value: boolean): void {
  const wasEnabled = analyticsEnabled()
  memoryDecision = value
  memoryOnlyDecision = !setLocal(OPT_OUT_KEY, value ? '0' : '1')
  if (!value) {
    leaveReported = true
    pageEnteredAt = pageVisibleMs = 0
  } else if (!wasEnabled) {
    startCurrentPage()
  }
}

export function track(event: AnalyticsEvent | string, payload?: AnalyticsPayload, pagePath?: string): void {
  try {
    if (!analyticsEnabled() || !ALLOWED.has(event)) return
    const giftTiming = event === 'gift_card_ready' || event === 'gift_play_result'
    const body = JSON.stringify({
      event,
      pagePath: pagePath ?? sanitizePagePath(location.pathname),
      referrer: giftTiming ? '' : sanitizeReferrer(document.referrer || ''),
      visitorId: giftTiming ? '' : visitorId(),
      sessionId: giftTiming ? '' : sessionId(),
      ...(payload ? { payload } : {}),
    })
    const url = apiUrl('public/events')
    if (typeof navigator !== 'undefined' && typeof navigator.sendBeacon === 'function'
      && navigator.sendBeacon(url, new Blob([body], { type: 'application/json' }))) return
    void fetch(url, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body,
      keepalive: true, credentials: 'same-origin',
    }).catch(() => {})
  } catch { /* 埋点失败绝不影响业务。 */ }
}

/** 当前这一段可见时长；页面隐藏时计时器会停，切回标签页再继续。 */
function visibleMs(): number {
  return pageEnteredAt ? Math.max(0, Date.now() - pageEnteredAt) : 0
}

/**
 * 上报上一页停留时长。切标签页只暂停计时、累加已可见时间，
 * 整页只发一条 page_leave，避免把一次访问拆成多个片段。
 */
export function reportPageLeave(): void {
  if (!currentPath || leaveReported) return
  const durationMs = Math.min(pageVisibleMs + visibleMs(), 86_400_000)
  leaveReported = true
  pageEnteredAt = 0
  pageVisibleMs = 0
  if (durationMs <= 0) return
  track('page_leave', { route: currentRoute, durationMs }, currentPath)
}

function startCurrentPage(): void {
  pageEnteredAt = pageVisibleMs = 0
  leaveReported = !currentPath || !analyticsEnabled()
  if (leaveReported) return
  if (typeof document !== 'undefined' && document.visibilityState !== 'hidden') pageEnteredAt = Date.now()
  track('pageview', { route: currentRoute }, currentPath)
}

export function trackPageView(route: string): void {
  reportPageLeave()
  currentRoute = route
  currentPath = sanitizePagePath(location.pathname)
  startCurrentPage()
}

/** 站内登录可在当前页面完成。从新会话开始计时，避免把登录前的停留记到账号。 */
export function startSignedInPageTracking(): void {
  startCurrentPage()
}

/** 页面隐藏 / 关闭时用 sendBeacon 补发停留时长；存储或事件 API 不可用时不抛错。 */
export function installPageLeaveTracking(): void {
  try {
    if (typeof document === 'undefined' || typeof window === 'undefined') return
    // 标记挂在 window 上：重复安装只注册一次监听，热更新和测试替换 window 时也能重新安装。
    const marked = window as Window & { __qfPageLeave?: boolean }
    if (marked.__qfPageLeave) return
    marked.__qfPageLeave = true
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'hidden') {
        if (!leaveReported) { pageVisibleMs += visibleMs(); pageEnteredAt = 0 }
      } else if (currentPath && !leaveReported && !pageEnteredAt) {
        pageEnteredAt = Date.now()
      }
    })
    window.addEventListener('pagehide', () => { reportPageLeave() })
    window.addEventListener('pageshow', event => {
      if (event.persisted) startCurrentPage()
    })
  } catch { /* 无 DOM 环境（测试 / 预渲染）不安装。 */ }
}
