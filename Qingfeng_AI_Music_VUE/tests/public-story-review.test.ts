// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import PublicSongStory from '../src/modules/works/components/PublicSongStory.vue'
import TextReviewNotice from '../src/shared/media/TextReviewNotice.vue'

const api=vi.hoisted(()=>({read:vi.fn(),save:vi.fn()}))
vi.mock('../src/modules/works/api/detail',()=>({getPublicStory:api.read,savePublicStory:api.save}))
vi.mock('../src/shared/media/TextReviewNotice.vue',()=>({default:{props:['target','initialReview','kind'],emits:['changed'],template:'<div class="story-review"/>'}}))
let wrapper:VueWrapper
beforeEach(()=>{vi.clearAllMocks();api.read.mockResolvedValue({text:'已公开故事',reviewTarget:'private-share-id'})})
afterEach(()=>wrapper?.unmount())
async function show(){wrapper=mount(PublicSongStory,{props:{songId:'public-id'}});await wrapper.get('details').trigger('toggle');(wrapper.get('details').element as HTMLDetailsElement).open=true;await wrapper.get('details').trigger('toggle');await flushPromises()}

it('keeps public text and shows the new moderation receipt after a pending submission',async()=>{
  await show();await wrapper.get('textarea').setValue('待审故事')
  api.save.mockResolvedValue({text:'已公开故事',reviewTarget:'private-share-id',review:{kind:'SONG_STORY',status:'PROCESSING',id:'review',message:'内容已保存，正在审核。'}})
  await wrapper.get('button').trigger('click');await flushPromises()
  expect(api.save).toHaveBeenCalledExactlyOnceWith('public-id','待审故事')
  expect(wrapper.get('textarea').element.value).toBe('已公开故事')
  expect(wrapper.text()).toContain('请查看审核状态')
  expect(wrapper.getComponent(TextReviewNotice).props('initialReview')).toMatchObject({status:'PROCESSING'})
})

it('does not replace text typed while a background approval is being read',async()=>{
  await show();let finish!:(value:{text:string})=>void
  api.read.mockReturnValueOnce(new Promise(resolve=>{finish=resolve}))
  wrapper.getComponent(TextReviewNotice).vm.$emit('changed',{kind:'SONG_STORY',status:'APPROVED'})
  await wrapper.get('textarea').setValue('还没保存的新草稿')
  finish({text:'审核后公开的故事'});await flushPromises()
  expect(wrapper.get('textarea').element.value).toBe('还没保存的新草稿')
})
