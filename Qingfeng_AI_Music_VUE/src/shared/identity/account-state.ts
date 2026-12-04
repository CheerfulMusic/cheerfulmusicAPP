import { readonly, ref } from 'vue'
import type { GoogleIdentityStatus } from '../../modules/identity/api/google-login'
import { refreshCsrfToken, requestJson, resetCreatorSession } from '../http/api-client'
import { usePlayer } from '../player/store'
import { resetLogtoState } from './logto-state'
import { listeningSignedIn, updateListeningIdentity } from '../player/listening-access'
import { clearListeningSession } from '../player/listening-session'

const status = ref<GoogleIdentityStatus>({ enabled: false, authenticated: false })
const loading = ref(false), loggingOut = ref(false)
let loaded = false, generation = 0
let pending: Promise<GoogleIdentityStatus> | undefined, logoutPending: Promise<void> | undefined

export const accountState = readonly(status)
export const accountLoading = readonly(loading)
export const accountLoggingOut = readonly(loggingOut)

/** All navigation surfaces share this request and the last confirmed identity. */
export function refreshAccountState(): Promise<GoogleIdentityStatus> {
  if (pending) return pending
  const version = generation
  loading.value = true
  const request = requestJson<GoogleIdentityStatus>('public/auth/google/status').then(next => {
    if (version !== generation) return status.value
    const identityChanged = loaded && (status.value.authenticated !== next.authenticated || status.value.authenticated && next.authenticated && (status.value.email !== next.email || status.value.name !== next.name))
    if (identityChanged) {
      resetCreatorSession()
      const preserved = !status.value.authenticated && next.authenticated && usePlayer().rememberListeningResume?.()
      if (!preserved || !listeningSignedIn.value) usePlayer().reset()
    }
    status.value = next
    updateListeningIdentity('account', next.authenticated)
    loaded = true
    return next
  }).finally(() => {
    if (pending === request) { pending = undefined; loading.value = false }
  })
  pending = request
  return request
}

export function ensureAccountState(): Promise<GoogleIdentityStatus> {
  return loaded ? Promise.resolve(status.value) : refreshAccountState()
}

/** Navigation is the caller's choice; never clear the local identity before confirmed logout. */
export function logoutAccount(): Promise<void> {
  if (logoutPending) return logoutPending
  const player = usePlayer()
  loggingOut.value = true
  const request = (async () => {
    await refreshCsrfToken()
    await requestJson<{ loggedOut: true }>('public/session/logout', 'POST', {})
    generation++
    clearListeningSession()
    pending = undefined
    resetCreatorSession()
    player.reset()
    status.value = { enabled: status.value.enabled, authenticated: false }
    resetLogtoState()
    updateListeningIdentity('account', false)
    loaded = true
    loading.value = false
  })().finally(() => { if (logoutPending === request) { logoutPending = undefined; loggingOut.value = false } })
  logoutPending = request
  return request
}
