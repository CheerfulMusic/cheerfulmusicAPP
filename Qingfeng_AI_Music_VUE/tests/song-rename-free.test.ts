// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import SongResult from '../src/modules/works/components/SongResult.vue'
import { musicAccessNotice, resetMusicMembership, updateMusicMembership } from '../src/shared/identity/music-membership'
import type { TextReview } from '../src/shared/http/text-reviews'
import { usePlayer } from '../src/shared/player/store'

afterEach(()=>resetMusicMembership())
const work={id:'work-a',version:2,recipient:'',occasion:'',story:'故事',message:'',style:'民谣',title:'原歌名',vocalGender:'AUTO' as const,createdAt:'',updatedAt:''}
const asset={id:'audio-a',workId:work.id,origin:'GENERATED' as const,contentType:'audio/mpeg',byteSize:100,createdAt:'',finalizationRequired:true}
function result(finalizedTitle:string|null,locked=false,renameSong=vi.fn()) {
 updateMusicMembership(true,null)
 return mount(SongResult,{props:{work,asset:{...asset,finalizedTitle,discoverTitleLocked:locked},title:work.title,canRename:true,renameSong,publicationAction:'设为私密'},
  global:{plugins:[createPinia()],stubs:{SyncedLyrics:true,AudioPreparation:true,TextReviewNotice:true,RouterLink:true}}})
}

it.each([[null,false],['原歌名',false],['原歌名',true]] as const)('nonmembers can rename before/after finalization and publication (%s,%s)',async(title,locked)=>{
 const save=vi.fn().mockResolvedValue(undefined),view=result(title,locked,save)
 try {
  await view.get('.song-rename-button').trigger('click')
  await view.get('#result-title-input').setValue('免费新歌名')
  await view.get('.song-title-form').trigger('submit');await flushPromises()
  expect(save).toHaveBeenCalledExactlyOnceWith('免费新歌名')
  expect(musicAccessNotice.value).toBeNull()
  expect(view.text()).toContain('歌名已更新。')
 } finally {view.unmount()}
})

it('keeps the old displayed name and shows review status while moderation is pending',async()=>{
 const review:TextReview={kind:'SONG_TITLE',id:'review',status:'PENDING',message:'新内容正在审核，原内容继续显示。'}
 const view=result('原歌名',true,vi.fn().mockResolvedValue({titleReview:review}))
 try {
  await view.get('.song-rename-button').trigger('click')
  await view.get('#result-title-input').setValue('待审核歌名')
  await view.get('.song-title-form').trigger('submit');await flushPromises()
  expect(view.text()).not.toContain('歌名已更新。')
  expect(view.get('h2').text()).toBe('原歌名')
  expect(view.findComponent({name:'TextReviewNotice'}).props('initialReview')).toEqual(review)
 } finally {view.unmount()}
})

it('never applies a late save response to another selected recording',async()=>{
 let finish!:(result:{titleReview:null})=>void
 const view=result(null,false,vi.fn(()=>new Promise(resolve=>{finish=resolve})))
 try {
  await view.get('.song-rename-button').trigger('click')
  await view.get('#result-title-input').setValue('上一首歌名')
  await view.get('.song-title-form').trigger('submit')
  await view.setProps({asset:{...asset,id:'audio-b'},title:'另一首'})
  finish({titleReview:null});await flushPromises()
  expect(view.get('h2').text()).toBe('另一首')
  expect(view.text()).not.toContain('歌名已更新。')
 } finally {view.unmount()}
})

it('updates both the private recording and the matching public player entry',async()=>{
 const view=result('原歌名',true)
 const update=vi.spyOn(usePlayer(),'updateTitles')
 try {
  await view.setProps({publicSongId:'public-song',title:'公开新歌名',version:2})
  expect(update).toHaveBeenLastCalledWith(new Map([['audio-a','公开新歌名 · 版本 2'],['public-song','公开新歌名']]))
 } finally {view.unmount()}
})
