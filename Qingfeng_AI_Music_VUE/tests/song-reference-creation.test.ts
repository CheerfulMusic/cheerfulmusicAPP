// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter, RouterView, type RouteLocationRaw } from 'vue-router'
import DraftStudioPage from '../src/modules/studio/pages/DraftStudioPage.vue'
import { loadSongReference, songCreationRoute, type SongReference } from '../src/modules/studio/model/song-reference'
import { loadWork, saveWork } from '../src/modules/studio/api/works'
import { generateLyrics, getLyricsRequest, getUsage, submitTask } from '../src/modules/works/api/detail'
import { loadMusicCatalog, loadMusicSettings, saveMusicSettings } from '../src/modules/works/api/music-settings'
import { ApiError } from '../src/shared/http/api-client'
import { loginDialogOpen, hideLoginDialog } from '../src/shared/identity/login-dialog'

let activeCreator = 'hot-song-reference-test'

vi.mock('../src/shared/http/api-client', async importOriginal => ({
  ...await importOriginal<typeof import('../src/shared/http/api-client')>(),
  ensureCreator: async () => {},
  currentCreatorId: () => activeCreator,
}))
vi.mock('../src/shared/http/system', () => ({
  getSystemInfo: async () => ({ capabilities: { workPersistence: true, lyricsGeneration: true, quickCreation: true } }),
  usesLocalPhotoCapability: false,
}))
vi.mock('../src/shared/credits/useCredits', async () => {
  const { ref } = await import('vue')
  return { useCredits: () => ({ credits: ref(), refreshCredits: async () => {} }) }
})
vi.mock('../src/modules/studio/model/song-reference', async importOriginal => ({
  ...await importOriginal<typeof import('../src/modules/studio/model/song-reference')>(),
  loadSongReference: vi.fn(),
}))
vi.mock('../src/modules/studio/api/works', () => ({ loadWork: vi.fn(), saveWork: vi.fn() }))
vi.mock('../src/modules/works/api/music-settings', () => ({ loadMusicCatalog: vi.fn(), loadMusicSettings: vi.fn(), saveMusicSettings: vi.fn() }))
vi.mock('../src/modules/works/api/detail', () => ({
  generateLyrics: vi.fn(), getLyricsRequest: vi.fn(), getUsage: vi.fn(), submitTask: vi.fn(),
}))

const genres = [
  { id: 'pop', zh: '流行', en: 'Pop', prompt: 'pop' },
  { id: 'chinese', zh: '中国风', en: 'Chinese style', prompt: 'guofeng' },
  { id: 'electronic', zh: '电子', en: 'Electronic', prompt: 'electronic' },
]
const saved = { id: 'new-work', version: 0, createdAt: '', updatedAt: '' }

beforeEach(() => {
  activeCreator = 'hot-song-reference-test'
  Object.defineProperty(HTMLDialogElement.prototype, 'close', {
    configurable: true,
    value() { this.removeAttribute('open') },
  })
  vi.mocked(loadMusicCatalog).mockResolvedValue({
    version: 1, recipes: [], groups: [{ id: 'genre', zh: '曲风', en: 'Genre', max: 2, options: genres }],
  })
  const allowance = { active: 0, dailyRemaining: 10, dailyLimit: 10, concurrentLimit: 2, resetsAt: '2026-11-24T00:00:00+08:00' }
  vi.mocked(getUsage).mockResolvedValue({ lyrics: allowance, music: allowance })
  vi.mocked(getLyricsRequest).mockResolvedValue({ status: 'NOT_FOUND', revisionId: null, errorCode: null })
  vi.mocked(saveWork).mockImplementation(async draft => ({ ...draft, ...saved }))
  vi.mocked(generateLyrics).mockResolvedValue({
    id: 'new-lyrics', workId: saved.id, workVersion: 1, title: '新歌词', lyrics: '我的新故事',
    source: 'OPENAI', confirmed: false, createdAt: '',
  })
})

afterEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  vi.resetAllMocks()
})

async function open(route: RouteLocationRaw = '/create?mode=quick') {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/create', component: DraftStudioPage },
    { path: '/works/:id', component: { template: '<div />' } },
  ] })
  await router.push(route)
  const mountPage = () => mount(RouterView, { global: { plugins: [router] } })
  const page = mountPage()
  await flushPromises()
  return { router, page, mountPage }
}

