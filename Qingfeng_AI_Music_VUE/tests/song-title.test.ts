import { expect, it } from 'vitest'
import { songBaseTitle, librarySongTitle } from '../src/modules/works/model/song-title'
import type { LibraryItem } from '../src/modules/works/api/works'

it.each(['照片创作','照片生成','照片写歌'])('uses the image-inspired title instead of %s', placeholder => {
  expect(songBaseTitle(placeholder,'潮声里的晚安')).toBe('潮声里的晚安')
  expect(songBaseTitle('我自己起的名字','潮声里的晚安')).toBe('我自己起的名字')
})

it('uses the renamed finalized recording title in the library', () => {
  const item = { work:{title:'旧名字'}, audioOrigin:'GENERATED', songTitle:'模型原名', finalizedTitle:'新歌名' } as LibraryItem
  expect(librarySongTitle(item)).toBe('新歌名')
  expect(librarySongTitle({...item,finalizedTitle:null})).toBe('旧名字')
})
