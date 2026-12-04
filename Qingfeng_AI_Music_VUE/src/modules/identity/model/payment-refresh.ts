import { onMounted, onUnmounted, watch } from 'vue'

/** Refresh only visible, signed-in pages. A pending payment is checked more often. */
export function usePaymentRefresh(options: { enabled: () => boolean; busy: () => boolean; pending: () => boolean; refresh: () => Promise<unknown> }) {
  let timer: ReturnType<typeof setTimeout> | undefined
  let active = false, running = false, lastStarted = 0
  const schedule = () => {
    if (timer !== undefined) clearTimeout(timer)
    if (active) timer = setTimeout(() => { void refresh() }, options.pending() ? 5000 : 30000)
  }
  async function refresh() {
    if (!active || running || !options.enabled() || options.busy() || document.visibilityState === 'hidden') { schedule(); return }
    if (Date.now() - lastStarted < 1000) { schedule(); return }
    lastStarted = Date.now(); running = true
    try { await options.refresh() } catch { /* The owning page displays failures; future reads retry. */ }
    finally { running = false; schedule() }
  }
  const visible = () => { if (document.visibilityState !== 'hidden') void refresh() }
  watch(options.pending, schedule)
  onMounted(() => {
    active = true; schedule()
    window.addEventListener('focus', visible)
    window.addEventListener('pageshow', visible)
    window.addEventListener('qingfeng:credits-changed', visible)
    document.addEventListener('visibilitychange', visible)
  })
  onUnmounted(() => {
    active = false
    if (timer !== undefined) clearTimeout(timer)
    window.removeEventListener('focus', visible)
    window.removeEventListener('pageshow', visible)
    window.removeEventListener('qingfeng:credits-changed', visible)
    document.removeEventListener('visibilitychange', visible)
  })
}
