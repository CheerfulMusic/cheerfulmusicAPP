import { watch } from 'vue'
import type { Router } from 'vue-router'
import { showLoginDialog } from '../identity/login-dialog'
import { listeningSignedIn } from './listening-access'

export function installListeningReturn(router: Router) {
  const valid = (path: unknown): path is string => typeof path === 'string' && /^\/(?:song|gift)\/[A-Za-z0-9_-]{43}$/.test(path)
  let target = ''
  void router.isReady().then(() => {
    const query = router.currentRoute.value.query.listeningReturn
    if (valid(query)) {
      target = query
      try { sessionStorage.setItem('qingfeng:listening-return', target) } catch { /* optional */ }
      showLoginDialog()
    } else {
      try { const saved = sessionStorage.getItem('qingfeng:listening-return'); if (valid(saved)) target = saved } catch { /* optional */ }
    }
    if (target && listeningSignedIn.value) complete()
  })
  function complete() {
    if (!valid(target)) return
    try { sessionStorage.removeItem('qingfeng:listening-return') } catch { /* optional */ }
    window.location.assign(target)
  }
  return watch(listeningSignedIn, signedIn => { if (signedIn && target) complete() })
}
