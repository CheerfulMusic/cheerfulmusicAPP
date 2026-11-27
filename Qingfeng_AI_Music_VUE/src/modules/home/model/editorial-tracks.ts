import type { EditorialTrack } from '../../../shared/http/editorial'
import { apiUrl } from '../../../shared/http/api-client'
import { publicTrack } from '../../artist/api/artist'
import type { PreviewTrack } from './tracks'

export function editorialPreviewTrack(track: EditorialTrack, legacy: readonly PreviewTrack[]): PreviewTrack {
  const matching = track.ref.source !== 'UPLOADED' && legacy.find(item => item.id === track.ref.id && (track.ref.source === 'SAMPLE'
    ? !item.publication : item.publication?.song.version === track.ref.version))
  if (matching) return track.counts ? { ...matching, editorialCounts: track.counts } : matching
  const song = { id: track.ref.id, version: track.ref.version, title: track.title,
    hasCover: Boolean(track.coverVersion), coverVersion: track.coverVersion }
  const trackData = track.ref.source === 'PUBLIC_RELEASE' && track.artistId
    ? publicTrack(track.artistId, song) : { id: track.ref.id, title: track.title, audio: track.audio, cover: track.cover }
  const lyrics = track.lyrics?.trim() || undefined
  const audio = track.ref.source === 'UPLOADED'
    ? apiUrl('public/editorial/uploads/' + encodeURIComponent(track.ref.id) + '/audio') : trackData.audio
  return {
    ...trackData, audio, lyrics, lyricLines: lyrics ? parseEditorialLrc(lyrics) : undefined,
    editorialCounts: track.counts, editorialUpload: track.ref.source === 'UPLOADED',
    authoredTitle: true, recipient: '', subtitle: track.artist, category: track.genre ?? '',
    style: track.genre ?? '', occasion: '', description: '', quote: '', durationSeconds: 0, filters: [], tags: [],
    ...(track.artistId ? { publication: { artistId: track.artistId, stageName: track.artist, song } } : {}),
  }
}

export function parseEditorialLrc(lyrics: string) {
  const cues = new Map<number, string>()
  for (const row of lyrics.split(/\r?\n/)) {
    const stamps = [...row.matchAll(/\[(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?\]/g)]
    const text = row.slice((stamps.at(-1)?.index ?? 0) + (stamps.at(-1)?.[0].length ?? 0)).trim()
    if (!text) continue
    for (const stamp of stamps) {
      const start = Number(stamp[1]) * 60 + Number(stamp[2]) + Number('0.' + (stamp[3] ?? '0'))
      const prior = cues.get(start)
      cues.set(start, prior ? prior + '\n' + text : text)
    }
  }
  const ordered = [...cues.entries()].sort(([left], [right]) => left - right)
  return ordered.map(([start, text], index) => ({ start, end: ordered[index + 1]?.[0] ?? Number.MAX_SAFE_INTEGER, text }))
}
