// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import SongResult from '../src/modules/works/components/SongResult.vue'
import { setLocale } from '../src/shared/i18n'

vi.mock('../src/modules/distribution/api', () => ({
  distributionFormal: true, distributionPublicEntry: true, distributionServerPreview: false,
}))
vi.mock('../src/shared/identity/music-membership', () => ({ allowMusicAdjustment:async()=>true,memberMusicLocked:()=>false }))

afterEach(() => setLocale('zh-CN'))
const work = { id: 'work-a', title: '晚风', recipient: '', occasion: '', story: '', message: '', style: '',
  vocalGender: 'AUTO' as const, version: 1, createdAt: '', updatedAt: '' }
const recording = { id: 'audio-a', workId: work.id, origin: 'GENERATED' as const,
  contentType: 'audio/mpeg', byteSize: 100, createdAt: '', finalizationRequired: true }

async function result(finalized = true) {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { name: 'work', path: '/works/:id', component: { template: '<main />' } },
    { name: 'distribution', path: '/distribution', component: { template: '<main />' } },
  ] })
  await router.push('/works/work-a')
  const view = mount(SongResult, {
    props: { work, asset: finalized ? { ...recording, finalizedTitle: work.title } : recording,
      title: work.title, renameSong: vi.fn(), canRename:true, publicationAction: '发布到广场' },
    global: { plugins: [createPinia(), router], stubs: { SyncedLyrics: true, AudioPreparation: true } },
  })
  return { view, router }
}

it('allows renaming a private finalized recording, hides it on publication and restores it when private', async () => {
  const {view}=await result()
  try {
    await view.get('.song-rename-button').trigger('click')
    await Promise.resolve()
    await view.get('#result-title-input').setValue('夜色里的风')
    await view.get('.song-title-form').trigger('submit')
    expect(view.props('renameSong')).toHaveBeenCalledWith('夜色里的风')
    await view.setProps({canRename:false})
    expect(view.find('.song-rename-button').exists()).toBe(false)
    await view.setProps({canRename:true})
    expect(view.find('.song-rename-button').exists()).toBe(true)
  } finally {view.unmount()}
})

it('opens distribution for the selected recording and follows version changes', async () => {
  const { view, router } = await result()
  try {
    expect(view.get('.premium-studio-entry').text()).toBe('定制音乐')
    expect(view.get('.premium-studio-entry').element.nextElementSibling?.textContent).toBe('全球发行')
    await view.setProps({ asset: { ...recording, id: 'audio-b', finalizedTitle: work.title } })
    await view.get('a.song-distribution-entry').trigger('click')
    await vi.waitFor(() => expect(router.currentRoute.value.name).toBe('distribution'))
    expect(router.currentRoute.value.query).toEqual({ work: work.id, asset: 'audio-b' })
  } finally { view.unmount() }
})

it('keeps unfinished recordings out of distribution until finalized', async () => {
  const { view } = await result(false)
  try {
    expect(view.find('a.song-distribution-entry').exists()).toBe(false)
    expect(view.get<HTMLButtonElement>('button.song-distribution-entry').element.disabled).toBe(true)
    await view.setProps({ asset: { ...recording, finalizedTitle: work.title } })
    expect(view.find('a.song-distribution-entry').exists()).toBe(true)
  } finally { view.unmount() }
})

it('uses current publication permission and allows renaming again after returning to private', async () => {
  const { view } = await result()
  try {
    await view.get('.song-rename-button').trigger('click')
    await view.get('#result-title-input').setValue('新的歌名')
    await view.get('.song-title-form').trigger('submit')
    expect(view.props('renameSong')).toHaveBeenCalledExactlyOnceWith('新的歌名')
    await view.setProps({ canRename:false, asset: { ...recording, finalizedTitle: '新的歌名', discoverTitleLocked: true } })
    expect(view.find('.song-rename-button').exists()).toBe(false)
    await view.setProps({canRename:true})
    expect(view.find('.song-rename-button').exists()).toBe(true)
  } finally { view.unmount() }
})

it('uses translated compact copy and hides distribution for imported audio', async () => {
  setLocale('en')
  const { view } = await result()
  try {
    expect(view.get('.premium-studio-entry').text()).toBe('Custom music')
    expect(view.get('.song-distribution-entry').text()).toBe('Worldwide distribution')
    await view.setProps({ asset: { ...recording, origin: 'IMPORTED', finalizedTitle: work.title } })
    expect(view.find('.song-distribution-entry').exists()).toBe(false)
  } finally { view.unmount() }
})
