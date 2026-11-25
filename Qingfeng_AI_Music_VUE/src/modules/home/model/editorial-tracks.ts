import type { EditorialTrack } from '../../../shared/http/editorial'
import { publicTrack } from '../../artist/api/artist'
import type { PreviewTrack } from './tracks'

export function editorialPreviewTrack(track: EditorialTrack, legacy: readonly PreviewTrack[]): PreviewTrack {
  const matching = legacy.find(item => item.id === track.ref.id && (track.ref.source === 'SAMPLE'
    ? !item.publication : item.publication?.song.version === track.ref.version))
  if (matching) return matching
  const song = { id: track.ref.id, version: track.ref.version, title: track.title,
    hasCover: Boolean(track.coverVersion), coverVersion: track.coverVersion }
  const trackData = track.ref.source === 'PUBLIC_RELEASE' && track.artistId
    ? publicTrack(track.artistId, song) : { id: track.ref.id, title: track.title, audio: track.audio, cover: track.cover }
  return {
    ...trackData, authoredTitle: true, recipient: '', subtitle: track.artist, category: track.genre ?? '',
    style: track.genre ?? '', occasion: '', description: '', quote: '', durationSeconds: 0, filters: [], tags: [],
    ...(track.artistId ? { publication: { artistId: track.artistId, stageName: track.artist, song } } : {}),
  }
}