it('preserves a draft after a save 401 and only retries it under the original creator', async () => {
  vi.mocked(saveWork).mockRejectedValueOnce(new ApiError('请求失败（401），请检查服务状态',401))
  const {page}=await open('/create?mode=custom')
  const story='登录过期前写下的故事'
  const button=(label:string)=>page.findAll('button').find(b=>b.text()===label)!
  try {
    await page.get('#inspiration-input').setValue(story)
    await page.get('form').trigger('submit');await flushPromises()
    expect(page.text()).toContain('请使用原账号重新登录后重试保存')
    expect(generateLyrics).not.toHaveBeenCalled()
    await button('重新登录').trigger('click')
    expect(loginDialogOpen.value).toBe(true)
    hideLoginDialog()
    activeCreator='different-creator'
    window.dispatchEvent(new Event('qingfeng:identity-changed'))
    await button('重试保存').trigger('click');await flushPromises()
    expect(vi.mocked(saveWork)).toHaveBeenCalledTimes(1)
    expect(page.get<HTMLTextAreaElement>('#inspiration-input').element.value).toBe(story)
    activeCreator='hot-song-reference-test'
    await button('重试保存').trigger('click');await flushPromises()
    expect(vi.mocked(saveWork)).toHaveBeenCalledTimes(2)
    expect(vi.mocked(saveWork).mock.calls[1]?.[0].story).toBe(story)
    expect(vi.mocked(saveWork).mock.calls[1]?.[2]).toBe(vi.mocked(saveWork).mock.calls[0]?.[2])
    expect(page.text()).not.toContain('请使用原账号重新登录后重试保存')
  } finally { hideLoginDialog();page.unmount() }
})

it.each(['catalog', 'settings'] as const)('retries failed %s without discarding successful reads or edited story', async failed => {
  const work = { ...saved, recipient: '', occasion: '', story: '原来的故事', message: '', style: '自动推荐', title: '', vocalGender: 'AUTO' as const }
  const preferences = { version: 1 as const, recipeId: null, choices: { genre: ['pop'] }, vocalGender: 'AUTO' as const, freeText: '保留原有音乐要求', negativeText: '' }
  vi.mocked(loadWork).mockResolvedValue(work)
  vi.mocked(loadMusicSettings).mockResolvedValue({ work, direction: { preferences, style: 'pop', negativeTags: '', summaryZh: '流行', summaryEn: 'Pop', catalogVersion: 1 } })
  const error = new ApiError('请求超时，请重试', 408)
  if (failed === 'catalog') vi.mocked(loadMusicCatalog).mockRejectedValueOnce(error)
  else vi.mocked(loadMusicSettings).mockRejectedValueOnce(error)
  const { page } = await open({ path: '/create', query: { work: work.id, mode: 'custom' } })
  try {
    expect(page.text()).toContain(failed === 'catalog' ? '音乐选项未能加载' : '草稿音乐设置未能加载')
    expect(page.text()).toContain('请求超时')
    expect(page.get<HTMLButtonElement>('.creation-primary').element.disabled).toBe(true)
    await page.get('#inspiration-input').setValue('失败以后继续写下的故事')
    await page.get('form').trigger('submit')
    expect(generateLyrics).not.toHaveBeenCalled()
    const retry = page.findAll('button').find(button => button.text() === '重试加载音乐设置')!
    await retry.trigger('click')
    await flushPromises()
    expect(page.get<HTMLTextAreaElement>('#inspiration-input').element.value).toBe('失败以后继续写下的故事')
    expect(page.get<HTMLButtonElement>('.creation-primary').element.disabled).toBe(false)
    expect(page.text()).not.toContain('未能加载')
    expect(page.findComponent({ name: 'CreationMusicChoices' }).props('modelValue')).toEqual(preferences)
    expect(loadMusicCatalog).toHaveBeenCalledTimes(failed === 'catalog' ? 2 : 1)
    expect(loadMusicSettings).toHaveBeenCalledTimes(failed === 'settings' ? 2 : 1)
  } finally { page.unmount() }
})

it('ignores an old settings response after switching to another draft', async () => {
  let finish!: (value: Awaited<ReturnType<typeof loadMusicSettings>>) => void
  const work = { ...saved, recipient: '', occasion: '', story: '旧故事', message: '', style: '自动推荐', title: '', vocalGender: 'AUTO' as const }
  vi.mocked(loadWork).mockResolvedValue(work)
  vi.mocked(loadMusicSettings).mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const { page, router } = await open({ path: '/create', query: { work: work.id, mode: 'custom' } })
  try {
    await router.push('/create?mode=custom')
    await flushPromises()
    await page.get('#inspiration-input').setValue('新草稿的故事')
    finish({ work, direction: null })
    await flushPromises()
    expect(page.get<HTMLTextAreaElement>('#inspiration-input').element.value).toBe('新草稿的故事')
    expect(page.get<HTMLButtonElement>('.creation-primary').element.disabled).toBe(false)
  } finally { page.unmount() }
})

