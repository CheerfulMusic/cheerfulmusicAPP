import type { EditorialTrack } from '../../../shared/http/editorial'
import { apiUrl } from '../../../shared/http/api-client'
import { publicTrack } from '../../artist/api/artist'
import type { PreviewTrack } from './tracks'

export function applyEditorialPresentation<T extends Pick<PreviewTrack, 'title' | 'cover'>>(item: EditorialTrack, track: T): T {
  const { displayTitle, coverImage } = item.ref
  if (!displayTitle && !coverImage) return track
  return {
    ...track,
    ...(displayTitle ? { title: displayTitle, authoredTitle: true } : {}),
    ...(coverImage ? { cover: apiUrl('public/editorial/banner-images/' + encodeURIComponent(coverImage)) } : {}),
  }
}

export function editorialPreviewTrack(track: EditorialTrack, legacy: readonly PreviewTrack[]): PreviewTrack {
  const matching = track.ref.source !== 'UPLOADED' && legacy.find(item => item.id === track.ref.id && (track.ref.source === 'SAMPLE'
    ? !item.publication : item.publication?.song.version === track.ref.version))
  if (matching) return applyEditorialPresentation(track, track.counts ? { ...matching, editorialCounts: track.counts } : matching)
  const song = { id: track.ref.id, version: track.ref.version, title: track.title,
    hasCover: Boolean(track.coverVersion), coverVersion: track.coverVersion }
  const trackData = track.ref.source === 'PUBLIC_RELEASE' && track.artistId
    ? publicTrack(track.artistId, song) : { id: track.ref.id, title: track.title, audio: track.audio, cover: track.cover }
  const lyrics = track.lyrics?.trim() || undefined
  const uploaded = track.ref.source === 'UPLOADED'
  const asset = 'public/editorial/uploads/' + encodeURIComponent(track.ref.id)
  const audio = uploaded ? apiUrl(asset + '/audio') : trackData.audio
  const cover = uploaded && track.coverVersion != null
    ? apiUrl(asset + '/cover?v=' + encodeURIComponent(track.coverVersion)) : trackData.cover
  return applyEditorialPresentation(track, {
    ...trackData, audio, cover, lyrics, lyricLines: lyrics ? parseEditorialLrc(lyrics) : undefined,
    editorialCounts: track.counts, editorialUpload: uploaded,
    authoredTitle: true, recipient: '', subtitle: track.artist, category: track.genre ?? '',
    style: track.genre ?? '', occasion: '', description: '', quote: '', durationSeconds: 0, filters: [], tags: [],
    ...(track.artistId ? { publication: { artistId: track.artistId, stageName: track.artist, song } } : {}),
  })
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
