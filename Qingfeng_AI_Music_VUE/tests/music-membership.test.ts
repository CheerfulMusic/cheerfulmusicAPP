import { afterEach, expect, it, vi } from 'vitest'
import { memberMusicLocked, updateMusicMembership } from '../src/shared/identity/music-membership'

afterEach(() => { updateMusicMembership(false); vi.useRealTimers() })

it('expires a paid month and accepts the renewed period', () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-01T00:00:00Z'))
  const refresh = vi.fn()
  updateMusicMembership(true, '2027-01-01T00:00:00Z', refresh)
  vi.advanceTimersByTime(31 * 86400000 - 1)
  expect(memberMusicLocked.value).toBe(false)
  expect(refresh).not.toHaveBeenCalled()
  vi.advanceTimersByTime(1)
  expect(refresh).toHaveBeenCalledTimes(1)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(true, '2027-02-01T00:00:00Z')
  expect(memberMusicLocked.value).toBe(false)
})

it('requires an active period when per-recording pricing is enabled', () => {
  updateMusicMembership(true, null)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(false)
  expect(memberMusicLocked.value).toBe(false)
})
