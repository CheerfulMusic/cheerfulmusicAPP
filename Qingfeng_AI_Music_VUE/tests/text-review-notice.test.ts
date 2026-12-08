// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import TextReviewNotice from '../src/shared/media/TextReviewNotice.vue'
import type { TextReview } from '../src/shared/http/text-reviews'
import { validResponse } from '../src/shared/http/response-contracts'

const api=vi.hoisted(()=>({read:vi.fn(),retry:vi.fn(),appeal:vi.fn()}))
vi.mock('../src/shared/http/text-reviews',async original=>({
  ...await original<typeof import('../src/shared/http/text-reviews')>(),readTextReviews:api.read,retryTextReview:api.retry,appealTextReview:api.appeal,
}))
const processing:TextReview={kind:'ARTIST_BIO',id:'review-1',status:'PROCESSING',canRetry:true,canAppeal:false,
  message:'内容已保存，审核服务暂时异常，正在自动重试。原内容继续显示。'}
let wrapper:VueWrapper
beforeEach(()=>{
  vi.useFakeTimers();vi.clearAllMocks();api.read.mockResolvedValue([processing])
  HTMLDialogElement.prototype.showModal=function(){this.open=true}
  HTMLDialogElement.prototype.close=function(){this.open=false}
})
afterEach(()=>{wrapper?.unmount();vi.useRealTimers();vi.restoreAllMocks()})
async function show(){
  wrapper=mount(TextReviewNotice,{props:{kind:'ARTIST_BIO'},global:{stubs:{Teleport:true}}});await flushPromises()
  const details=wrapper.find('[aria-label="查看个人简介审核详情"]')
  if(details.exists()){await details.trigger('click');await flushPromises()}
}

it('retries the saved text candidate and automatically shows the subsequent staff feedback',async()=>{
  api.retry.mockResolvedValue(processing);await show()
  expect(wrapper.text()).toContain('个人简介');expect(wrapper.text()).toContain('原内容继续显示')
  await wrapper.findAll('button').find(b=>b.text()==='重试审核')!.trigger('click');await flushPromises()
  expect(api.retry).toHaveBeenCalledExactlyOnceWith('review-1')
  api.read.mockResolvedValue([{...processing,status:'APPROVED',canRetry:false,message:'内容已通过审核。',note:'已结合上下文核对。'}])
  await vi.advanceTimersByTimeAsync(5000);await flushPromises()
  expect(wrapper.text()).toContain('已结合上下文核对')
  expect(wrapper.emitted('changed')?.at(-1)?.[0]).toMatchObject({status:'APPROVED'})
})

it('offers one appeal of automatic rejection and never invites repeated appeals after a human decision',async()=>{
  api.read.mockResolvedValue([{...processing,status:'REJECTED',canRetry:false,canAppeal:true,message:'内容疑似涉及政治敏感信息，请修改或申请人工复核。'}])
  api.appeal.mockResolvedValue({...processing,status:'PENDING',canRetry:false,canAppeal:false,message:'已申请人工复核，处理结果会在这里更新。原内容继续显示。'})
  await show();await wrapper.findAll('button').find(b=>b.text()==='申请人工复核')!.trigger('click');await flushPromises()
  expect(api.appeal).toHaveBeenCalledExactlyOnceWith('review-1')
  expect(wrapper.findAll('button').map(b=>b.text())).not.toContain('申请人工复核')
  api.read.mockResolvedValue([{...processing,status:'REJECTED',canRetry:false,canAppeal:false,message:'请移除外部联系方式。',note:'请移除外部联系方式。'}])
  await vi.advanceTimersByTimeAsync(5000);await flushPromises()
  expect(wrapper.text()).toContain('请移除外部联系方式')
  expect(wrapper.findAll('button').map(b=>b.text())).not.toContain('申请人工复核')
})

it('makes read failures visible and recovers automatically without another form submission',async()=>{
  api.read.mockRejectedValueOnce(new Error('offline'));await show()
  expect(wrapper.get('[role=alert]').text()).toContain('原内容仍保留')
  await vi.advanceTimersByTimeAsync(15000);await flushPromises()
  expect(wrapper.find('[role=alert]').exists()).toBe(false)
  expect(api.retry).not.toHaveBeenCalled();expect(api.read).toHaveBeenCalledTimes(2)
})

it('does not leak a late review across songs and stops polling when the notice is removed',async()=>{
  let finish!:(rows:TextReview[])=>void
  api.read.mockReturnValueOnce(new Promise(resolve=>{finish=resolve}));await show()
  await wrapper.setProps({target:'new-song',kind:'SONG_DESCRIPTION',version:2});await flushPromises()
  finish([{...processing,message:'上一首歌曲的过期回执'}]);await flushPromises()
  expect(wrapper.text()).not.toContain('上一首歌曲的过期回执')
  wrapper.unmount();const count=api.read.mock.calls.length
  await vi.advanceTimersByTimeAsync(30000);expect(api.read).toHaveBeenCalledTimes(count)
})

it('shows an authoritative submission receipt immediately while a status read is unavailable',async()=>{
  api.read.mockRejectedValue(new Error('offline'))
  wrapper=mount(TextReviewNotice,{props:{kind:'ARTIST_BIO',initialReview:processing},global:{stubs:{Teleport:true}}});await flushPromises()
  await wrapper.get('[aria-label="查看个人简介审核详情"]').trigger('click');await flushPromises()
  expect(wrapper.get('dialog').text()).toContain('原内容继续显示')
  expect(wrapper.get('dialog').text()).toContain('上次记录')
  expect(wrapper.get('[role=alert]').text()).toContain('读取失败')
})

it('accepts metadata for all moderated image and text kinds while rejecting malformed replies',()=>{
  for(const kind of ['ARTIST_NAME','ARTIST_BIO','SONG_DESCRIPTION','ALBUM_TITLE','ALBUM_DESCRIPTION','SONG_STORY']){
    const row={...processing,kind}
    expect(validResponse('app/text-reviews?version=0','GET',[row])).toBe(true)
    expect(validResponse('app/text-reviews/review-1/retry','POST',row)).toBe(true)
  }
  expect(validResponse('app/text-reviews','GET',[{...processing,status:'UNKNOWN'}])).toBe(false)
  expect(validResponse('app/text-reviews/review-1/appeal','POST',{...processing,canAppeal:'yes'})).toBe(false)
  expect(validResponse('app/image-reviews','GET',[{kind:'ALBUM_COVER',status:'PENDING'}])).toBe(true)
})