it.each([
  { name: 'a summit draft with no genre', style: '', composing: false, expectedStyle: '自动推荐' },
  { name: 'visible IME text before compositionend', style: '独立摇滚', composing: true, expectedStyle: '独立摇滚' },
])('submits $name once with the visible story', async ({ style, composing, expectedStyle }) => {
  const work = { ...saved, recipient: '', occasion: 'New York AI Summit', story: '', message: '', style, title: '', vocalGender: 'AUTO' as const }
  vi.mocked(loadWork).mockResolvedValue(work)
  vi.mocked(loadMusicSettings).mockResolvedValue({ work, direction: null })
  vi.mocked(saveMusicSettings).mockImplementation(async () => ({ work: { ...work, ...vi.mocked(saveWork).mock.lastCall![0], version: 1 }, direction: null }))
  const { page, router } = await open({ path: '/create', query: { work: work.id, mode: 'custom' } })
  try {
    const form = page.get('form')
    const input = page.get<HTMLTextAreaElement>('#inspiration-input')
    await form.trigger('submit')
    expect(page.get('#story-validation').text()).toBe('请先写下一点创作灵感。')
    expect(saveWork).not.toHaveBeenCalled()
    const story = '第一次在纽约的街头听到这首歌'
    if (composing) await input.trigger('compositionstart')
    input.element.value = story
    await input.trigger('input')
    await form.trigger('submit')
    await flushPromises()
    expect(saveWork).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ story, style: expectedStyle }), work, expect.any(String), undefined)
    expect(generateLyrics).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.query.revision).toBe('new-lyrics')
  } finally { page.unmount() }
})

it('retains a custom language when switching from quick mode to custom composition and refreshing the draft', async () => {
  const { page, mountPage, router } = await open()
  vi.mocked(saveMusicSettings).mockImplementation(async (_id, _version, preferences) => ({
    work: { ...vi.mocked(saveWork).mock.lastCall![0], ...saved, version: 1 },
    direction: { preferences, style: '', negativeTags: '', summaryZh: '', summaryEn: '', catalogVersion: 1 },
  }))
  await page.get('#inspiration-input').setValue('用中文描述一次海边旅行')
  const picker = page.get('select[name=lyric-language]')
  expect(picker.findAll('option').map(option => option.element.value)).toEqual(['zh-CN','en','mixed','ja','ko','es','custom:'])
  await picker.setValue('custom:')
  await page.get('input[name=custom-lyric-language]').setValue('巴西葡萄牙语')
  await page.get('.creation-mode-switch button:nth-child(2)').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.query.mode).toBe('custom')
  page.unmount()
  const restored = mountPage()
  try {
    await flushPromises()
    expect(restored.get('input[name=custom-lyric-language]').element).toHaveProperty('value', '巴西葡萄牙语')
    await restored.get('form').trigger('submit')
    await flushPromises()
    expect(vi.mocked(generateLyrics).mock.lastCall?.[3]).toBe('custom:巴西葡萄牙语')
    expect(router.currentRoute.value.query.language).toBe('custom:巴西葡萄牙语')
  } finally { restored.unmount() }
})

