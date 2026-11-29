import type { PlayableTrack } from '../../../shared/player/store'
import type { PreviewTrack } from '../../home/model/tracks'
import type { DiscoverSong } from '../../artist/api/artist'
import { publicDiscoverTrack } from '../../artist/model/discover-shelves'

export const recommendationGenreLabels = {
  pop: { zh: '流行', en: 'Pop' },
  'global-pop': { zh: '欧美流行', en: 'Global pop' },
  folk: { zh: '民谣', en: 'Folk' },
  guofeng: { zh: '古风', en: 'Chinese traditional' },
  rock: { zh: '摇滚', en: 'Rock' },
  electronic: { zh: '电子', en: 'Electronic' },
  instrumental: { zh: '纯音乐', en: 'Instrumental' },
  'jazz-soul': { zh: '爵士与灵魂乐', en: 'Jazz & Soul' },
  house: { zh: 'House', en: 'House' },
  disco: { zh: 'Disco', en: 'Disco' },
  hiphop: { zh: '嘻哈', en: 'Hip-Hop' },
  indie: { zh: '独立', en: 'Indie' },
  other: { zh: '其他风格', en: 'Other styles' },
} as const

export type RecommendationGenre = keyof typeof recommendationGenreLabels
export interface RecommendationRow {
  track: PlayableTrack
  genre: RecommendationGenre
  stageName: string
  source: 'preview' | 'discover'
  durationSeconds?: number
}
export interface RecommendationGroup {
  genre: RecommendationGenre
  similar: boolean
  rows: RecommendationRow[]
}

/** Only musical styles qualify: occasions such as love/family are not genres. */
export function normalizeRecommendationGenre(value?: string): RecommendationGenre {
  const text = value?.trim().toLowerCase() ?? ''
  if (Object.hasOwn(recommendationGenreLabels, text)) return text as RecommendationGenre
  if (/欧美流行|西洋流行|western pop|global pop|international pop/.test(text)) return 'global-pop'
  if (/house|浩室/.test(text)) return 'house'
  if (/disco|迪斯科/.test(text)) return 'disco'
  if (/古风|国风|中國風|中国风|guofeng|chinese traditional|chinese style/.test(text)) return 'guofeng'
  if (/民谣|民謠|folk/.test(text)) return 'folk'
  if (/摇滚|搖滾|rock/.test(text)) return 'rock'
  if (/嘻哈|说唱|說唱|hip[\s-]?hop|\brap\b/.test(text)) return 'hiphop'
  if (/爵士|灵魂|靈魂|jazz|soul|r\s*(?:&|n)\s*b|rhythm and blues/.test(text)) return 'jazz-soul'
  if (/纯音乐|純音樂|轻音乐|輕音樂|instrumental|light music/.test(text)) return 'instrumental'
  if (/电子|電子|electronic|electronica|\bedm\b/.test(text)) return 'electronic'
  if (/独立|獨立|indie/.test(text)) return 'indie'
  if (/流行|\bpop\b/.test(text)) return 'pop'
  return 'other'
}

type GenreMetadata = Partial<Pick<PreviewTrack, 'genre' | 'style' | 'category'>> & { filters?: readonly string[] }

export function recommendationGenre(track?: GenreMetadata): RecommendationGenre {
  const values = [track?.genre, ...(track?.filters ?? []), track?.style, track?.category]
  return values.map(normalizeRecommendationGenre).find(genre => genre !== 'other') ?? 'other'
}

export function previewRecommendation(track: PreviewTrack): RecommendationRow {
  return {
    track,
    genre: recommendationGenre(track),
    stageName: track.publication?.stageName ?? '',
    source: track.publication ? 'discover' : 'preview',
    durationSeconds: Number.isFinite(track.durationSeconds) && track.durationSeconds > 0 ? track.durationSeconds : undefined,
  }
}

export function discoverRecommendation(song: DiscoverSong): RecommendationRow {
  return {
    track: publicDiscoverTrack(song),
    genre: normalizeRecommendationGenre(song.genre),
    stageName: song.stageName,
    source: 'discover',
  }
}

function audioIdentity(audio: string) {
  return audio.trim().split(/[?#]/, 1)[0]
}

function sameSong(a: PlayableTrack, b: PlayableTrack) {
  return a.id === b.id
    || (!!a.publication && !!b.publication && a.publication.song.id === b.publication.song.id)
    || (!!audioIdentity(a.audio) && audioIdentity(a.audio) === audioIdentity(b.audio))
}

/** Preserve the supplied ranking within each genre, with public releases first. */
export function buildSimilarGroups(
  previews: readonly PreviewTrack[],
  discoveries: readonly DiscoverSong[],
  current?: PlayableTrack | null,
  currentGenre?: string,
  editorial: readonly RecommendationRow[] = [],
): RecommendationGroup[] {
  const rows = [...discoveries.map(discoverRecommendation), ...editorial, ...previews.map(previewRecommendation)]
  const inferred = current ? rows.find(row => sameSong(row.track, current))?.genre : undefined
  const explicit = currentGenre ? normalizeRecommendationGenre(currentGenre)
    : recommendationGenre(current as (PlayableTrack & GenreMetadata) | undefined)
  const matchingGenre = explicit !== 'other' ? explicit : inferred ?? 'other'
  const groups = new Map<RecommendationGenre, RecommendationGroup>()
  const ids = new Set<string>()
  const audios = new Set<string>()
  const publications = new Set<string>()
  for (const row of rows) {
    const { track } = row
    const audio = audioIdentity(track.audio)
    const publicationId = track.publication?.song.id
    if (!audio || !track.id || (current && sameSong(track, current))) continue
    if (ids.has(track.id) || audios.has(audio) || (publicationId && publications.has(publicationId))) continue
    ids.add(track.id)
    audios.add(audio)
    if (publicationId) publications.add(publicationId)
    const group: RecommendationGroup = groups.get(row.genre) ?? {
      genre: row.genre, similar: matchingGenre !== 'other' && row.genre === matchingGenre, rows: [],
    }
    group.rows.push(row)
    groups.set(row.genre, group)
  }
  return [...groups.values()].sort((a, b) => Number(b.similar) - Number(a.similar)
    || Number(a.genre === 'other') - Number(b.genre === 'other'))
}
