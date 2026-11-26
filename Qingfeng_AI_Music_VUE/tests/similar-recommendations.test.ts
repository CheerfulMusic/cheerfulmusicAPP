import { describe, expect, it } from 'vitest'
import type { PreviewTrack } from '../src/modules/home/model/tracks'
import type { DiscoverSong } from '../src/modules/artist/api/artist'
import {
  buildSimilarGroups, discoverRecommendation, normalizeRecommendationGenre, recommendationGenre,
  type RecommendationRow,
} from '../src/modules/agent/model/similar-recommendations'

function preview(id: string, overrides: Partial<PreviewTrack> = {}): PreviewTrack {
  return {
    id, title: id, cover: '/cover.jpg', audio: `/media/${id}.mp3`, provenance: 'SAMPLE',
    category: '爱情', filters: ['love', 'pop'], style: '爱情主题', recipient: '', subtitle: '',
    occasion: '', description: '', quote: '', tags: [], durationSeconds: 120, ...overrides,
  }
}
function release(id: string, genre = 'folk', version = 1): DiscoverSong {
  return { artistId: 'artist-1', stageName: '公开歌手', publishedAt: '2026-11-26T10:00:00Z', genre,
    song: { id, title: `公开作品 ${id}`, version, hasCover: false } }
}

describe('similar song styles', () => {
  it.each([
    ['华语流行', 'pop'], ['Pop ballad', 'pop'], ['欧美流行', 'global-pop'], ['Global pop', 'global-pop'],
    ['温暖民谣', 'folk'], ['Acoustic folk', 'folk'], ['古风', 'guofeng'], ['Chinese traditional', 'guofeng'],
    ['独立摇滚', 'rock'], ['Indie rock', 'rock'], ['梦幻电子', 'electronic'], ['EDM', 'electronic'],
    ['R&B / Soul', 'jazz-soul'], ['RnB', 'jazz-soul'], ['Jazz', 'jazz-soul'], ['jazz-soul', 'jazz-soul'],
    ['Hip-Hop', 'hiphop'], ['说唱嘻哈', 'hiphop'], ['纯音乐', 'instrumental'], ['Light music', 'instrumental'],
    ['Deep House', 'house'], ['Disco舞曲', 'disco'], ['独立', 'indie'], ['', 'other'], ['爱情', 'other'],
  ])('normalizes %s as %s', (input, genre) => {
    expect(normalizeRecommendationGenre(input)).toBe(genre)
  })

  it('uses real genre filters instead of occasion categories and keeps specific styles', () => {
    expect(recommendationGenre(preview('love'))).toBe('pop')
    expect(recommendationGenre(preview('house', { filters: ['house', 'electronic'] }))).toBe('house')
    expect(recommendationGenre(preview('unknown', { filters: [], style: '送给朋友' }))).toBe('other')
  })
})

