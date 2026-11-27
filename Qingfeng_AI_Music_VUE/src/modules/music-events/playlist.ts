import { getDiscoverSong } from '../artist/api/discover-song'
import { publicDiscoverTrack } from '../artist/model/discover-shelves'
import type { PlayableTrack } from '../../shared/player/store'
import type { EditorialSlot, EditorialTrack } from '../../shared/http/editorial'
import { editorialPreviewTrack } from '../home/model/editorial-tracks'
import type { EventMediaRecording, EventRecording } from './event'
import newYorkLyrics from './new-york-lyrics.json'

const eventLyrics: Readonly<Partial<Record<string, string>>> = newYorkLyrics

export interface EventTrack {
  track: PlayableTrack
  credit: string
  durationSeconds: number
}

type Recording = EventRecording | EventMediaRecording

const orderedRecordings = (recordings: readonly Recording[]) => [...recordings]
  .sort((left, right) => Date.parse(right.createdAt) - Date.parse(left.createdAt))

export function eventPlaylistReferences(recordings: readonly Recording[]): EditorialTrack['ref'][] {
  return orderedRecordings(recordings).map(recording => 'audio' in recording
    ? { source: 'SAMPLE', id: recording.id, version: 0 }
    : { source: 'PUBLIC_RELEASE', id: recording.id, version: recording.version })
}

export function publishedEventPlaylist(slot: EditorialSlot, originals: readonly EventTrack[]): EventTrack[] {
  if (!slot.enabled) return []
  return slot.tracks.map(item => {
    if (item.ref.source === 'SAMPLE') {
      const original = originals.find(({ track }) => track.id === item.ref.id)
      if (original) return original
    }
    const track = editorialPreviewTrack(item, [])
    return { track, credit: item.artist, durationSeconds: track.durationSeconds }
  })
}

export async function loadEventPlaylist(recordings: readonly Recording[]) {
  // Event membership comes from the curated release references, independently of the daily charts.
  const ordered = orderedRecordings(recordings)
  const results = await Promise.allSettled(ordered.map(async (recording): Promise<EventTrack> => {
    if ('audio' in recording) {
      const { id, title, credit, audio, cover, durationSeconds } = recording
      const lyrics = eventLyrics[id]
      return { track: { id, title, audio, cover, ...(lyrics ? { lyrics } : {}) }, credit, durationSeconds }
    }
    const { id, version } = recording
    const { release, durationSeconds } = await getDiscoverSong(id, version)
    return { track: publicDiscoverTrack(release), credit: release.stageName, durationSeconds: durationSeconds ?? 0 }
  }))
  return {
    tracks: results.flatMap(result => result.status === 'fulfilled' ? [result.value] : []),
    unavailable: results.some(result => result.status === 'rejected'),
  }
}
