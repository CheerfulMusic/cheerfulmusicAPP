import type { AudioAsset } from '../api/detail'
import type { MusicPreferences } from '../api/music-settings'

export function awaitingFinalization(asset?: AudioAsset | null) {
  return asset?.origin === 'GENERATED' && !!asset.finalizationRequired && !asset.finalizedTitle
}

export interface ContinuationDraft {
  lyrics: string
  preferences?: MusicPreferences
}

function draftKey(owner: string, work: string, asset: string) {
  return `qingfeng.song-continuation:${owner}:${work}:${asset}`
}

export function readContinuation(owner: string, work: string, asset: string): ContinuationDraft | undefined {
  try {
    const draft = JSON.parse(localStorage.getItem(draftKey(owner, work, asset)) || 'null')
    if (draft && typeof draft.lyrics === 'string' && draft.lyrics.length <= 12000) return draft
  } catch { /* Local storage is optional. */ }
}

export function saveContinuation(owner: string, work: string, asset: string, draft?: ContinuationDraft) {
  try {
    const key = draftKey(owner, work, asset)
    if (draft) localStorage.setItem(key, JSON.stringify(draft))
    else localStorage.removeItem(key)
  } catch { /* Keep the editor and generation available without local storage. */ }
}
