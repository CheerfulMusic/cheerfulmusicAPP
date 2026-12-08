import { requestJson } from './api-client'

export interface CarouselBanner {
  desktopImage?: string | null
  mobileImage?: string | null
  jump?: 'SONG' | 'URL' | null
  url?: string | null
  startsAt?: string | null
  endsAt?: string | null
}

export interface EditorialTrack {
  ref: { source: 'SAMPLE' | 'PUBLIC_RELEASE' | 'UPLOADED' | 'EVENT'; id: string; version: number; group?: 'square' | 'wide' | null; artwork?: string | null; banner?: CarouselBanner | null; displayTitle?: string | null; coverImage?: string | null }
  title: string
  artist: string
  audio: string
  cover: string
  artistId?: string | null
  coverVersion?: string | null
  genre?: string
  lyrics?: string | null
  counts?: { plays: number; likes: number } | null
}
export interface EditorialSlot { enabled: boolean; version: number; tracks: EditorialTrack[]; evaluatedAt?: string | null; nextChangeAt?: string | null }
export type EditorialPage = Record<string, EditorialSlot>

type EditorialSurface = 'home' | 'discover' | 'summit'
const last: Partial<Record<EditorialSurface | 'discover-public', EditorialPage>> = {}
const requests: Partial<Record<EditorialSurface | 'discover-public', number>> = {}

export async function requestEditorialPage(surface: EditorialSurface, publicAudience = false): Promise<EditorialPage> {
  const result = await requestJson<EditorialPage>('public/editorial?surface=' + surface + (publicAudience ? '&publicAudience=true' : ''))
  if (!result || typeof result !== 'object' || Array.isArray(result)) throw new Error('Invalid editorial response')
  return result
}

export async function loadEditorialPage(surface: EditorialSurface, publicAudience = false, onFailure?: () => void): Promise<EditorialPage> {
  const key = publicAudience ? 'discover-public' : surface
  const request = requests[key] = (requests[key] ?? 0) + 1
  try {
    const page = await requestEditorialPage(surface, publicAudience)
    if (requests[key] === request) last[key] = page
    return page
  } catch {
    // Keep the last successful placement configuration for the SPA lifetime.
    onFailure?.()
  }
  return last[key] ?? {}
}
