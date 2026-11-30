import { afterEach, describe, expect, it, vi } from 'vitest'
import { chorusStart, preferredShareExcerpt, shareVideoFilename, videoShareData } from '../src/modules/works/model/song-share-video'

describe('music video sharing', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('matches a labelled chorus to the song timeline across different line breaks', () => {
    const lyrics = '[Verse]\nTake me home\nNot today\n[Chorus 1]\nTake me home\nWhere moonlight stays\n[Outro]\nGoodbye'
    const timeline = [
      { text: 'Take me home, not today.', start: 3, end: 10 },
      { text: 'This is a repeated verse', start: 12, end: 15 },
      { text: 'That has another line', start: 15, end: 19 },
      { text: 'This is a repeated verse', start: 32, end: 35 },
      { text: 'That has another line', start: 35, end: 39 },
      { text: 'Take me', start: 45.25, end: 46 },
      { text: 'home, where moonlight stays.', start: 46, end: 52 },
    ]
    expect(chorusStart(lyrics, timeline)).toBe(45.25)
    expect(preferredShareExcerpt(lyrics, timeline)).toBe(45.25)
    expect(chorusStart('Take me home\nWhere moonlight stays', [])).toBeUndefined()
  })

  it('uses a repeated two-line refrain when there is no labelled chorus', () => {
    const timeline = [
      { text: 'The streets are quiet.', start: 4, end: 8 },
      { text: 'Moonlight takes me home.', start: 25, end: 29 },
      { text: 'I still hear your voice.', start: 29, end: 34 },
      { text: 'One window stays lit.', start: 37, end: 41 },
      { text: 'MOONLIGHT takes me home!', start: 49, end: 52 },
      { text: 'I still hear your voice', start: 52, end: 56 },
    ]
    expect(preferredShareExcerpt('', timeline)).toBe(25)
  })

  it('leaves the cue unknown for unsynced, unique, or instrumental tracks', () => {
    expect(preferredShareExcerpt('[Chorus]\nMoonlight takes me home\nI still hear your voice', [])).toBeUndefined()
    expect(preferredShareExcerpt('[Instrumental]', [])).toBeUndefined()
    expect(preferredShareExcerpt('', [
      { text: 'Moonlight takes me home', start: 4, end: 8 },
      { text: 'One window stays lit', start: 8, end: 10 },
      { text: 'Moonlight takes me home', start: 35, end: 39 },
      { text: 'I still hear your voice', start: 39, end: 42 },
    ])).toBeUndefined()
  })

  it('keeps the video file when sharing with a link or when the target needs file-only handoff', () => {
    const file = new File(['signed fixture'], shareVideoFilename('Hello'), { type: 'video/mp4' })
    const url = 'https://cheerfulmusic.com/s/example'
    vi.stubGlobal('navigator', { share: vi.fn(), canShare: () => true })
    expect(videoShareData(file, 'Hello', url, false)).toEqual({ title: 'Hello', url, files: [file] })
    expect(videoShareData(file, 'Hello', url, true)).toEqual({ files: [file] })
    vi.stubGlobal('navigator', { share: vi.fn(), canShare: (data: ShareData) => !data.url })
    expect(videoShareData(file, 'Hello', url, false)).toEqual({ files: [file] })
    expect(videoShareData(new File(['x'], 'fake.txt'), 'Hello', url, false)).toBeUndefined()
  })
})
