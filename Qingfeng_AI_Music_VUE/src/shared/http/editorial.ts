import { requestJson } from './api-client'

export interface EditorialTrack {
  ref: { source: 'SAMPLE' | 'PUBLIC_RELEASE'; id: string; version: number; group?: 'square' | 'wide' | null; artwork?: string | null }
  title: string
  artist: string
  audio: string
  cover: string
  artistId?: string | null
  coverVersion?: string | null
  genre?: string
}
export interface EditorialSlot { enabled: boolean; version: number; tracks: EditorialTrack[] }
export type EditorialPage = Record<string, EditorialSlot>

const last: Partial<Record<'home' | 'discover', EditorialPage>> = {}

export async function loadEditorialPage(surface: 'home' | 'discover'): Promise<EditorialPage> {
  try {
    const result = await requestJson<EditorialPage>('public/editorial?surface=' + surface)
    if (result && typeof result === 'object' && !Array.isArray(result)) last[surface] = result
  } catch {
    // Keep the last successful placement configuration for the SPA lifetime.
  }
  return last[surface] ?? {}
}
