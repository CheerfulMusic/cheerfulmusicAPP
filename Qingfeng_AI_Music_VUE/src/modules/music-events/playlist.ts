import { getDiscoverSong } from '../artist/api/discover-song'
import { publicDiscoverTrack } from '../artist/model/discover-shelves'
import type { PlayableTrack } from '../../shared/player/store'
import type { EventMediaRecording, EventRecording } from './event'
import newYorkLyrics from './new-york-lyrics.json'

const eventLyrics: Readonly<Partial<Record<string, string>>> = newYorkLyrics

export interface EventTrack {
  track: PlayableTrack
  credit: string
  durationSeconds: number
}

export async function loadEventPlaylist(recordings: readonly (EventRecording | EventMediaRecording)[]) {
  // Event membership comes from the curated release references, independently of the daily charts.
  const ordered = [...recordings].sort((left, right) => Date.parse(right.createdAt) - Date.parse(left.createdAt))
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