describe('similar recommendations', () => {
  it('adds all public songs, preserves public playback metadata and removes the five-song cap', () => {
    const songs = Array.from({ length: 12 }, (_, index) => release(String(index)))
    const groups = buildSimilarGroups([preview('sample')], songs)
    expect(groups.flatMap(group => group.rows)).toHaveLength(13)
    const row = groups[0]!.rows[0]!
    expect(row.source).toBe('discover')
    expect(row.stageName).toBe('公开歌手')
    expect(row.track.audio).toContain('/public/artists/artist-1/songs/0/1/audio')
    expect(row.track.publication).toEqual({ artistId: songs[0]!.artistId, stageName: songs[0]!.stageName, song: songs[0]!.song })
    expect(row.durationSeconds).toBeUndefined()
  })

  it('puts the current musical style first without losing other styles or repeating the current song', () => {
    const current = preview('current', { genre: '民谣' })
    const groups = buildSimilarGroups([current, preview('pop')], [release('rock', 'rock'), release('folk')], current)
    expect(groups.map(group => group.genre)).toEqual(['folk', 'rock', 'pop'])
    expect(groups.map(group => group.similar)).toEqual([true, false, false])
    expect(groups.flatMap(group => group.rows).map(row => row.track.id)).not.toContain('current')
  })

  it('uses the supplied owner work style to find similar public songs', () => {
    const owner = { id: 'own-asset', title: '我的作品', cover: '', audio: '/api/app/works/work/audio/asset' }
    const groups = buildSimilarGroups([], [release('pop', 'pop'), release('rock', 'rock')], owner, '独立摇滚')
    expect(groups[0]!.genre).toBe('rock')
    expect(groups[0]!.similar).toBe(true)
  })

  it('retains the style of a public song opened from outside the loaded recommendation pages', () => {
    const currentSong = release('outside-loaded-pages', 'folk')
    const current = discoverRecommendation(currentSong).track
    expect(current.genre).toBe('folk')
    const groups = buildSimilarGroups([preview('pop')], [release('rock', 'rock'), release('folk')], current)
    expect(groups[0]!.genre).toBe('folk')
    expect(groups[0]!.similar).toBe(true)
    expect(groups.flatMap(group => group.rows).some(row => row.track.id === current.id)).toBe(false)
  })

  it('deduplicates public/catalog ids and audio aliases, preferring the current public version', () => {
    const song = release('shared', 'electronic', 3)
    const publicRow = discoverRecommendation(song)
    const copies = [preview('shared', { title: '旧标题' }), preview('audio-copy', { audio: publicRow.track.audio + '?retry=1' }),
      preview('unique'), preview('unique-again', { audio: '/media/unique.mp3#play' })]
    const rows = buildSimilarGroups(copies, [song, song]).flatMap(group => group.rows)
    expect(rows).toHaveLength(2)
    expect(rows[0]!.track.title).toBe(song.song.title)
    expect(rows[0]!.track.publication?.song.version).toBe(3)
    expect(rows[1]!.durationSeconds).toBe(120)
  })

  it('excludes the current public song by publication id and by audio even with a different player id', () => {
    const song = release('current')
    const current = { ...discoverRecommendation(song).track, id: 'player-alias' }
    expect(buildSimilarGroups([], [song], current)).toEqual([])
    expect(buildSimilarGroups([preview('alias', { audio: current.audio })], [], current)).toEqual([])
  })

  it('includes editorial Discover tracks, deduplicating catalog aliases and preferring public releases', () => {
    const song = release('published', 'rock', 2)
    const editorial: RecommendationRow[] = ['published', 'bicycle-weather', 'jazz-only'].map(id => ({
      track: preview(id), genre: id === 'jazz-only' ? 'jazz-soul' : 'rock', stageName: '', source: 'preview',
    }))
    const previews = [preview('bicycle-weather'), preview('jazz-alias', { audio: editorial[2]!.track.audio + '?retry=1' }), preview('pop-only')]
    const groups = buildSimilarGroups(previews, [song], undefined, undefined, editorial)
    const rows = groups.flatMap(group => group.rows)
    expect(rows.map(row => row.track.id)).toEqual(['published', 'bicycle-weather', 'jazz-only', 'pop-only'])
    expect(rows[0]!.track.publication?.song.version).toBe(2)
    expect(rows[1]).toBe(editorial[1])
    expect(groups.map(group => group.genre)).toEqual(['rock', 'jazz-soul', 'pop'])
  })

  it('excludes the current editorial track and prioritizes other tracks in its genre', () => {
    const editorial: RecommendationRow[] = ['rock-current', 'rock-other'].map(id => ({
      track: preview(id, { genre: undefined, filters: [] }), genre: 'rock', stageName: '', source: 'preview',
    }))
    const groups = buildSimilarGroups([preview('pop')], [release('folk')], editorial[0]!.track, undefined, editorial)
    expect(groups[0]!.genre).toBe('rock')
    expect(groups[0]!.similar).toBe(true)
    expect(groups[0]!.rows.map(row => row.track.id)).toEqual(['rock-other'])
  })

  it('keeps unknown styles last without claiming they are similar, skips unplayable rows and does not mutate input', () => {
    const previews = [preview('unknown', { filters: [], style: '', genre: '', category: '' }), preview('valid'), preview('empty', { audio: ' ' })]
    const original = JSON.stringify(previews)
    const groups = buildSimilarGroups(previews, [], previews[0])
    expect(groups.map(group => group.genre)).toEqual(['pop'])
    const all = buildSimilarGroups(previews, [])
    expect(all.map(group => group.genre)).toEqual(['pop', 'other'])
    expect(all.every(group => !group.similar)).toBe(true)
    expect(JSON.stringify(previews)).toBe(original)
    expect(buildSimilarGroups([], [])).toEqual([])
  })
})
