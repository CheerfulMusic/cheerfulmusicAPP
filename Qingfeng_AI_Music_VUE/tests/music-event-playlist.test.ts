import { afterEach, expect, it, vi } from 'vitest'
import type { DiscoverSongDetail } from '../src/modules/artist/api/discover-song'
import { getDiscoverSong } from '../src/modules/artist/api/discover-song'
import { eventPlaylistReferences, loadEventPlaylist, publishedEventPlaylist } from '../src/modules/music-events/playlist'
import { newYorkSummit } from '../src/modules/music-events/event'
import newYorkLyrics from '../src/modules/music-events/new-york-lyrics.json'

vi.mock('../src/modules/artist/api/discover-song', async importOriginal => ({
  ...await importOriginal<typeof import('../src/modules/artist/api/discover-song')>(),
  getDiscoverSong: vi.fn(),
}))
afterEach(() => vi.useRealTimers())

it('uses the published order and keeps the first-import references and original media consistent', async () => {
  const { recordings, pinnedRecordingIds } = newYorkSummit
  const { tracks: originals } = await loadEventPlaylist(recordings, pinnedRecordingIds)
  const refs = eventPlaylistReferences([...recordings].reverse(), pinnedRecordingIds)
  expect(refs.map(ref => ref.id)).toEqual(originals.map(({ track }) => track.id))
  const track = { ref: refs[1]!, title: '', artist: '', audio: '', cover: '' }
  const upload = { ref: { source: 'UPLOADED' as const, id: '29650fee-19f2-4e66-b536-0faa04e92835', version: 0 },
    title: 'Guest song', artist: 'Guest artist', audio: '', cover: '', lyrics: 'Guest lyrics' }
  const release = { enabled: true, version: 1, tracks: [track, upload, { ...track, ref: refs[0]! }] }
  const published = publishedEventPlaylist(release, originals)
  expect(published.map(item => item.track.title)).toEqual(['Crosstown at Three', 'Guest song', 'Avenue at 4 AM'])
  expect(published[0]).toEqual(originals[1])
  expect(published[1]?.track.lyrics).toBe('Guest lyrics')
  expect(published[1]?.track.audio).toContain('/public/editorial/uploads/')
  expect(publishedEventPlaylist({ ...release, tracks: [] }, originals)).toEqual([])
  expect(publishedEventPlaylist({ ...release, enabled: false }, originals)).toEqual([])
})

it('loads the summit masters with pinned tracks first and includes their covers and lyrics', async () => {
  vi.mocked(getDiscoverSong).mockClear()
  const result = await loadEventPlaylist(newYorkSummit.recordings, newYorkSummit.pinnedRecordingIds)
  expect(result.unavailable).toBe(false)
  expect(result.tracks.map(({ track }) => track.title)).toEqual([
    'Avenue at 4 AM', 'Crosstown at Three', 'Iron and Steam', 'You and Me', 'New York feel right',
    'Welcome to New York', 'I Crossed New York', 'I Come to New York',
    'Calling My Name', 'Corner of New York', 'New York, Slow Tide',
  ])
  for (const { track, durationSeconds } of result.tracks) {
    expect(track.audio).toMatch(/^\/media\/recommendations\/nyc-summit-.+-[a-f0-9]{12}-original\.mp3$/)
    expect(track.cover).toMatch(new RegExp(`^/media/recommendations/${track.id}(?:-artwork)?-[a-f0-9]{12}-cover\\.jpg$`))
    expect(track.lyrics?.split('\n').length).toBeGreaterThan(10)
    expect(durationSeconds).toBeGreaterThan(0)
  }
  expect(Object.fromEntries(result.tracks.map(({ track }) => [track.id, track.lyrics]))).toEqual(newYorkLyrics)
  expect(getDiscoverSong).not.toHaveBeenCalled()
})

it('keeps the curated recordings across midnight, in creation order, and skips an unavailable version', async () => {
  vi.useFakeTimers()
  const records = [
    { id: 'older', version: 2, createdAt: '2026-12-08T19:14:00Z' },
    { id: 'unavailable', version: 7, createdAt: '2026-12-10T03:00:00Z' },
    { id: 'newer', version: 3, createdAt: '2026-12-09T21:00:00Z' },
  ]
  vi.mocked(getDiscoverSong).mockImplementation(async (id, version): Promise<DiscoverSongDetail> => {
    if (id === 'unavailable') throw new Error('Unavailable')
    return {
      release: { artistId: 'artist', stageName: 'Guest', song: { id, version, title: id, hasCover: false }, publishedAt: '2026-12-10T02:00:00Z' },
      durationSeconds: 128,
      lyrics: '', description: '', signedIn: false, canEditDescription: false,
      likes: { count: 0, liked: false }, commentCount: 0, comments: { items: [], nextCursor: null },
    }
  })

  for (const instant of ['2026-12-10T04:59:59Z', '2026-12-10T05:00:00Z']) {
    vi.setSystemTime(new Date(instant))
    const result = await loadEventPlaylist(records)
    expect(result.tracks.map(({ track }) => [track.id, track.publication?.song.version])).toEqual([['newer', 3], ['older', 2]])
    expect(result.unavailable).toBe(true)
  }
})
