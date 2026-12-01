import type { DiscoverShelves } from '../../artist/api/artist'
import { discoverJazzRows, discoverRockRows } from '../../artist/model/discover-genre-tracks'
import { publicDiscoverTrack, withDiscoverPreviewCover, type DiscoverShelfTrack } from '../../artist/model/discover-shelves'
import type { EditorialPage } from '../../../shared/http/editorial'
import { t } from '../../../shared/i18n'
import { editorialPreviewTrack } from './editorial-tracks'
import type { PreviewPlaylist } from './playlists'
import type { PreviewTrack } from './tracks'

export const inspirationGenres = [
  { id: 'rock', filter: 'rock', title: '独立摇滚', subtitle: 'INDIE ROCK', curated: discoverRockRows },
  { id: 'jazz-soul', filter: 'jazz', title: '爵士与灵魂乐', subtitle: 'JAZZ & SOUL', curated: discoverJazzRows },
] as const

function asPreview({ track, stageName, durationSeconds }: DiscoverShelfTrack, title: string, filter: string): PreviewTrack {
  return {
    ...track, authoredTitle: true, recipient: '', subtitle: stageName,
    category: t(title), style: title, occasion: '', description: '', quote: '',
    durationSeconds: durationSeconds ?? 0, filters: [filter], tags: [],
  }
}

export function discoverInspirationPlaylists(
  placements: EditorialPage,
  shelves: DiscoverShelves | undefined,
  admitted: boolean,
  samples: PreviewTrack[],
): PreviewPlaylist[] {
  return inspirationGenres.flatMap(({ id, filter, title, subtitle, curated }) => {
    const slot = placements['discover.genre.' + id]
    const publicTracks = (shelves?.genres[id] ?? []).map(song =>
      asPreview({ track: publicDiscoverTrack(song), stageName: song.stageName }, title, filter))
    const fallback = [
      ...(admitted ? curated.map(row => asPreview(row, title, filter)) : []),
      ...publicTracks,
      ...samples.filter(track => track.filters.includes(filter)),
    ]
    const tracks = slot
      ? slot.enabled
        ? slot.tracks.map(item => withDiscoverPreviewCover(editorialPreviewTrack(item, fallback), !!item.ref.coverImage))
        : []
      : fallback
    const ids = new Set<string>()
    const unique = tracks.filter(track => {
      if (ids.has(track.id)) return false
      ids.add(track.id)
      return true
    })
    return unique.length ? [{ id, title: t(title), subtitle, cover: unique[0]!.cover, tracks: unique }] : []
  })
}
