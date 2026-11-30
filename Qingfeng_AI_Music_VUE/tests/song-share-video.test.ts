import { afterEach, describe, expect, it, vi } from 'vitest'
import { chorusStart, shareVideoFilename, videoShareData } from '../src/modules/works/model/song-share-video'

describe('music video sharing', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('matches a labelled chorus to the song timeline across different line breaks', () => {
    const lyrics = '[Verse]\nTake me home\nNot today\n[Chorus 1]\nTake me home\nWhere moonlight stays\n[Outro]\nGoodbye'
    expect(chorusStart(lyrics, [
      { text: 'Take me home, not today.', start: 3, end: 10 },
      { text: 'Take me', start: 45.25, end: 46 },
      { text: 'home, where moonlight stays.', start: 46, end: 52 },
    ])).toBe(45.25)
    expect(chorusStart('Take me home\nWhere moonlight stays', [])).toBeUndefined()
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