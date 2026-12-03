import { ref } from 'vue'
import { currentCreatorId, ensureCreator, requestJson } from '../http/api-client'

// A long monthly period may exceed the browser's maximum timeout.
export const memberMusicLocked = ref(false)
export const musicAccessNotice = ref<'subscription' | 'unavailable' | null>(null)
let timer: ReturnType<typeof setTimeout> | undefined
let checkedOwner: string | undefined
let membershipEndsAt: number | undefined

export function updateMusicMembership(enforced: boolean, paidUntil?: string | null, onExpiry?: () => void) {
  clearTimeout(timer)
  checkedOwner = currentCreatorId()
  const end = paidUntil ? Date.parse(paidUntil) : 0
  membershipEndsAt = enforced ? end : undefined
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

export function resetMusicMembership() {
  clearTimeout(timer)
  checkedOwner = undefined
  membershipEndsAt = undefined
  memberMusicLocked.value = false
  musicAccessNotice.value = null
}

export function promptIfMusicLocked() {
  if (checkedOwner !== currentCreatorId()) return false
  // A suspended browser tab can receive the click before its expiry timer runs.
  if (membershipEndsAt !== undefined && !(membershipEndsAt > Date.now())) memberMusicLocked.value = true
  if (!memberMusicLocked.value) return false
  musicAccessNotice.value = 'subscription'
  return true
}

export async function allowMusicAdjustment(): Promise<boolean> {
  const startingOwner = currentCreatorId()
  if (checkedOwner !== startingOwner) {
    // A result can open before the header has loaded this account's membership.
    try {
      await ensureCreator()
      const owner = currentCreatorId()
      if (startingOwner && owner !== startingOwner) return false
      const access = await requestJson<{perAudioDownload?: boolean; memberMusicUntil?: string | null}>('app/credits')
      if (owner !== currentCreatorId()) return false
      if (checkedOwner !== owner) updateMusicMembership(access.perAudioDownload === true, access.memberMusicUntil)
    } catch {
      if (!startingOwner || startingOwner === currentCreatorId()) musicAccessNotice.value = 'unavailable'
      return false
    }
  }
  return !promptIfMusicLocked()
}
