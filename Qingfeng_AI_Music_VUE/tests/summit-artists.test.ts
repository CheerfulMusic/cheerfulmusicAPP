// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { setLocale } from '../src/shared/i18n'
import EventArtists from '../src/modules/music-events/EventArtists.vue'
import { getSummitArtists, summitArtistPage, type SummitArtistPage } from '../src/modules/music-events/artists'

vi.mock('../src/modules/music-events/artists', async original => ({
  ...await original<typeof import('../src/modules/music-events/artists')>(), getSummitArtists: vi.fn(),
}))
const pending: (() => void)[] = []
afterEach(() => { pending.splice(0).forEach(stop => stop()); vi.resetAllMocks(); setLocale('zh-CN') })

const rows = (start: number, count: number, total = 49, page = 1, pageSize = 24): SummitArtistPage => ({
  artists: Array.from({ length: count }, (_, i) => ({ artistId: `artist-${start+i}`, stageName: `音乐人 ${start+i}`, avatarKey: null, songs: i+1 })),
  total, page, pageSize,
})
async function show(full = false, url = '/newyork') {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/newyork', component: {} }, { path: '/newyork/artists', component: {} },
    { path: '/artist/:id', name: 'artist-home', component: {} },
  ] })
  await router.push(url)
  await router.isReady()
  const wrapper = mount(EventArtists, { props: { full }, global: { plugins: [router] } })
  pending.push(() => wrapper.unmount())
  await flushPromises()
  return { wrapper, router }
}

it('requests only the homepage preview and links the eight cards to public profiles', async () => {
  vi.mocked(getSummitArtists).mockResolvedValue(rows(1, 8, 49, 1, 8))
  const { wrapper } = await show()
  expect(getSummitArtists).toHaveBeenCalledExactlyOnceWith(false, 1)
  expect(wrapper.findAll('.event-artist-card')).toHaveLength(8)
  expect(wrapper.get('h2').text()).toBe('峰会创作音乐人')
  expect(wrapper.get('.event-section-link').attributes('href')).toBe('/newyork/artists')
  expect(wrapper.findAll('.event-artist-link')[0]!.attributes('href')).toBe('/artist/artist-1')
  expect(wrapper.find('.event-artists-pagination').exists()).toBe(false)
})

it('omits view all when there are eight or fewer musicians', async () => {
  vi.mocked(getSummitArtists).mockResolvedValue(rows(1, 3, 3, 1, 8))
  const { wrapper } = await show()
  expect(wrapper.findAll('.event-artist-card')).toHaveLength(3)
  expect(wrapper.find('.event-section-link').exists()).toBe(false)
})

it('fetches a new bounded page and supports refresh or deep links to page two', async () => {
  vi.mocked(getSummitArtists).mockImplementation(async (_, page) => rows((page!-1)*24+1, 24, 49, page))
  const { wrapper, router } = await show(true, '/newyork/artists?page=2')
  expect(getSummitArtists).toHaveBeenLastCalledWith(true, 2)
  expect(wrapper.findAll('.event-artist-card')).toHaveLength(24)
  expect(wrapper.text()).toContain('第 2 / 3 页')
  expect(wrapper.text()).toContain('共 49 位音乐人')
  expect(wrapper.get('.event-artist-copy strong').text()).toBe('音乐人 25')
  await router.push('/newyork/artists?page=1')
  await flushPromises()
  expect(getSummitArtists).toHaveBeenLastCalledWith(true, 1)
  expect(wrapper.get('.event-artist-copy strong').text()).toBe('音乐人 1')
  expect(wrapper.get('button.event-page-button').attributes('disabled')).toBeDefined()
})

it('ignores an older response when the user quickly changes pages', async () => {
  let resolveOld!: (value: SummitArtistPage) => void
  vi.mocked(getSummitArtists).mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve }))
    .mockResolvedValue(rows(25, 24, 49, 2))
  const { wrapper, router } = await show(true, '/newyork/artists')
  await router.push('/newyork/artists?page=2')
  await flushPromises()
  resolveOld(rows(1, 24))
  await flushPromises()
  expect(wrapper.get('.event-artist-copy strong').text()).toBe('音乐人 25')
  expect(wrapper.text()).toContain('第 2 / 3 页')
})

it('shows an honest empty state or a retry action without sample artists', async () => {
  vi.mocked(getSummitArtists).mockRejectedValueOnce(new Error('offline')).mockResolvedValue(rows(1, 0, 0, 1, 8))
  const { wrapper } = await show()
  expect(wrapper.text()).toContain('暂时无法加载峰会音乐人。')
  await wrapper.get('button.event-section-link').trigger('click')
  await flushPromises()
  expect(wrapper.text()).toContain('发布第一首峰会歌曲')
  expect(wrapper.findAll('.event-artist-card')).toHaveLength(0)
})

it('uses the normalized final page after other creators withdraw their last songs', async () => {
  vi.mocked(getSummitArtists).mockResolvedValue(rows(1, 8, 8, 1))
  const { wrapper } = await show(true, '/newyork/artists?page=3')
  expect(wrapper.findAll('.event-artist-card')).toHaveLength(8)
  expect(wrapper.find('.event-artists-pagination').exists()).toBe(false)
})

it('translates the new directory content using the saved English preference', async () => {
  setLocale('en')
  vi.mocked(getSummitArtists).mockResolvedValue(rows(1, 8, 8, 1, 8))
  const { wrapper } = await show()
  expect(wrapper.get('h2').text()).toBe('Summit creators')
  expect(wrapper.text()).toContain('1 summit tracks')
})

it.each([undefined, null, [], ['2'], '0', '-1', '2.5', 'junk', '9999999'])('normalizes an invalid page %s', value => {
  expect(summitArtistPage(value)).toBe(1)
})
it('bounds numeric page values', () => {
  expect(summitArtistPage('2')).toBe(2)
  expect(summitArtistPage('999999')).toBe(100000)
})
