import type { LyricLine } from '../api/detail'
import { posterFilename } from './song-sharing'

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