it.each([
  ['luo-yu-de-cao-chang', '落雨的操场', 'zh-CN', 'pop', ['Verse 1', 'Verse 2', 'Chorus', 'Verse', 'Chorus']],
  ['red-guofeng', '红', 'zh-CN', 'chinese', ['Verse', 'Pre-Chorus', 'Chorus', 'Interlude', 'Pre-Chorus', 'Chorus', 'Chorus']],
  ['body-language', 'Body Language', 'en', 'electronic', ['Verse', 'Pre-Chorus', 'Chorus']],
] as const)('carries %s to an editable draft without generating on entry', async (id, title, language, genre, sections) => {
  const reference: SongReference = {
    title, language, structure: { templateId: 'CUSTOM', chorusFirst: false, customSections: [...sections] },
    preferences: { version: 1, recipeId: null, choices: { genre: [genre] }, vocalGender: 'AUTO', freeText: `Direction for ${genre}`, negativeText: '' },
  }
  vi.mocked(loadSongReference).mockResolvedValue(reference)
  vi.mocked(saveMusicSettings).mockImplementation(async () => ({
    work: { ...vi.mocked(saveWork).mock.lastCall![0], ...saved, version: 1 },
    direction: { preferences: reference.preferences, style: reference.preferences.freeText, negativeTags: '', summaryZh: '', summaryEn: '', catalogVersion: 1 },
  }))

  const { page, mountPage, router } = await open(songCreationRoute({ id }))
  expect(loadSongReference).toHaveBeenCalledExactlyOnceWith(id)
  expect(router.currentRoute.value.query).toMatchObject({ mode: 'custom', reference: id, draft: expect.any(String) })
  expect(page.get('.studio-song-reference').text()).toContain(title)
  expect(page.get('#inspiration-input').element).toHaveProperty('value', '')
  expect(page.get('[name=lyric-language]').element).toHaveProperty('value', language)
  expect(page.get('.creation-chips [aria-pressed=true]').text()).toContain(genres.find(option => option.id === genre)!.zh)
  expect(page.get('.creation-mode-switch button').attributes()).toHaveProperty('disabled')
  expect(saveWork).not.toHaveBeenCalled()
  expect(generateLyrics).not.toHaveBeenCalled()

  const story = 'A new story about opening a bookshop with an old friend'
  await page.get('#inspiration-input').setValue(story)
  page.unmount()
  const restored = mountPage()
  try {
    await flushPromises()
    expect(restored.get('#inspiration-input').element).toHaveProperty('value', story)
    expect(restored.get('.studio-song-reference').text()).toContain(title)
    expect(loadSongReference).toHaveBeenCalledTimes(1)
    await restored.get('form').trigger('submit')
    await flushPromises()
    expect(saveWork).toHaveBeenCalledTimes(1)
    expect(saveWork).toHaveBeenCalledWith(expect.objectContaining({ story, title: '', message: '' }), undefined, expect.any(String), id)
    expect(saveMusicSettings).toHaveBeenCalledExactlyOnceWith(saved.id, 0, reference.preferences)
    expect(generateLyrics).toHaveBeenCalledExactlyOnceWith(saved.id, 1, expect.any(String), language, '', undefined, reference.structure)
    expect(router.currentRoute.value.query.revision).toBe('new-lyrics')
    expect(submitTask).not.toHaveBeenCalled()
  } finally { restored.unmount() }
})

it('checks the original custom lyric request on repeated clicks and opens a late result', async () => {
  const { page, router } = await open()
  vi.mocked(saveMusicSettings).mockImplementation(async (_id, _version, preferences) => ({
    work: { ...vi.mocked(saveWork).mock.lastCall![0], ...saved, version: 1 },
    direction: { preferences, style: '', negativeTags: '', summaryZh: '', summaryEn: '', catalogVersion: 1 },
  }))
  vi.mocked(generateLyrics).mockRejectedValueOnce(new ApiError('Disconnected', 0))
  try {
    await page.get('#inspiration-input').setValue('等待结果时保留这段创作描述')
    await page.get('.creation-mode-switch button:nth-child(2)').trigger('click')
    await flushPromises()
    await page.get('form').trigger('submit')
    await flushPromises()
    const originalKey = vi.mocked(generateLyrics).mock.lastCall?.[2]
    expect(originalKey).toBeTruthy()
    expect(page.get('[role=alert]').text()).toContain('歌词结果尚未确认，请先核对原请求。')
    vi.mocked(getLyricsRequest).mockResolvedValueOnce({ status: 'UNKNOWN', revisionId: null, errorCode: 'LYRICS_PROVIDER_NETWORK_ERROR' })
    await page.get('form').trigger('submit')
    await flushPromises()
    expect(getLyricsRequest).toHaveBeenLastCalledWith(saved.id, originalKey)
    expect(generateLyrics).toHaveBeenCalledTimes(1)
    expect(page.get('[role=alert]').text()).toContain('另起一次编写')
    vi.mocked(getLyricsRequest).mockResolvedValueOnce({ status: 'SUCCEEDED', revisionId: 'late-original', errorCode: null })
    await page.findAll('button').find(button => button.text() === '核对歌词进度')!.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query.revision).toBe('late-original')
    expect(generateLyrics).toHaveBeenCalledTimes(1)
  } finally { page.unmount() }
})

it('lets the user remove a failed reference and continue with a manual story', async () => {
  vi.mocked(loadSongReference).mockRejectedValue(new Error('unavailable'))
  const { page, router } = await open(songCreationRoute({ id: 'red-guofeng' }))
  try {
    expect(page.get('.studio-song-reference').text()).toContain('参考歌曲暂时无法读取')
    expect(page.get('button[type=submit]').attributes()).toHaveProperty('disabled')
    const story = '等在旧城里的朋友'
    await page.get('#inspiration-input').setValue(story)
    const remove = page.findAll('.studio-song-reference button').find(button => button.text() === '移除参考')!
    await remove.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query.reference).toBeUndefined()
    expect(page.find('.studio-song-reference').exists()).toBe(false)
    expect(page.get('#inspiration-input').element).toHaveProperty('value', story)
    expect(saveWork).not.toHaveBeenCalled()
  } finally { page.unmount() }
})
