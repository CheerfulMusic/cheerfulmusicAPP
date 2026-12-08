// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ImageReviewNotice from '../src/shared/media/ImageReviewNotice.vue'
import TextReviewNotice from '../src/shared/media/TextReviewNotice.vue'
import type { ImageReview } from '../src/shared/http/image-reviews'
import type { TextReview } from '../src/shared/http/text-reviews'

const api = vi.hoisted(() => ({ images: vi.fn(), texts: vi.fn() }))
vi.mock('../src/shared/http/image-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/image-reviews')>(), readImageReviews: api.images,
}))
vi.mock('../src/shared/http/text-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/text-reviews')>(), readTextReviews: api.texts,
}))
const image: ImageReview = { kind: 'PROFILE_COVER', id: 'private-image-review', status: 'APPROVED', message: '图片已通过审核。' }
const text: TextReview = { kind: 'ARTIST_BIO', id: 'private-text-review', status: 'APPROVED', message: '内容已通过审核。' }
const wrappers: VueWrapper[] = []
function showImage() {
  const wrapper = mount(ImageReviewNotice, { props: { kind: 'PROFILE_COVER', target: 'first' }, attachTo: document.body })
  wrappers.push(wrapper); return wrapper
}
function showText() {
  const wrapper = mount(TextReviewNotice, { props: { kind: 'ARTIST_BIO', target: 'first' }, attachTo: document.body })
  wrappers.push(wrapper); return wrapper
}
beforeEach(() => {
  vi.useFakeTimers(); vi.clearAllMocks()
  api.images.mockResolvedValue([image]); api.texts.mockResolvedValue([text])
  HTMLDialogElement.prototype.showModal = function () { this.open = true }
  HTMLDialogElement.prototype.close = function () { this.open = false }
})
afterEach(() => { wrappers.splice(0).forEach(w => w.unmount()); vi.useRealTimers(); vi.restoreAllMocks() })

it('keeps saved image and text approvals quiet on initial load, refresh and remount', async () => {
  const a = showImage(), b = showText(); await flushPromises()
  expect(document.querySelector('.review-notice, .review-toast, dialog')).toBeNull()
  await a.setProps({ refreshKey: 1 }); await b.setProps({ refreshKey: 1 }); await flushPromises()
  a.unmount(); b.unmount(); showImage(); showText(); await flushPromises()
  expect(document.querySelector('.review-notice, .review-toast, dialog')).toBeNull()
})

it('keeps rejection compact, with the reason and collapsed audit information in a closable dialog', async () => {
  api.images.mockResolvedValue([{ ...image, status: 'REJECTED', message: '人工复核未通过，请更换图片。', reviewNote: '请移除外部联系方式。' }])
  const wrapper = showImage(); await flushPromises()
  expect(wrapper.text()).toContain('主页封面需要更换')
  expect(wrapper.text()).not.toContain('private-image-review')
  expect(wrapper.text()).not.toContain('外部联系方式')
  await wrapper.get('button').trigger('click'); await flushPromises()
  const dialog = document.querySelector<HTMLDialogElement>('dialog')!
  expect(dialog.open).toBe(true)
  expect(dialog.textContent).toContain('外部联系方式')
  expect(dialog.querySelector('details')?.open).toBe(false)
  expect(dialog.querySelector('details')?.textContent).toContain('private-image-review')
  dialog.dispatchEvent(new Event('cancel', { cancelable: true })); await flushPromises()
  expect(document.querySelector('dialog')).toBeNull()
  expect(wrapper.text()).toContain('主页封面需要更换')
})

it('shows one short success result after a pending decision and does not repeat it on refresh', async () => {
  api.images.mockResolvedValue([{ ...image, status: 'PENDING' }])
  api.texts.mockResolvedValue([{ ...text, status: 'PENDING' }])
  const a = showImage(), b = showText(); await flushPromises()
  api.images.mockResolvedValue([image]); api.texts.mockResolvedValue([text])
  await vi.advanceTimersByTimeAsync(5000); await flushPromises()
  expect(document.querySelectorAll('.review-toast')).toHaveLength(1)
  expect(document.querySelector('.review-toast')?.textContent).toContain('审核通过')
  expect(document.querySelector('.review-notice')).toBeNull()
  await vi.advanceTimersByTimeAsync(3200)
  expect(document.querySelector('.review-toast')).toBeNull()
  await a.setProps({ refreshKey: 1 }); await b.setProps({ refreshKey: 1 }); await flushPromises()
  expect(document.querySelector('.review-toast')).toBeNull()
})

it('never mistakes a different song approval for a decision on the previous pending song', async () => {
  api.texts.mockResolvedValue([{ ...text, status: 'PENDING' }])
  const wrapper = showText(); await flushPromises()
  api.texts.mockResolvedValue([text])
  await wrapper.setProps({ target: 'other-song' }); await flushPromises()
  expect(document.querySelector('.review-toast')).toBeNull()
  expect(document.querySelector('.review-notice')).toBeNull()
})

it('shows an uncertain state when refreshing a saved rejection fails, then recovers by read only', async () => {
  api.images.mockResolvedValue([{ ...image, status: 'REJECTED' }])
  const wrapper = showImage(); await flushPromises()
  api.images.mockRejectedValueOnce(new Error('offline'))
  await wrapper.setProps({ refreshKey: 1 }); await flushPromises()
  expect(wrapper.get('.review-notice').classes()).toContain('neutral')
  expect(wrapper.text()).toContain('状态待核对')
  expect(wrapper.text()).not.toContain('需要更换')
  api.images.mockResolvedValue([image])
  await wrapper.findAll('button').find(b => b.text() === '重试')!.trigger('click'); await flushPromises()
  expect(document.querySelector('.review-notice')).toBeNull()
})

it('opens the existing edit flow without submitting or pretending the rejected image was approved', async () => {
  api.images.mockResolvedValue([{ ...image, status: 'REJECTED' }])
  const wrapper = showImage(); await wrapper.setProps({ editable: true }); await flushPromises()
  await wrapper.get('button').trigger('click'); await flushPromises()
  const button = Array.from(document.querySelectorAll<HTMLButtonElement>('dialog button')).find(b => b.textContent === '更换图片')!
  button.click(); await flushPromises()
  expect(wrapper.emitted('edit')).toHaveLength(1)
  expect(document.querySelector('dialog')).toBeNull()
  expect(wrapper.text()).toContain('需要更换')
})
