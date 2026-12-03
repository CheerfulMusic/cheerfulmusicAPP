import type { LyricLine } from '../api/detail'
import { posterFilename } from './song-sharing'

export interface ShareVideoReadiness {
  context: string
  phase: 'preparing' | 'download-ready' | 'file-ready' | 'failed'
  filePhase: 'idle' | 'loading' | 'ready' | 'unavailable'
  downloadReady: boolean
  canHandoff: boolean
}

export const shareExcerptSeconds = 15

function lyricKey(text: string) {
  return text.normalize('NFKC').toLocaleLowerCase('en').replace(/[^\p{L}\p{N}]/gu, '')
}

const section = /^\s*(?:\[([^[]+)\]|【([^【]+)】|((?:副歌|主歌|桥段|前奏|尾奏|间奏|chorus|verse|pre[- ]?chorus|bridge|intro|outro|instrumental|interlude|hook)(?:\s*\d+)?))\s*[:：]?\s*$/i
const chorus = /^(?:副歌|chorus|hook)(?:\s*\d+)?$/i

export function chorusStart(lyrics: string, timed: readonly LyricLine[]): number | undefined {
  const phrases: string[] = []
  let chorusSection = false
  for (const line of lyrics.split(/\r?\n/)) {
    const tag = section.exec(line)
    if (tag) {
      if (phrases.length >= 2) break
      phrases.length = 0
      chorusSection = chorus.test((tag[1] ?? tag[2] ?? tag[3]).trim())
    } else if (chorusSection && lyricKey(line)) {
      phrases.push(lyricKey(line))
    }
  }
  if (phrases.length < 2) return undefined
  const cue = phrases.slice(0, 2).join('')
  for (let index = 0; index < timed.length; index++) {
    const first = timed[index]
    if (!Number.isFinite(first.start) || first.start < 0) continue
    const opening = lyricKey(first.text)
    if (!opening || !(cue.startsWith(opening) || opening.startsWith(cue))) continue
    let combined = opening
    for (const next of timed.slice(index + 1, index + 10)) {
      if (combined.length >= cue.length) break
      if (next.start > first.start + 15) break
      combined += lyricKey(next.text)
    }
    if (combined.startsWith(cue)) return first.start
  }
}

export function preferredShareExcerpt(lyrics: string, timed: readonly LyricLine[]): number | undefined {
  const labelledChorus = chorusStart(lyrics, timed)
  if (labelledChorus !== undefined) return labelledChorus

  const firstStarts = new Map<string, number>()
  const phrases = timed.map(line => lyricKey(line.text))
  let repeatedStart: number | undefined
  for (let index = 0; index + 1 < timed.length; index++) {
    const start = timed[index]!.start
    const nextStart = timed[index + 1]!.start
    const opening = phrases[index]!
    const following = phrases[index + 1]!
    if (!Number.isFinite(start) || start < 0 || !Number.isFinite(nextStart)
      || nextStart <= start || nextStart - start > shareExcerptSeconds) continue
    if (!opening || !following || opening === following || opening.length + following.length < 6) continue

    // Two different lines repeated in a later excerpt are stronger evidence than an isolated repeat.
    const pair = `${opening}:${following}`
    const firstStart = firstStarts.get(pair)
    if (firstStart === undefined) firstStarts.set(pair, start)
    else if (start - firstStart >= shareExcerptSeconds) repeatedStart = Math.min(repeatedStart ?? firstStart, firstStart)
  }
  return repeatedStart
}

export function shareVideoFilename(title: string) {
  return posterFilename(title).replace(/-poster\.png$/, '-music-video.mp4')
}

export function videoShareData(file: File | undefined, title: string, address: string, story: boolean): ShareData | undefined {
  if (!file || file.type !== 'video/mp4' || !file.size || typeof navigator.share !== 'function') return
  const files = { files: [file] }
  const linked = { ...files, title, url: address }
  try {
    if (!story && address && navigator.canShare?.(linked)) return linked
    if (navigator.canShare?.(files)) return files
  } catch { /* The video and link are still available separately. */ }
}
