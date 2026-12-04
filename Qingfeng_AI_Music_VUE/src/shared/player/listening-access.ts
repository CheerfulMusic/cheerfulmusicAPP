import { computed, ref } from 'vue'

const identities = ref<Record<string, boolean>>({})
// undefined keeps provider-only callers compatible; null means the session read is still unresolved.
const session = ref<boolean | null | undefined>()
export const listeningSignedIn = computed(() => typeof session.value === 'boolean' ? session.value : Object.values(identities.value).some(Boolean))
export const listeningGuest = computed(() => session.value === null ? false : !listeningSignedIn.value)
export const listeningIdentityPending = computed(() => session.value === null && !listeningSignedIn.value)
export function beginListeningIdentity() { if (session.value === undefined) session.value = null }
export function confirmListeningIdentity(authenticated: boolean) { session.value = authenticated }
export function forgetListeningIdentity() { identities.value = {}; session.value = false }
export function updateListeningIdentity(provider: string, authenticated: boolean) {
  identities.value = { ...identities.value, [provider]: authenticated }
}
export const guestPreviewSeconds = 30
export function publicListeningAudio(value: string): boolean {
  try {
    const url = new URL(value, location.origin)
    const base = new URL(import.meta.env.VITE_API_BASE_URL || '/api', location.origin)
    if (url.origin !== location.origin && url.origin !== base.origin) return false
    const path = url.pathname
    return /^\/media\/.+\.mp3$/.test(path)
      || /^\/api\/public\/listening\/samples\/(?:recommendations\/)?[a-z0-9-]+\.mp3$/.test(path)
      || /^\/api\/public\/(?:artists\/[^/]+\/songs\/[^/]+\/\d+\/(?:audio|profile-audio)|discover\/songs\/[^/]+\/\d+\/audio|editorial\/uploads\/[\da-f-]+\/audio|gifts\/[A-Za-z0-9_-]{43}\/audio)$/.test(path)
      || /^\/api\/songs\/[A-Za-z0-9_-]{43}\/audio$/.test(path)
  } catch { return false }
}

/** Keep logical track IDs/lyrics URLs intact while sending audio requests where the session cookie lives. */
export function listeningAudioUrl(value: string): string {
  try {
    const url = new URL(value, location.origin)
    if (url.origin !== location.origin || !/^\/media\/(?:recommendations\/)?[a-z0-9-]+\.mp3$/.test(url.pathname)) return value
    const base = import.meta.env.VITE_API_BASE_URL || (import.meta.env.MODE === 'native' ? 'https://cheerfulmusic.com/api' : '/api')
    return base.replace(/\/$/, '') + '/public/listening/samples/' + url.pathname.slice('/media/'.length) + url.search
  } catch { return value }
}
