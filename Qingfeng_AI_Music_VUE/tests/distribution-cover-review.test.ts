// @vitest-environment jsdom
import { reactive } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import DistributionPage from '../src/modules/distribution/DistributionPage.vue'
import DistributionDraft from '../src/modules/distribution/DistributionDraft.vue'
import type { Order } from '../src/modules/distribution/api'
import { ApiError } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
import { validResponse } from '../src/shared/http/response-contracts'

const mocks = vi.hoisted(() => {
  vi.stubEnv('VITE_DISTRIBUTION_ENABLED', 'true')
  return { request: vi.fn(), upload: vi.fn(), reviews: vi.fn(), replace: vi.fn() }
})
vi.mock('../src/shared/http/api-client', async original => ({
  ...await original<typeof import('../src/shared/http/api-client')>(),
  ensureCreator: vi.fn(), requestJson: mocks.request, uploadForm: mocks.upload,
}))
vi.mock('../src/shared/http/image-reviews', async original => ({
  ...await original<typeof import('../src/shared/http/image-reviews')>(), getImageReviews: mocks.reviews,
}))
const route = reactive({ name: 'distribution-apply', params: { id: 'one' }, query: {} })
vi.mock('vue-router', () => ({ useRoute: () => route, useRouter: () => ({ replace: mocks.replace, push: vi.fn() }) }))
const order = (): Order => ({
  id: 'one', revision: 1, payment: 'PAID', review: 'DRAFT', currency: 'USD', totalMinor: 500, platforms: [],
  recording: { workId: 'work', assetId: 'audio', title: '歌曲', version: 1, coverId: null },
  draft: { title: '歌曲', artist: '艺人', language: 'zh', genre: 'mandopop', lyricist: '', composer: '', explicit: null,
    requestedDate: '', applicant: '申请人', email: 'fixture@example.test', country: 'CN', applicantGender: 'female',
    hasArtistProfiles: false, artistProfileUrls: {}, rights: 'owned', coverRights: 'owned', recordingOwner: '申请人',
    compositionOwner: '申请人', aiUses: [], authorizationVersion: 'test' },
  cover: null, evidence: null, reviewNote: null, events: [], createdAt: '2026-12-05T00:00:00Z',
})
let wrapper: VueWrapper | undefined
let saved: Order
beforeEach(() => {
  vi.clearAllMocks()
  saved = order()
  setLocale('zh-CN')
  mocks.reviews.mockResolvedValue([])
  mocks.request.mockImplementation(async (path: string, _method: string, body?: { draft?: Order['draft'] }) => {
    if (path.endsWith('/catalog')) return { platforms: [], currency: 'USD', paymentTermsVersion: 'test', authorizationVersion: 'test' }
    if (path.endsWith('/payment')) return { order: saved, options: [] }
    if (path.endsWith('/draft')) saved = { ...saved, revision: saved.revision + 1, draft: body!.draft! }
    return saved
  })
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined; vi.useRealTimers(); vi.unstubAllGlobals() })
async function open() {
  wrapper = mount(DistributionPage, { global: { stubs: { RouterLink: true, DistributionDraft: true } } })
  await flushPromises()
  return wrapper
}

it('unlocks the form after saving the upload and polls without overwriting unsaved details', async () => {
  vi.useFakeTimers()
  let finish!: (value: Order) => void
  let progress!: (percent: number) => void
  mocks.upload.mockImplementation((_path, _body, _scope, callback) => {
    progress = callback
    return new Promise<Order>(resolve => { finish = resolve })
  })
  const page = await open()
  page.getComponent(DistributionDraft).vm.$emit('upload', 'COVER', new File(['image'], 'cover.jpg'), { x: 0, y: 0, size: 300 })
  await flushPromises()
  progress(62)
  await flushPromises()
  expect(page.getComponent(DistributionDraft).props()).toMatchObject({ busy: true, coverUploadMessage: '正在上传封面 62%' })
  saved = { ...saved, revision: 2, cover: { name: 'cover-3000x3000.jpg', width: 3000, height: 3000 } }
  mocks.reviews.mockResolvedValue([{ kind: 'DISTRIBUTION_COVER', status: 'PROCESSING' }])
  finish(saved)
  await flushPromises()
  const editor = page.getComponent(DistributionDraft)
  expect(editor.props('busy')).toBe(false)
  expect(editor.props('coverReviewMessage')).toContain('可以继续填写并提交资料')
  expect(editor.props('coverUploadMessage')).toBe('')
  editor.props('modelValue').artist = '未保存的新名称'
  mocks.reviews.mockResolvedValue([{ kind: 'DISTRIBUTION_COVER', status: 'PENDING' }])
  await vi.advanceTimersByTimeAsync(2500)
  await flushPromises()
  expect(editor.props('modelValue').artist).toBe('未保存的新名称')
  expect(editor.props('coverReviewMessage')).toContain('工作人员复核')
  editor.vm.$emit('review')
  await flushPromises()
  const submit = page.findAll('button').find(button => button.text() === '提交人工审核')!
  expect(submit.attributes('disabled')).toBeUndefined()
  await submit.trigger('click')
  await flushPromises()
  expect(mocks.replace).toHaveBeenCalledWith({ name: 'distribution-detail', params: { id: 'one' } })
})

it('restores the form after an upload error and supports another upload', async () => {
  mocks.upload.mockRejectedValueOnce(new ApiError('上传失败，请重试', 503)).mockResolvedValueOnce(order())
  const page = await open()
  const editor = page.getComponent(DistributionDraft)
  editor.vm.$emit('upload', 'COVER', new File(['image'], 'cover.jpg'))
  await flushPromises()
  expect(editor.props('busy')).toBe(false)
  expect(editor.props('coverUploadMessage')).toBe('')
  expect(page.text()).toContain('上传失败，请重试')
  editor.vm.$emit('upload', 'COVER', new File(['image'], 'cover.jpg'))
  await flushPromises()
  expect(mocks.upload).toHaveBeenCalledTimes(2)
  expect(editor.props('busy')).toBe(false)
})

it('accepts the background review status from the HTTP contract', () => {
  expect(validResponse('app/image-reviews', 'GET', [{ kind: 'DISTRIBUTION_COVER', status: 'PROCESSING' }], 200)).toBe(true)
})

it('recovers the order revision after a lost upload response while keeping unsaved fields', async () => {
  const page = await open()
  const editor = page.getComponent(DistributionDraft)
  editor.props('modelValue').artist = '保留填写的名称'
  saved = { ...saved, revision: 2, cover: { name: 'cover-3000x3000.jpg', width: 3000, height: 3000 } }
  mocks.upload.mockRejectedValue(new ApiError('请求超时，请核对上传结果', 408))
  mocks.reviews.mockResolvedValue([{ kind: 'DISTRIBUTION_COVER', status: 'PENDING' }])
  editor.vm.$emit('upload', 'COVER', new File(['image'], 'cover.jpg'))
  await flushPromises()
  expect(editor.props('order').revision).toBe(2)
  expect(editor.props('modelValue').artist).toBe('保留填写的名称')
  expect(editor.props('busy')).toBe(false)
  expect(page.text()).toContain('请求超时，请核对上传结果')
})
