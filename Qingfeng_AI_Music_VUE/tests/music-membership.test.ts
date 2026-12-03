// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import SongResult from '../src/modules/works/components/SongResult.vue'
import * as recordings from '../src/modules/works/api/detail'
import * as client from '../src/shared/http/api-client'
import MusicMembershipDialog from '../src/shared/identity/MusicMembershipDialog.vue'
import { allowMusicAdjustment, memberMusicLocked, musicAccessNotice, resetMusicMembership, updateMusicMembership } from '../src/shared/identity/music-membership'
import { usePlayer } from '../src/shared/player/store'

afterEach(() => { resetMusicMembership(); vi.restoreAllMocks(); vi.useRealTimers() })

it('expires a paid month and accepts the renewed period', () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-01T00:00:00Z'))
  const refresh = vi.fn()
  updateMusicMembership(true, '2027-01-01T00:00:00Z', refresh)
  vi.advanceTimersByTime(31 * 86400000 - 1)
  expect(memberMusicLocked.value).toBe(false)
  expect(refresh).not.toHaveBeenCalled()
  vi.advanceTimersByTime(1)
  expect(refresh).toHaveBeenCalledTimes(1)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(true, '2027-02-01T00:00:00Z')
  expect(memberMusicLocked.value).toBe(false)
})

it('requires an active period when per-recording pricing is enabled', () => {
  updateMusicMembership(true, null)
  expect(memberMusicLocked.value).toBe(true)
  updateMusicMembership(false)
  expect(memberMusicLocked.value).toBe(false)
})

it('checks the expiry at click time after a suspended tab resumes', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-01T12:00:00Z'))
  updateMusicMembership(true, '2026-12-01T13:00:00Z')
  vi.setSystemTime(new Date('2026-12-01T14:00:00Z'))
  expect(await allowMusicAdjustment()).toBe(false)
  expect(musicAccessNotice.value).toBe('subscription')
})

it('lets a nonmember play, finalize and publish, and prompts only on a protected action', async () => {
  updateMusicMembership(true, null)
  vi.spyOn(recordings,'getPlaybackLyrics').mockResolvedValue({status:'NOT_REQUESTED',text:'窗外的风',lines:[],canSync:false})
  const request = vi.spyOn(client,'requestJson')
  const pinia = createPinia()
  const play = vi.spyOn(usePlayer(pinia), 'toggle').mockResolvedValue()
  const work = { id: 'work-a', title: '晚风', recipient: '', occasion: '', story: '', message: '', style: '',
    vocalGender: 'AUTO' as const, version: 1, createdAt: '', updatedAt: '' }
  const asset = { id: 'version-a', workId: work.id, origin: 'GENERATED' as const, contentType: 'audio/mpeg',
    byteSize: 100, createdAt: '', finalizationRequired: true }
  const view = mount(SongResult, {
    props: { work, asset, title: work.title, renameSong: vi.fn(), publicationAction: '发布到广场', finalizeReady: true },
    global: { plugins: [pinia] },
  })
  try {
    await flushPromises()
    const button = (label:string) => view.findAll<HTMLButtonElement>('button').find(item => item.text() === label)!
    const preview = view.get<HTMLButtonElement>('button[aria-label="试听歌曲"]')
    expect(preview.element.disabled).toBe(false)
    await preview.trigger('click')
    expect(play).toHaveBeenCalledWith(expect.objectContaining({ id: asset.id, audio: recordings.audioUrl(work.id, asset.id) }))
    await button('确认定稿').trigger('click')
    expect(view.emitted('finalize')).toHaveLength(1)
    expect(musicAccessNotice.value).toBeNull()
    expect(view.find('details.song-more-actions').exists()).toBe(false)
    for (const label of ['调整音乐', '调整歌词', '下载']) {
      musicAccessNotice.value = null
      expect(button(label).element.disabled).toBe(false)
      await button(label).trigger('click')
      expect(musicAccessNotice.value).toBe('subscription')
    }
    expect(view.emitted('edit')).toBeUndefined()
    expect(view.emitted('regenerate')).toBeUndefined()
    expect(request).not.toHaveBeenCalled()
    musicAccessNotice.value = null
    await view.setProps({asset:{...asset,finalizedTitle:'晚风'}})
    await button('发布到广场').trigger('click')
    expect(view.emitted('publish')).toHaveLength(1)
    expect(musicAccessNotice.value).toBeNull()
    expect(view.text()).not.toContain('制作 MV')
    updateMusicMembership(true,new Date(Date.now()+86400000).toISOString())
    await button('在新版草稿中调整歌词').trigger('click')
    expect(view.emitted('regenerate')).toHaveLength(1)
    await view.setProps({asset})
    await button('调整音乐').trigger('click')
    await button('调整歌词').trigger('click')
    expect(view.emitted('regenerate')).toHaveLength(2)
    expect(view.emitted('edit')).toHaveLength(1)
    expect(musicAccessNotice.value).toBeNull()
  } finally {
    view.unmount()
  }
})

it('checks the current account before opening an editor when membership has not loaded', async () => {
  let owner='old'
  vi.spyOn(client,'currentCreatorId').mockImplementation(()=>owner)
  vi.spyOn(client,'ensureCreator').mockResolvedValue()
  const request=vi.spyOn(client,'requestJson').mockResolvedValue({perAudioDownload:true,memberMusicUntil:null})
  updateMusicMembership(true,new Date(Date.now()+86400000).toISOString())
  owner='new'
  expect(await allowMusicAdjustment()).toBe(false)
  expect(request).toHaveBeenCalledWith('app/credits')
  expect(musicAccessNotice.value).toBe('subscription')
  resetMusicMembership()
  request.mockRejectedValue(new Error('offline'))
  expect(await allowMusicAdjustment()).toBe(false)
  expect(musicAccessNotice.value).toBe('unavailable')
})

it('opens the recharge route only after the user chooses to subscribe', async () => {
  const page={template:'<main />'}
  const router=createRouter({history:createMemoryHistory(),routes:[{path:'/works/a',component:page},{path:'/recharge',component:page}]})
  await router.push('/works/a')
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value:function(this:HTMLDialogElement){this.open=true}})
  Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value:function(this:HTMLDialogElement){this.open=false;this.dispatchEvent(new Event('close'))}})
  musicAccessNotice.value='subscription'
  const modal=mount(MusicMembershipDialog,{global:{plugins:[router]}})
  expect(modal.get('dialog').element.open).toBe(true)
  await modal.get('button').trigger('click')
  expect(musicAccessNotice.value).toBeNull()
  expect(router.currentRoute.value.path).toBe('/works/a')
  modal.unmount()
  musicAccessNotice.value='subscription'
  const confirmed=mount(MusicMembershipDialog,{global:{plugins:[router]}})
  await confirmed.get('a').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.path).toBe('/recharge')
  confirmed.unmount()
})
