import recordings from './new-york-recordings.json'
import texts from './new-york-lyrics.json'

const lyricsById: Readonly<Partial<Record<string, string>>> = texts
export const eventLyricsByAudio: ReadonlyMap<string, string | undefined> = new Map(
  recordings.map(({ audio, id }) => [audio, lyricsById[id]]),
)
