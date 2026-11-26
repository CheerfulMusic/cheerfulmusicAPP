// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import AgentWorkShelf from '../src/modules/agent/components/AgentWorkShelf.vue'
import { usePlayer } from '../src/shared/player/store'
import { ApiError } from '../src/shared/http/api-client'
import type { LibraryItem } from '../src/modules/works/api/works'

const api = vi.hoisted(() => ({ list: vi.fn(), delete: vi.fn(), tasks: vi.fn(), cancel: vi.fn() }))
vi.mock('../src/modules/works/api/works', () => ({ listWorks: api.list, deleteWork: api.delete }))
vi.mock('../src/modules/works/api/detail', () => ({ listTasks: api.tasks, cancelTask: api.cancel, audioUrl: (work: string, asset: string) => `/api/app/works/${work}/audio/${asset}` }))
const row = { work: { id: 'own', title: '我的歌', updatedAt: '2026-11-26' }, status: 'COMPLETED', audioId: 'audio', audioOrigin: 'GENERATED', songTitle: null } as LibraryItem
let wrapper: VueWrapper | undefined
async function shelf(rows: LibraryItem[] = [row]) {
  api.list.mockResolvedValue(rows)
  const pinia = createPinia(); setActivePinia(pinia)
  wrapper = mount(AgentWorkShelf, { props: { refreshKey: 'first' }, global: { plugins: [pinia] }, attachTo: document.body })
  await vi.advanceTimersByTimeAsync(400); await flushPromises()
  return wrapper
}
function button(label: string) {
  const found = [...document.querySelectorAll('button')].find(el => el.textContent?.trim() === label)
  expect(found).toBeTruthy()
  return found!
}
async function click(label: string) { button(label).click(); await nextTick(); await flushPromises() }
beforeEach(() => {
  vi.clearAllMocks(); vi.useFakeTimers()
  api.delete.mockResolvedValue({ deleted: true }); api.tasks.mockResolvedValue([])
  api.cancel.mockResolvedValue({ id: 'task', status: 'CANCELLED' })
  vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function (this: HTMLDialogElement) { this.open = true })
  vi.spyOn(HTMLDialogElement.prototype, 'close').mockImplementation(function (this: HTMLDialogElement) { this.open = false })
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined; document.body.innerHTML = ''; vi.restoreAllMocks(); vi.useRealTimers() })

it('confirms deletion separately from playback and excludes deleted works from stale refreshes and the queue', async () => {
  const view = await shelf()
  const player = usePlayer(), reset = vi.spyOn(player, 'reset')
  player.selectIfEmpty({ id: 'audio', title: '我的歌', cover: '', audio: '/api/app/works/own/audio/audio' }, null)
  const other = { id: 'other', title: 'Other', cover: '', audio: '/api/app/works/other/audio/a' }
  player.setQueue([player.current!, other])
  const toggle = vi.spyOn(player, 'toggle')
  expect(view.find('button button').exists()).toBe(false)
  await click('删除作品')
  expect(api.delete).not.toHaveBeenCalled(); expect(toggle).not.toHaveBeenCalled()
  expect(document.body.textContent).toContain('请先下载')
  await click('确认删除')
  expect(api.delete).toHaveBeenCalledExactlyOnceWith('own', true)
  expect(reset).toHaveBeenCalledOnce(); expect(player.tracks).toEqual([other])
  expect(view.find('.shelf-row').exists()).toBe(false)
  expect(document.body.textContent).toContain('作品已删除')
})
it('keeps the work on delete failure and requires a new confirmation when a draft just completed', async () => {
  await shelf([{ ...row, audioId: null, status: 'LYRICS_DRAFT' }])
  api.delete.mockRejectedValueOnce(new ApiError('just completed', 409, 'WORK_DELETE_CONFIRMATION_REQUIRED'))
  await click('删除作品'); await click('确认删除')
  expect(api.delete).toHaveBeenCalledWith('own', false)
  expect(document.body.textContent).toContain('作品刚刚生成完成')
  expect(wrapper!.find('.shelf-row').exists()).toBe(true)
  await click('确认删除')
  expect(api.delete).toHaveBeenLastCalledWith('own', true)
})
it('cancels queued music without deleting the work and retains the existing audio', async () => {
  api.tasks.mockResolvedValue([{ id: 'task', status: 'QUEUED' }])
  await shelf([{ ...row, status: 'GENERATING' }])
  await click('取消创作')
  expect(api.cancel).not.toHaveBeenCalled()
  await click('确认取消创作')
  expect(api.cancel).toHaveBeenCalledExactlyOnceWith('own', 'task')
  expect(api.delete).not.toHaveBeenCalled()
  expect(wrapper!.find('.shelf-song').exists()).toBe(true)
  expect(document.body.textContent).toContain('故事和歌词已保留')
})
it.each(['RUNNING', 'SUBMITTING', 'SAVING', 'SUBMISSION_UNKNOWN'])('does not pretend to cancel a %s task', async status => {
  api.tasks.mockResolvedValue([{ id: 'task', status }])
  await shelf([{ ...row, status: 'GENERATING' }]); await click('取消创作')
  expect(document.body.textContent).toContain('暂不支持取消')
  expect(api.cancel).not.toHaveBeenCalled()
  await click('查看进度')
  expect(wrapper!.emitted('open')).toEqual([['own']])
})
it('shows a submission race error instead of a cancellation success', async () => {
  api.tasks.mockResolvedValueOnce([{ id: 'task', status: 'QUEUED' }]).mockResolvedValue([{ id: 'task', status: 'RUNNING' }])
  api.cancel.mockRejectedValueOnce(new ApiError('歌曲已开始提交，无法撤销', 409, 'TASK_ALREADY_SUBMITTED'))
  await shelf([{ ...row, status: 'GENERATING' }]); await click('取消创作'); await click('确认取消创作')
  expect(document.body.textContent).toContain('歌曲已开始提交，无法撤销')
  expect(document.body.textContent).not.toContain('排队中的创作已取消')
  expect(wrapper!.find('.shelf-row').exists()).toBe(true)
})
it('ignores an old identity deletion result after account switching', async () => {
  let finish!: (value: unknown) => void
  api.delete.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  await shelf(); await click('删除作品'); await click('确认删除')
  api.list.mockResolvedValue([{ ...row, work: { ...row.work, id: 'new-owner', title: '另一个账号' } }])
  window.dispatchEvent(new Event('qingfeng:identity-changed')); await nextTick(); await flushPromises()
  finish({ deleted: true }); await flushPromises()
  expect(document.body.textContent).toContain('另一个账号')
  expect(document.body.textContent).not.toContain('作品已删除')
})
