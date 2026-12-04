import { computed, ref } from 'vue'

const identities = ref<Record<string, boolean>>({})
export const listeningSignedIn = computed(() => Object.values(identities.value).some(Boolean))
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
      || /^\/api\/public\/(?:artists\/[^/]+\/songs\/[^/]+\/\d+\/(?:audio|profile-audio)|discover\/songs\/[^/]+\/\d+\/audio|editorial\/uploads\/[\da-f-]+\/audio|gifts\/[A-Za-z0-9_-]{43}\/audio)$/.test(path)
      || /^\/api\/songs\/[A-Za-z0-9_-]{43}\/audio$/.test(path)
  } catch { return false }
}
