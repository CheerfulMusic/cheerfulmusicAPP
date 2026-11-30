import { apiUrl, ensureCreator, requestJson, uploadForm } from '../../../shared/http/api-client'
import { platform } from '../../../platform'
import { audioUrl } from '../../works/api/detail'
import { coverUrl } from '../../works/api/covers'

export interface PublishedSong {
  id: string
  version: number
  title: string
  hasCover: boolean
  coverVersion?: string | null
  onDiscover?: boolean
}

export interface ArtistRelease extends Omit<PublishedSong, 'hasCover'> {
  workId: string
  assetId: string
  coverId: string | null
}

export interface ArtistProfile {
  publicId: string | null
  stageName: string
  tagline: string
  avatarKey: string | null
  coverKey: string | null
  featuredReleaseId: string | null
  published: boolean
  songs: ArtistRelease[]
}

export interface PublicArtist {
  stageName: string
  tagline: string
  avatarKey: string | null
  coverKey: string | null
  featuredReleaseId: string | null
  songs: PublishedSong[]
}

export interface SongPublication {
  workId: string
  assetId: string
  coverId: string | null
  title: string
}

export interface ReleaseSelection {
  profileReady: boolean
  published: boolean
  publicId?: string | null
  stageName?: string
  song: ArtistRelease | null
  publicationPending?: boolean
  reopensSongs?: boolean
  summitWork?: boolean
}

export interface DiscoverSong {
  artistId: string
  stageName: string
  song: PublishedSong
  publishedAt: string
  genre?: string
  plays?: number
}

export interface DiscoverArtist {
  artistId: string
  stageName: string
  avatarKey: string | null
  songs: number
  plays: number
}

interface DiscoverPage {
  songs: DiscoverSong[]
  hasMore: boolean
  artists?: DiscoverArtist[]
}

export interface DiscoverShelves {
  listeningDataAvailable: boolean
  today: DiscoverSong[]
  vocal: DiscoverSong[]
  genres: Record<string, DiscoverSong[]>
  summit?: DiscoverSong[]
}

const mine = 'app/artist-profile'
const publicArtist = (id: string) => `public/artists/${encodeURIComponent(id)}`
const release = (work: string) => `${mine}/releases/${encodeURIComponent(work)}`

export function artistHomeUrl(id: string) {
  const origin = platform.kind === 'web' ? window.location.origin : new URL(apiUrl('public/system/info')).origin
  return new URL(`/artist/${encodeURIComponent(id)}`, origin).href
}

export async function getArtistProfile() {
  await ensureCreator()
  return requestJson<ArtistProfile>(mine)
}

interface HomeCustomization {
  cover?: File
  removeCover?: boolean
  featuredReleaseId?: string | null
}

export function saveArtistProfile(stageName: string, tagline: string, avatar?: File, removeAvatar = false, home?: HomeCustomization) {
  const form = new FormData()
  form.set('stageName', stageName)
  form.set('tagline', tagline)
  form.set('removeAvatar', String(removeAvatar))
  if (avatar) form.set('avatar', avatar)
  if (home) {
    if (home.featuredReleaseId !== undefined) form.set('featuredReleaseId', home.featuredReleaseId ?? '')
    form.set('removeCover', String(home.removeCover ?? false))
    if (home.cover) form.set('cover', home.cover)
  }
  return uploadForm<ArtistProfile>(mine, form)
}

export async function setArtistVisibility(published: boolean) {
  await ensureCreator()
  return requestJson<ArtistProfile>(`${mine}/visibility`, 'PUT', { published })
}

export async function getSongPublication(work: string) {
  await ensureCreator()
  return requestJson<ReleaseSelection>(release(work))
}

export async function publishSongEverywhere({ workId, ...song }: SongPublication & { stageName?: string }) {
  await ensureCreator()
  return requestJson<ReleaseSelection>(`${release(workId)}/publication`, 'PUT', song)
}

export async function completeSongPublication(workId: string) {
  await ensureCreator()
  return requestJson<ReleaseSelection>(`${release(workId)}/publication`, 'POST')
}

export async function makeSongPrivate(workId: string) {
  await ensureCreator()
  return requestJson<ReleaseSelection>(`${release(workId)}/publication`, 'DELETE')
}

export async function publishSong({ workId, ...song }: SongPublication) {
  await ensureCreator()
  return requestJson<ArtistRelease>(release(workId), 'PUT', song)
}

export async function removeSongFromArtist(work: string) {
  await ensureCreator()
  return requestJson<ArtistProfile>(release(work), 'DELETE')
}

export async function publishSongToDiscover(work: string, version: number) {
  await ensureCreator()
  return requestJson<ArtistRelease>(`${release(work)}/discover`, 'PUT', { version })
}

export async function withdrawSongFromDiscover(work: string) {
  await ensureCreator()
  return requestJson<ArtistProfile>(`${release(work)}/discover`, 'DELETE')
}

export function listDiscoverSongs(tab: 'latest' | 'featured' | 'popular', offset: number, genre: string, query: string) {
  const params = new URLSearchParams({
    featured: String(tab === 'featured'), popular: String(tab === 'popular'),
    offset: String(offset), genre, q: query,
  })
  return requestJson<DiscoverPage>(`public/discover?${params}`)
}

export async function getDiscoverShelves() {
  const result = await requestJson<DiscoverShelves | DiscoverPage>('public/discover?view=shelves')
  return 'listeningDataAvailable' in result ? result : undefined
}

export function recordDiscoverPlay(song: PublishedSong) {
  return requestJson<void>(`public/discover/songs/${encodeURIComponent(song.id)}/${song.version}/play`, 'POST')
}

export const getPublicArtist = (id: string) => requestJson<PublicArtist>(publicArtist(id))
export const ownerAvatarUrl = (key: string) => apiUrl(`${mine}/avatar/${encodeURIComponent(key)}`)
export const publicAvatarUrl = (id: string, key: string) => apiUrl(`${publicArtist(id)}/avatar/${encodeURIComponent(key)}`)
export const ownerArtistCoverUrl = (key: string) => apiUrl(`${mine}/cover/${encodeURIComponent(key)}`)
export const publicArtistCoverUrl = (id: string, key: string) => apiUrl(`${publicArtist(id)}/cover/${encodeURIComponent(key)}`)

export const publicSongPlaceholder = '/brand/share-default-cover.png'

export function publicTrack(id: string, song: PublishedSong) {
  const path = `${publicArtist(id)}/songs/${encodeURIComponent(song.id)}/${song.version}`
  const coverQuery = song.coverVersion ? `?cover=${encodeURIComponent(song.coverVersion)}` : ''
  return { id: song.id, title: song.title, cover: song.hasCover ? apiUrl(`${path}/profile-cover${coverQuery}`) : publicSongPlaceholder,
    audio: apiUrl(`${path}/profile-audio`) }
}

export function ownerTrack(song: ArtistRelease) {
  return { id: song.assetId, title: song.title, cover: coverUrl(song.workId, song.coverId),
    audio: audioUrl(song.workId, song.assetId) }
}
