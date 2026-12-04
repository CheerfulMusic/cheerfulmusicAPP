import { requestJson } from '../../shared/http/api-client'

export interface SummitArtist {
  artistId: string
  stageName: string
  avatarKey: string | null
  songs: number
}

export interface SummitArtistPage {
  artists: SummitArtist[]
  total: number
  page: number
  pageSize: number
}

export function summitArtistPage(value: unknown): number {
  if (typeof value !== 'string' || !/^[1-9]\d{0,5}$/.test(value)) return 1
  return Math.min(Number(value), 100000)
}

export function getSummitArtists(full = false, page = 1) {
  return requestJson<SummitArtistPage>(`public/summit/artists?preview=${!full}&page=${page}`)
}
