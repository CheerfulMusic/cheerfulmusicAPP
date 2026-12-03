import { ref } from 'vue'

// A long monthly period may exceed the browser's maximum timeout.
export const memberMusicLocked = ref(false)
let timer: ReturnType<typeof setTimeout> | undefined

export function updateMusicMembership(enforced: boolean, paidUntil?: string | null, onExpiry?: () => void) {
  clearTimeout(timer)
  const end = paidUntil ? Date.parse(paidUntil) : 0
  function update(fromTimer = false) {
    const remaining = end - Date.now()
    memberMusicLocked.value = enforced && !(remaining > 0)
    if (enforced && remaining > 0) {
      timer = setTimeout(() => update(true), Math.min(remaining, 2_000_000_000))
    } else if (fromTimer && enforced) {
      onExpiry?.()
    }
  }
  update()
}
