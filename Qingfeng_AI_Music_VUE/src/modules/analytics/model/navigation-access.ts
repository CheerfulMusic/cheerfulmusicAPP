import { ref, watch, type Ref } from 'vue'
import { accountState } from '../../../shared/identity/account-state'
import { logtoState } from '../../../shared/identity/logto-state'
import { analyticsAccess } from '../api/analytics'

export function useAnalyticsNavigationAccess(open: Ref<boolean>) {
  const allowed = ref(false)
  watch([open, () => accountState.value, () => logtoState.value], ([visible, google, logto], _, onCleanup) => {
    allowed.value = false
    if (!visible || (!google.authenticated && !logto.authenticated)) return

    let current = true
    onCleanup(() => { current = false })
    void analyticsAccess().then(access => {
      if (current) allowed.value = access.allowed === true
    }).catch(() => {})
  }, { immediate: true })
  return allowed
}
