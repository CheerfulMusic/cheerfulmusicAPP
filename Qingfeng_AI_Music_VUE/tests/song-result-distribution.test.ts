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

async function result(finalized = true, attachTo?: HTMLElement) {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { name: 'work', path: '/works/:id', component: { template: '<main />' } },
    { name: 'distribution', path: '/distribution', component: { template: '<main />' } },
  ] })
  await router.push('/works/work-a')
  const view = mount(SongResult, {
    attachTo,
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

it('allows making private while publication prerequisites are blocked, keeping replacement disabled', async () => {
  const {view}=await result()
  try {
    await view.setProps({publicationAction:'设为私密',publicationBlocked:true,canReplacePublication:true})
    const actions=view.findAll<HTMLButtonElement>('.song-more-panel button')
    expect(actions[0]!.element.disabled).toBe(false)
    expect(actions[1]!.element.disabled).toBe(true)
    actions[0]!.element.click()
    expect(view.emitted('publish')).toHaveLength(1)
    await view.setProps({publicationBusy:true,publicationNotice:'正在设为私密…'})
    expect(actions[0]!.element.disabled).toBe(true)
    expect(actions[0]!.attributes('aria-busy')).toBe('true')
    expect(view.get('.song-actions .publication-feedback[role="status"]').text()).toBe('正在设为私密…')
    actions[0]!.element.click()
    expect(view.emitted('publish')).toHaveLength(1)
    await view.setProps({publicationBusy:false,publicationFailure:true,publicationNotice:'暂时无法更新歌曲发布状态，请重试。'})
    expect(view.get('.song-actions .publication-feedback[role="alert"]').text()).toContain('请重试')
  } finally {view.unmount()}
})

it('still blocks a new publication until its prerequisites are ready', async () => {
  const {view}=await result()
  try {
    await view.setProps({publicationAction:'发布到广场',publicationBlocked:true})
    const action=view.get<HTMLButtonElement>('.song-more-panel button')
    expect(action.element.disabled).toBe(true)
    action.element.click()
    expect(view.emitted('publish')).toBeUndefined()
    await view.setProps({publicationBlocked:false})
    action.element.click()
    expect(view.emitted('publish')).toHaveLength(1)
  } finally {view.unmount()}
})

it.each(['设为私密', '发布到广场'])('keeps the menu open through a WebKit tap on %s', async publicationAction => {
  const { view } = await result(true, document.body)
  try {
    await view.setProps({ publicationAction })
    const menu = view.get<HTMLDetailsElement>('.song-more-actions').element
    const summary = view.get<HTMLElement>('summary').element
    const action = view.get<HTMLButtonElement>('.song-more-panel button').element
    menu.open = true
    summary.focus()

    // WebKit can move focus to the surrounding card before delivering the click.
    const shouldMoveFocus = action.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    if (shouldMoveFocus) view.get<HTMLElement>('#song-result').element.focus()

    expect(menu.open).toBe(true)
    action.click()
    expect(view.emitted('publish')).toHaveLength(1)
    expect(menu.open).toBe(false)
    expect(document.activeElement).toBe(summary)
  } finally { view.unmount() }
})
