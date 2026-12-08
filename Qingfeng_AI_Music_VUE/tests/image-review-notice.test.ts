// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import ImageReviewNotice from '../src/shared/media/ImageReviewNotice.vue'
import type { ImageReview } from '../src/shared/http/image-reviews'

const api = vi.hoisted(() => ({ read: vi.fn(), retry: vi.fn(), appeal: vi.fn() }))
vi.mock('../src/shared/http/image-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/image-reviews')>(),
  readImageReviews: api.read, retryImageReview: api.retry, appealImageReview: api.appeal,
}))
const rejected: ImageReview = { id: 'review-1', kind: 'SONG_COVER', status: 'REJECTED', reasonCode: 'POLITICS',
  message: '封面疑似涉及政治敏感元素，未通过自动审核。', canAppeal: true, canRetry: false }
let wrapper: VueWrapper
async function show() {
  wrapper = mount(ImageReviewNotice, { props: { kind: 'SONG_COVER', target: 'work-1' }, global: { stubs: { Teleport: true } } })
  await flushPromises()
  const details = wrapper.find('[aria-label="查看封面审核详情"]')
  if (details.exists()) { await details.trigger('click'); await flushPromises() }
}
beforeEach(() => {
  vi.useFakeTimers(); vi.clearAllMocks(); api.read.mockResolvedValue([rejected])
  HTMLDialogElement.prototype.showModal = function () { this.open = true }
  HTMLDialogElement.prototype.close = function () { this.open = false }
})
afterEach(() => { wrapper?.unmount(); vi.useRealTimers(); vi.restoreAllMocks() })

it('explains rejection without claiming the song or existing cover was removed', async () => {
  await show()
  expect(wrapper.text()).toContain('政治敏感元素')
  expect(wrapper.text()).toContain('review-1')
  expect(wrapper.findAll('button').map(b => b.text())).toContain('申请人工复核')
})
it('appeals the saved candidate once and shows the human decision after a read', async () => {
  const pending = { ...rejected, status: 'PENDING', canAppeal: false, message: '已申请人工复核，当前图片继续显示。' } as ImageReview
  api.appeal.mockResolvedValue(pending)
  await show()
  await wrapper.findAll('button').find(b => b.text() === '申请人工复核')!.trigger('click'); await flushPromises()
  expect(api.appeal).toHaveBeenCalledExactlyOnceWith('review-1')
  expect(wrapper.text()).toContain('已申请人工复核')
  expect(wrapper.findAll('button').map(b => b.text())).not.toContain('申请人工复核')
  api.read.mockResolvedValue([{ ...pending, status: 'APPROVED', message: '图片已通过审核。', reviewNote: '已结合歌曲背景复核，可以使用。' }])
  await vi.advanceTimersByTimeAsync(5000); await flushPromises()
  expect(wrapper.text()).toContain('图片已通过审核')
  expect(wrapper.text()).toContain('已结合歌曲背景复核')
  expect(wrapper.emitted('changed')?.at(-1)?.[0]).toMatchObject({ status: 'APPROVED' })
})
it('retries the existing review without uploading the picture or manufacturing approval', async () => {
  const processing: ImageReview = { ...rejected, status: 'PROCESSING', reasonCode: 'SERVICE_UNAVAILABLE', canAppeal: false,
    canRetry: true, message: '审核服务暂时异常，正在自动重试。当前图片继续显示。' }
  api.read.mockResolvedValue([processing]); api.retry.mockResolvedValue(processing)
  await show()
  await wrapper.findAll('button').find(b => b.text() === '重试审核')!.trigger('click'); await flushPromises()
  expect(api.retry).toHaveBeenCalledExactlyOnceWith('review-1')
  expect(wrapper.text()).toContain('正在自动重试')
  expect(wrapper.text()).not.toContain('审核通过')
  expect(api.appeal).not.toHaveBeenCalled()
})
it('reports a failed status read and offers a working refresh', async () => {
  api.read.mockRejectedValueOnce(new Error('offline'))
  await show()
  expect(wrapper.get('[role=alert]').text()).toContain('原图片仍保留')
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.find('[role=alert]').exists()).toBe(false)
  expect(wrapper.text()).toContain('政治敏感元素')
})
it('discards a previous song response and cancels polling on unmount', async () => {
  let finish!: (value: ImageReview[]) => void
  api.read.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  await show(); await wrapper.setProps({ target: 'work-2' }); await flushPromises()
  finish([{ ...rejected, message: '上一首歌的过期结果' }]); await flushPromises(); await nextTick()
  expect(wrapper.text()).not.toContain('上一首歌的过期结果')
  wrapper.unmount(); const calls = api.read.mock.calls.length
  await vi.advanceTimersByTimeAsync(30000)
  expect(api.read).toHaveBeenCalledTimes(calls)
})
it('does not offer another appeal when the original rejected picture was not retained', async () => {
  api.read.mockResolvedValue([{ ...rejected, canAppeal: false }]); await show()
  expect(wrapper.text()).toContain('请重新选择并上传图片')
  expect(wrapper.findAll('button').map(b => b.text())).not.toContain('申请人工复核')
})
