import { onActivated, onBeforeUnmount, onDeactivated, onMounted } from 'vue'

/** Refresh configuration when returning without replacing the player or its queue. */
export function useEditorialReturnRefresh(refresh: () => Promise<unknown>) {
  let inactive = false
  let disposed = false
  let lastAttempt = Date.now()
  let pending: Promise<unknown> | undefined
  const reload = () => {
    if (inactive || disposed || pending || document.visibilityState === 'hidden') return
    lastAttempt = Date.now()
    pending = Promise.resolve().then(refresh).catch(() => {}).finally(() => { pending = undefined })
  }
  const returned = () => { if (Date.now() - lastAttempt >= 1000) reload() }
  onMounted(() => {
    document.addEventListener('visibilitychange', returned)
    window.addEventListener('focus', returned)
    window.addEventListener('pageshow', returned)
  })
  onActivated(() => { if (inactive) { inactive = false; reload() } })
  onDeactivated(() => { inactive = true })
  onBeforeUnmount(() => {
    disposed = true
    document.removeEventListener('visibilitychange', returned)
    window.removeEventListener('focus', returned)
    window.removeEventListener('pageshow', returned)
  })
}
