// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { DiscoverSong } from '../src/modules/artist/api/artist'
import { prayerHeroArtwork } from '../src/modules/artist/model/discover-hero-artwork'
import discoverMedia from '../src/modules/artist/model/discover-media.json'
import { setLocale } from '../src/shared/i18n'
import type { PlayableTrack } from '../src/shared/player/store'

const mocks = vi.hoisted(() => ({
  invite: vi.fn(), list: vi.fn(), shelves: vi.fn(), profile: vi.fn(), record: vi.fn(), queue: vi.fn(), toggle: vi.fn(), editorial: vi.fn(),
  player: { current: null as PlayableTrack | null, playing: false, starting: false, duration: 0, time: 0, discoverPlay: undefined as PlayableTrack['publication'] },
}))
vi.mock('../src/modules/artist/api/artist', async original => ({
  ...await original<typeof import('../src/modules/artist/api/artist')>(),
  listDiscoverSongs: mocks.list, getDiscoverShelves: mocks.shelves, getPublicArtist: mocks.profile, recordDiscoverPlay: mocks.record,
}))
vi.mock('../src/shared/http/editorial', () => ({ loadEditorialPage: mocks.editorial }))
vi.mock('../src/modules/beta-access/api', () => ({ readInviteStatus: mocks.invite }))
vi.mock('../src/shared/player/store', async () => {
  const { reactive } = await import('vue')
  mocks.player = reactive(mocks.player)
  return { usePlayer: () => Object.assign(mocks.player, { setQueue: mocks.queue, toggle: mocks.toggle }) }
})
vi.mock('../src/shared/ui/BrandLogo.vue', () => ({ default: { template: '<span>CHEERFUL MUSIC</span>' } }))
vi.mock('../src/modules/home/components/PlaylistDetails.vue', () => ({
  default: { props: ['playlist'], emits: ['close'], template: '<div class="test-playlist">{{ playlist.title }}<span v-for="track in playlist.tracks" :key="track.id">{{ track.title }}</span><button @click="$emit(\'close\')">close</button></div>' },
}))

import DiscoverPage from '../src/modules/artist/pages/DiscoverPage.vue'
const wrappers: VueWrapper[] = []
function song(id: string, plays = 12): DiscoverSong {
  return { artistId: `artist-${id}`, stageName: `歌手${id}`, song: { id, version: 1, title: `歌曲${id}`, hasCover: true }, publishedAt: '2026-11-18T00:00:00Z', plays, genre: 'pop' }
}
function page(songs: DiscoverSong[], hasMore = false) { return { songs, hasMore } }
function shelfData(today: DiscoverSong[], vocal: DiscoverSong[] = []) {
  return { listeningDataAvailable: true, today, vocal, genres: {} }
}
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(yes => { resolve = yes })
  return { promise, resolve }
}
async function open(publicEntry = false, url = '/discover') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/discover', name: 'discover', component: DiscoverPage }],
  })
  await router.push(url)
  const wrapper = mount(DiscoverPage, { props: { publicEntry }, global: { plugins: [router], stubs: { RouterLink: { props: ['to'], template: '<a :href="typeof to === \'string\' ? to : null"><slot /></a>' } } } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  vi.resetAllMocks()
  Object.assign(mocks.player, { current: null, playing: false, starting: false, duration: 0, discoverPlay: undefined })
  mocks.record.mockResolvedValue(undefined)
  mocks.editorial.mockResolvedValue({})
  mocks.shelves.mockResolvedValue(shelfData([song('popular')]))
  mocks.profile.mockResolvedValue({
    stageName: 'SergioBeats',
    songs: [
      { id: '1cf20b2d-76cd-46de-9666-77a7303588a8', version: 1, title: 'Nochebuena en la Mesa', hasCover: true, onDiscover: true },
      { id: '752fa2d9-ec96-47c3-87a5-a1d49d0135af', version: 1, title: 'Snow on the Floor', hasCover: true, onDiscover: true },
      { id: 'd4b1ec5a-e68f-43e6-8624-226981ecef5c', version: 1, title: 'Christmas Sky', hasCover: true, onDiscover: true },
      { id: '1c5c325c-6a45-4607-a8e4-5baadabc2032', version: 2, title: 'Navidad', hasCover: true, onDiscover: true },
      { id: '0485811c-0297-4513-9fb1-75f981af8707', version: 1, title: 'Gravity', hasCover: true, onDiscover: true },
    ],
  })
  const counted = new Set<string>()
  mocks.toggle.mockImplementation(async (track: PlayableTrack) => {
    mocks.player.playing = !(mocks.player.current?.audio === track.audio && mocks.player.playing)
    mocks.player.current = track
    if (mocks.player.playing && track.publication && !counted.has(track.audio)) {
      counted.add(track.audio)
      await mocks.record(track.publication.song)
      mocks.player.discoverPlay = track.publication
    }
  })
  mocks.list.mockImplementation(async (tab: string) => page([song(tab)]))
})
afterEach(() => {
  wrappers.splice(0).forEach(wrapper => wrapper.unmount())
  setLocale('zh-CN')
  vi.useRealTimers()
  vi.restoreAllMocks()
})

it('refreshes published covers on return without interrupting the current player and reports stale data', async () => {
  const track = { ref: { source: 'UPLOADED', id: 'managed', version: 0, coverImage: 'old-cover' },
    title: '旧推荐', artist: '', audio: '/managed.mp3', cover: '/old.jpg' }
  const old = { 'discover.featured': { enabled: true, version: 2, tracks: [track] } }
  mocks.editorial.mockResolvedValue(old)
  const wrapper = await open(true)
  const now = Date.now()
  vi.spyOn(Date, 'now').mockReturnValue(now + 2000)
  mocks.player.current = { id: 'playing', title: '正在播放', audio: '/playing.mp3', cover: '/playing.jpg' } as PlayableTrack
  mocks.player.playing = true
  mocks.editorial.mockImplementationOnce(async (_surface, _audience, failure) => { failure(); return old })
  window.dispatchEvent(new Event('focus')); await flushPromises()
  expect(wrapper.text()).toContain('推荐内容暂未更新')
  expect(wrapper.get('#discover-featured').text()).toContain('旧推荐')
  mocks.editorial.mockResolvedValue({ 'discover.featured': { enabled: true, version: 3, tracks: [{ ...track,
    title: '新推荐', ref: { ...track.ref, coverImage: 'new-cover' } }] } })
  await wrapper.findAll('button').find(button => button.text() === '重试')!.trigger('click'); await flushPromises()
  expect(wrapper.text()).not.toContain('推荐内容暂未更新')
  expect(wrapper.get('#discover-featured').text()).toContain('新推荐')
  expect(wrapper.get('#discover-featured img').attributes('src')).toContain('new-cover')
  expect(mocks.player.current?.audio).toBe('/playing.mp3')
  expect(mocks.player.playing).toBe(true)
  expect(mocks.queue).not.toHaveBeenCalled()
  expect(mocks.toggle).not.toHaveBeenCalled()
})

it('restores all five curated playlists and genre recordings on the public web entry', async () => {
  setLocale('zh-CN')
  const wrapper = await open(true)
  expect(wrapper.text()).toContain('歌曲featured')
  expect(wrapper.get('.discover-hero').text()).not.toContain('CHRISTMAS FEELS LIKE HOME')
  expect(wrapper.findAll('#discover-playlists li')).toHaveLength(6)
  expect(wrapper.findAll('#discover-playlists button strong').map(title => title.text()).sort())
    .toEqual(['华语流行', '电子', '欧美流行', 'Hip-Hop&R&B', '圣诞'].sort())
  for (const title of ['AFTER MIDNIGHT', 'if you wanna feel me', 'Where the Wind Goes', 'Midnight Call', 'Summer on Repeat']) {
    expect(wrapper.get('#discover-global-pop').text()).toContain(title)
  }
  expect(wrapper.get('#discover-rock').text()).toContain('Cardboard Corners')
  expect(wrapper.get('#discover-rock').text()).toContain('NOTHING LEFT TO LOSE')
  await wrapper.findAll('#discover-playlists button').find(button => button.get('strong').text() === '欧美流行')!.trigger('click')
  expect(wrapper.get('.test-playlist').text()).toContain('AFTER MIDNIGHT')
  expect(wrapper.get('.test-playlist').text()).toContain('Summer on Repeat')
  const summitPlaylist = wrapper.get('#discover-playlists .discover-event-playlist')
  expect(summitPlaylist.attributes('href')).toBe('/newyork#event-playlist')
  expect(summitPlaylist.get('strong').text()).toBe('纽约 AI 峰会')
  expect(summitPlaylist.get('.discover-playlist-title > span').text()).toBe('Sounds of New York')
  expect(wrapper.get('#discover-latest').element.previousElementSibling?.id).toBe('discover-summit')
  expect(wrapper.get('#discover-summit').text()).toContain('还没有公开发布的峰会作品。')
  expect(mocks.invite).not.toHaveBeenCalled()
})

it.each([true, false])('uses published genre and playlist selections instead of presets (public entry: %s)', async publicEntry => {
  const track = (id: string) => ({ ref: { source: 'SAMPLE', id, version: 0 },
    title: '运营已发布-' + id, artist: '', audio: '/media/' + id + '.mp3', cover: '/media/' + id + '.jpg' })
  mocks.editorial.mockResolvedValue({
    'discover.genre.rock': { enabled: true, version: 1, tracks: [track('only-rock')] },
    'discover.genre.global-pop': { enabled: true, version: 2, tracks: [track('only-pop')] },
    'discover.playlist.global-pop': { enabled: true, version: 3, tracks: [track('only-playlist')] },
  })
  const wrapper = await open(publicEntry)
  expect(wrapper.get('#discover-rock').text()).toContain('运营已发布-only-rock')
  expect(wrapper.get('#discover-rock').text()).not.toContain('Cardboard Corners')
  expect(wrapper.get('#discover-global-pop').text()).toContain('运营已发布-only-pop')
  expect(wrapper.get('#discover-global-pop').text()).not.toContain('AFTER MIDNIGHT')
  await wrapper.get('#discover-rock .shelf-track-play').trigger('click')
  expect(mocks.queue.mock.lastCall?.[0].map((row: PlayableTrack) => row.id)).toEqual(['only-rock'])
  await wrapper.findAll('#discover-playlists button').find(button => button.get('strong').text() === '欧美流行')!.trigger('click')
  expect(wrapper.get('.test-playlist').text()).toContain('运营已发布-only-playlist')
  expect(wrapper.get('.test-playlist').text()).not.toContain('AFTER MIDNIGHT')
})

it.each([true, false])('respects empty and disabled published genres and playlists on the web (enabled: %s)', async enabled => {
  mocks.editorial.mockResolvedValue({
    'discover.genre.rock': { enabled, version: 1, tracks: [] },
    'discover.genre.global-pop': { enabled, version: 2, tracks: [] },
    'discover.playlist.global-pop': { enabled, version: 3, tracks: [] },
  })
  const wrapper = await open(true)
  expect(wrapper.get('#discover-rock').text()).not.toContain('Cardboard Corners')
  expect(wrapper.get('#discover-global-pop').text()).not.toContain('AFTER MIDNIGHT')
  expect(wrapper.findAll('#discover-playlists button strong').map(title => title.text())).not.toContain('欧美流行')
})

it.each(['prayer-beneath-the-stars', 'body-language'])('renders published featured and jazz tracks for guests with the configured cover of %s', async id => {
  const cover='11111111-1111-4111-8111-111111111111'
  const featured={ ref: { source: 'UPLOADED', id: 'public-featured', version: 0 },
    title: '正式发布的青风推荐', artist: '运营艺人', audio: '/api/public/editorial/uploads/public-featured/audio', cover: '/cover.jpg',
    counts: { plays: 42, likes: 7 } }
  const jazz={ ref: { source: 'SAMPLE', id, version: 0, group: 'square', coverImage: cover, displayTitle: '正式发布的爵士歌名' },
    title: '原爵士歌名', artist: '运营艺人', audio: '/media/jazz.mp3', cover: '/old.jpg' }
  mocks.editorial.mockResolvedValue({
    'discover.featured': { enabled: true, version: 2, tracks: [featured] },
    'discover.genre.jazz-soul': { enabled: true, version: 3, tracks: [jazz] },
  })
  const wrapper=await open(true)
  expect(mocks.editorial).toHaveBeenCalledWith('discover',true,expect.any(Function))
  expect(wrapper.get('#discover-featured').text()).toContain(featured.title)
  expect(wrapper.findAll('#discover-featured .track-meta').map(meta => meta.text())).toEqual(['运营艺人', '点赞 7'])
  const shelf=wrapper.get('#discover-jazz-soul')
  expect(shelf.text()).toContain('正式发布的爵士歌名')
  expect(shelf.findAll('img').some(image=>image.attributes('src')?.endsWith('/public/editorial/banner-images/'+cover))).toBe(true)
  await wrapper.get('#discover-featured .shelf-track-play').trigger('click')
  expect(mocks.queue.mock.lastCall?.[0].map((track: PlayableTrack)=>track.id)).toEqual(['public-featured'])
  expect(mocks.player.current?.audio).toBe(featured.audio)
  expect(wrapper.text()).not.toContain('CHRISTMAS FEELS LIKE HOME')
})

it('shows up to 32 public summit songs in the compact shelf with a dedicated playback queue', async () => {
  setLocale('zh-CN')
  const summit = Array.from({ length: 33 }, (_, index) => song(`summit-${index + 1}`))
  mocks.shelves.mockResolvedValue({ ...shelfData([song('regular')]), summit })

  const wrapper = await open(true)
  const shelf = wrapper.get('#discover-summit')
  expect(shelf.get('h2').text()).toBe('纽约峰会 · 现场作品')
  expect(shelf.findAll('.shelf-compact > li')).toHaveLength(32)
  expect(shelf.text()).not.toContain('歌曲regular')
  await shelf.get('.shelf-track-play').trigger('click')
  expect(mocks.queue.mock.lastCall?.[0].map((track: PlayableTrack) => track.id))
    .toEqual(summit.slice(0, 32).map(entry => entry.song.id))
})

it('keeps the summit out of the carousel until an event banner is explicitly published', async () => {
  const wrapper = await open(true)
  expect(wrapper.find('.discover-event-slide').exists()).toBe(false)
  expect(wrapper.findAll('.discover-hero-dots button').some(button => button.attributes('aria-label')?.includes('Sounds of New York'))).toBe(false)
  expect(wrapper.get('.discover-hero-dots button').attributes('aria-pressed')).toBe('true')
})

it('restores a shared browse URL and updates it as filters change', async () => {
  const wrapper = await open(false, '/discover?view=songs&q=夜车&genre=folk&sort=popular&utm_source=test')
  expect(mocks.list).toHaveBeenCalledWith('popular', 0, 'folk', '夜车')
  expect(wrapper.get('input[type="search"]').element).toHaveProperty('value', '夜车')
  await wrapper.get('.discover-genre').setValue('rock')
  await flushPromises()
  expect(wrapper.vm.$route.query).toEqual({ view: 'songs', q: '夜车', genre: 'rock', sort: 'popular', utm_source: 'test' })
  expect(mocks.list).toHaveBeenCalledWith('popular', 0, 'rock', '夜车')
  await wrapper.get('.discover-back').trigger('click')
  await flushPromises()
  expect(wrapper.vm.$route.query).toEqual({ utm_source: 'test' })
})

describe('Discover editorial layout with real content', () => {
  it.each([
    { publicEntry: true, coverImage: 'published-poster', desktopImage: null, mobileImage: null,
      desktop: '/banner-images/published-poster', mobile: '/banner-images/published-poster' },
    { publicEntry: false, coverImage: null, desktopImage: 'event-desktop', mobileImage: 'event-mobile',
      desktop: '/banner-images/event-desktop', mobile: '/banner-images/event-mobile' },
  ])('uses the published summit poster without adding text (publicEntry=$publicEntry)', async ({ publicEntry, coverImage, desktopImage, mobileImage, desktop, mobile }) => {
    const release = song('managed-song')
    mocks.list.mockResolvedValue(page([release]))
    mocks.editorial.mockResolvedValue({ 'discover.carousel': { enabled: true, version: 5, tracks: [
      { title: '峰会活动', artist: '纽约 AI 峰会', audio: '', cover: '/brand/events/new-york-2026/skyline.webp',
        ref: { source: 'EVENT', id: 'new-york-summit', version: 0, displayTitle: '点击进入', coverImage,
          banner: { jump: 'URL', url: '/newyork?source=discover', desktopImage, mobileImage } } },
      { title: '后台正式歌名', artist: '歌手', audio: '/managed.mp3', cover: '/published-cover.jpg', artistId: 'artist',
        ref: { source: 'PUBLIC_RELEASE', id: release.song.id, version: 1, artwork: 'slot-0' } },
    ] } })
    const wrapper = await open(publicEntry)
    expect(wrapper.findAll('.discover-hero-dots button').map(button => button.attributes('aria-label')))
      .toEqual(['查看推荐：点击进入', '查看推荐：后台正式歌名'])
    const poster = wrapper.get('.discover-summit-poster')
    expect(poster.get('img').attributes('src')).toContain(desktop)
    expect(poster.get('source').attributes('srcset')).toContain(mobile)
    expect(poster.findAll('a').map(link => link.attributes('href'))).toEqual(['/newyork?source=discover'])
    expect(poster.text()).toBe('')
    await wrapper.get('.discover-hero-next').trigger('click')
    expect(wrapper.get('.discover-hero-background').attributes('src')).toBe('/published-cover.jpg')
    await wrapper.get('button.discover-hero-listen').trigger('click')
    expect(mocks.queue.mock.lastCall?.[0].map((track: PlayableTrack) => track.id)).toEqual([release.song.id])
  })

  it.each([
    { settings: { jump: 'URL', url: '/newyork?source=discover', mobileImage: 'mobile-poster' } },
    { settings: null },
  ])('restores the original design when using the default summit artwork (settings=$settings)', async ({ settings }) => {
    const artwork = '/brand/events/new-york-2026/skyline.webp'
    mocks.editorial.mockResolvedValue({ 'discover.carousel': { enabled: true, version: 5, tracks: [
      { title: '峰会活动', artist: '纽约 AI 峰会', audio: '', cover: artwork,
        ref: { source: 'EVENT', id: 'new-york-summit', version: 0, banner: settings } },
    ] } })
    const wrapper = await open(true)
    const banner = wrapper.get('.discover-event-slide')
    expect(banner.get('img').attributes('src')).toBe(artwork)
    expect(banner.text()).toContain('New York AI Summit 2026')
    expect(banner.text()).toContain('Everyone Can Be a Creator.')
    expect(banner.attributes('href')).toBe(settings?.url)
    expect(banner.find('.music-event-banner-action').exists()).toBe(Boolean(settings?.url))
    if (settings?.mobileImage) {
      expect(banner.classes()).toContain('discover-summit-banner-desktop')
      const poster = wrapper.get('.discover-summit-poster-mobile')
      expect(poster.get('source').attributes('srcset')).toContain('/banner-images/' + settings.mobileImage)
      expect(poster.get('a').attributes('href')).toBe(settings.url)
      expect(poster.text()).toBe('')
    }
  })

  it('updates the public banner at both schedule boundaries without reloading the page', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const before = '2026-11-26T12:00:00Z'
    const start = '2026-11-26T12:00:01Z'
    const end = '2026-11-26T12:00:03Z'
    const track = { title: '已排期公开单曲', artist: '青风音乐', audio: '/media/track.mp3', cover: '/media/track.jpg',
      artistId: 'artist', ref: { source: 'PUBLIC_RELEASE', id: 'release-id', version: 1,
        banner: { desktopImage: 'desktop-id', mobileImage: 'mobile-id', jump: 'SONG', startsAt: start, endsAt: end } } }
    const pageAt = (evaluatedAt: string, nextChangeAt: string | null, tracks: unknown[]) => ({
      'discover.carousel': { enabled: true, version: 1, tracks, evaluatedAt, nextChangeAt },
    })
    mocks.editorial.mockResolvedValueOnce(pageAt(before, start, []))
      .mockResolvedValueOnce(pageAt(start, end, [track])).mockResolvedValue(pageAt(end, null, []))
    const wrapper = await open(true)
    await vi.advanceTimersByTimeAsync(0)
    expect(mocks.editorial.mock.calls.map(call => call.slice(0, 2))).toEqual([['discover', true]])
    expect(wrapper.find('.discover-hero-main').exists()).toBe(false)
    expect(wrapper.find('.discover-hero-next').exists()).toBe(false)
    await vi.advanceTimersByTimeAsync(1100)
    expect(wrapper.get('.discover-hero-main img').attributes('src')).toContain('/editorial/banner-images/desktop-id')
    expect(wrapper.get('.discover-hero-main source').attributes('srcset')).toContain('/editorial/banner-images/mobile-id')
    expect(wrapper.get('.discover-hero-link').attributes('href')).toMatch(/\/discover\/songs\/release-id\/1$/)
    expect(wrapper.find('.discover-hero-listen').exists()).toBe(true)
    await vi.advanceTimersByTimeAsync(2100)
    expect(wrapper.find('.discover-hero-main').exists()).toBe(false)
    expect(wrapper.find('.discover-hero-next').exists()).toBe(false)
  })

  it('uses the published recommendation title and cover even when Discover has its own artwork', async () => {
    const release = song('0a67006e-997d-49b1-a162-a1a02f424c91')
    mocks.list.mockResolvedValue(page([release]))
    mocks.editorial.mockResolvedValue({
      'discover.featured': { enabled: true, version: 3, tracks: [{
        title: '新的推荐名称', artist: '青风音乐', audio: '/media/track.mp3',
        cover: '/api/public/editorial/banner-images/featured-edit',
        artistId: 'artist', ref: { source: 'PUBLIC_RELEASE', id: release.song.id, version: release.song.version,
          displayTitle: '新的推荐名称', coverImage: 'featured-edit' },
      }] },
    })
    const wrapper = await open()
    const featured = wrapper.get('#discover-featured')
    expect(featured.get('.track-title').text()).toBe('新的推荐名称')
    expect(featured.get('.shelf-track img').attributes('src')).toContain('/editorial/banner-images/featured-edit')
  })

  it('preserves a published empty featured shelf and disables a published empty carousel', async () => {
    mocks.editorial.mockResolvedValue({
      'discover.featured': { enabled: true, version: 1, tracks: [] },
      'discover.carousel': { enabled: false, version: 1, tracks: [] },
    })
    const wrapper = await open()
    expect(mocks.editorial).toHaveBeenCalledWith('discover',false,expect.any(Function))
    expect(wrapper.find('section.discover-hero').exists()).toBe(false)
    expect(wrapper.get('#discover-featured').text()).not.toContain('歌曲featured')
    expect(wrapper.get('#discover-today').text()).toContain('歌曲popular')
  })

  it('keeps covers tied to the song across shelves and uses dedicated artwork for Global Pop previews', async () => {
    const crossroads = song('0a67006e-997d-49b1-a162-a1a02f424c91')
    crossroads.song.title = '路口相逢'
    crossroads.song.hasCover = false
    const station = song('21282ee4-0645-4a38-aa08-3ba3b79be197')
    station.song.title = '晚风车站'
    station.song.hasCover = false
    const original = song('original')
    mocks.list.mockResolvedValue(page([crossroads, station, original]))
    mocks.shelves.mockResolvedValue({ ...shelfData([station, crossroads]), genres: { folk: [original, station] } })
    const wrapper = await open()
    const covers = (title: string) => wrapper.findAll('.shelf-track')
      .filter(card => card.get('.track-title').text() === title)
      .map(card => card.get('img').attributes('src'))

    expect(covers('路口相逢')).toHaveLength(3)
    expect(new Set(covers('路口相逢')).size).toBe(1)
    expect(covers('路口相逢')[0]).toContain('cover-06.webp')
    expect(new Set(covers('晚风车站')).size).toBe(1)
    expect(covers('晚风车站')[0]).toContain('wan-feng-che-zhan.webp')
    expect(new Set(covers(original.song.title)).size).toBe(1)
    expect(covers(original.song.title)[0]).toContain('/public/discover/songs/original/1/cover')

    expect(covers('AFTER MIDNIGHT')).toHaveLength(2)
    expect(new Set(covers('AFTER MIDNIGHT')).size).toBe(1)
    expect(covers('AFTER MIDNIGHT')[0]).toContain('after-midnight.webp')
    expect(covers('Midnight Call')[0]).toContain('midnight-call.webp')
  })

  it('keeps the selected cover across shelves, rankings and search', async () => {
    const gravity = song('0485811c-0297-4513-9fb1-75f981af8707')
    gravity.song.title = 'Gravity'
    const streetlight = song('0f831f4b-1f3f-4d14-b6cf-b33534863622')
    streetlight.song.title = 'Streetlight'
    mocks.list.mockImplementation(async (tab: string) =>
      page(tab === 'featured' ? [streetlight, gravity] : [gravity, streetlight]))
    mocks.shelves.mockResolvedValue({
      ...shelfData([gravity, streetlight]),
      genres: { electronic: [gravity], folk: [gravity] },
    })
    const wrapper = await open()
    const cover = (section: string, title: string) => wrapper.findAll(section + ' .shelf-track')
      .find(card => card.get('.track-title').text() === title)?.get('img').attributes('src')

    for (const section of ['#discover-featured', '#discover-latest', '#discover-today', '#discover-electronic', '#discover-folk']) {
      expect(cover(section, 'Gravity')).toContain('cover-23.webp')
    }
    expect(cover('#discover-today', 'Streetlight')).toContain('cover-14.webp')
    expect(wrapper.get('.discover-ranking img').attributes('src')).toContain('cover-23.webp')
    await wrapper.get('input[type="search"]').setValue('Gravity')
    await wrapper.get('.discover-search').trigger('submit')
    await flushPromises()
    expect(wrapper.get('.discover-song img').attributes('src')).toContain('cover-23.webp')
  })

  it.each([true, false])('uses only published vocal tracks in backend order (public entry: %s)', async publicEntry => {
    mocks.editorial.mockResolvedValue({ 'discover.vocal': { enabled: true, version: 2, tracks: [
      { ref: { source: 'UPLOADED', id: 'new-vocal', version: 0 }, title: '新真人歌曲', artist: '歌手', audio: '', cover: '', lyrics: '真人歌词' },
      { ref: { source: 'SAMPLE', id: 'vocal-liu-lang-shi-ren', version: 0 }, title: '流浪诗人', artist: '', audio: '', cover: '' },
    ] } })
    mocks.shelves.mockResolvedValue(shelfData([], [song('legacy-vocal')]))
    const wrapper = await open(publicEntry)
    const section = wrapper.get('#discover-vocal')
    expect(section.findAll('.track-title').map(row => row.text())).toEqual(['新真人歌曲', '流浪诗人'])
    expect(section.text()).not.toContain('忽然下起雨')
    expect(section.text()).not.toContain('待上线')
    await section.get('.shelf-track-play').trigger('click')
    expect(mocks.queue.mock.lastCall![0].map((track: PlayableTrack) => track.id)).toEqual(['new-vocal', 'vocal-liu-lang-shi-ren'])
  })

  it.each([true, false])('does not restore fixed or legacy vocals for an empty published slot (enabled: %s)', async enabled => {
    mocks.editorial.mockResolvedValue({ 'discover.vocal': { enabled, version: 3, tracks: [] } })
    mocks.shelves.mockResolvedValue(shelfData([], [song('legacy-vocal')]))
    const wrapper = await open()
    expect(wrapper.findAll('#discover-vocal .track-title')).toHaveLength(0)
    expect(wrapper.find('#discover-vocal .shelf-track-upcoming').exists()).toBe(false)
  })

  it('plays the four distinct vocal recordings and keeps the upcoming entry out of the queue and carousel logic', async () => {
    const ai = song('sole-route')
    ai.song.title = '唯一的航线'
    mocks.shelves.mockResolvedValue(shelfData([]))
    mocks.list.mockImplementation(async (tab: string) => page(tab === 'popular' ? [ai] : []))
    const wrapper = await open()
    const section = wrapper.get('#discover-vocal')
    expect(section.findAll('.track-title').map(title => title.text())).toEqual([
      '忽然下起雨', '流浪诗人', '明天再说', '走了那么远',
    ])
    expect(section.find('.shelf-track-upcoming').exists()).toBe(false)
    expect(section.findAll('.shelf-track:not(.shelf-track-upcoming) img').map(image => image.attributes('src')?.split('/').at(-1))).toEqual([
      'hu-ran-xia-qi-yu.webp', 'liu-lang-shi-ren.webp', 'ming-tian-zai-shuo.webp', 'zou-le-na-me-yuan.webp',
    ])
    expect(section.findAll('li button')).toHaveLength(4)
    await section.get('[aria-label="试听 流浪诗人"]').trigger('click')
    expect(mocks.toggle.mock.calls[0]![0].audio).toMatch(/^\/media\/recommendations\/vocal-liu-lang-shi-ren-/)
    expect(mocks.queue.mock.calls[0]![0].map((track: PlayableTrack) => track.title)).toEqual([
      '忽然下起雨', '流浪诗人', '明天再说', '走了那么远',
    ])
    expect(mocks.record).not.toHaveBeenCalled()
    await wrapper.get('[aria-label="查看推荐：唯一的航线"]').trigger('click')
    await wrapper.get('.discover-hero-listen').trigger('click')
    expect(mocks.toggle.mock.calls[1]![0].id).toBe(ai.song.id)
  })

  it('shows five playlists, up to seven picks and the latest shelf before vocal and daily hits', async () => {
    const featured = Array.from({ length: 8 }, (_, i) => song(`精选${i + 1}`))
    const latest = Array.from({ length: 37 }, (_, i) => song(`新歌${i + 1}`))
    mocks.shelves.mockResolvedValue(shelfData([song('热门')], [song('真人')]))
    mocks.list.mockImplementation(async (tab: string, offset: number, _genre: string, query: string) => {
      if (tab === 'featured') return page(featured)
      if (tab === 'latest' && !query) return page(latest.slice(offset, offset + 24), !offset)
      return page([song(tab)])
    })
    const wrapper = await open()
    expect(wrapper.findAll('#discover-featured .shelf-square li')).toHaveLength(7)
    expect(wrapper.findAll('#discover-latest .shelf-compact li')).toHaveLength(32)
    expect(wrapper.findAll('.discover-shelf').slice(1, 4).map(section => section.attributes('id'))).toEqual([
      'discover-latest', 'discover-vocal', 'discover-today',
    ])
    expect(wrapper.get('#discover-vocal .shelf-wide').text()).toContain('歌曲真人')
    expect(wrapper.get('#discover-featured header').text()).toContain('编辑精选')
    expect(wrapper.get('#discover-today header h2').text()).toBe('今日热歌')
    expect(wrapper.find('#discover-today header p').exists()).toBe(false)
    const tiles = wrapper.findAll('.discover-playlist-tiles button')
    expect(tiles.map(tile => tile.get('strong').text())).toEqual(['欧美流行', 'Hip-Hop&R&B', '圣诞', '华语流行', '电子'])
    expect(tiles.map(tile => tile.get('.discover-playlist-title > span').text())).toEqual([
      '6 首作品', '6 首作品', '4 首作品', '14 首作品', '12 首作品',
    ])
    expect(tiles.map(tile => tile.get('img').attributes('src')?.split('/').at(-1))).toEqual([
      'global-pop.webp', 'house.webp', 'christmas.webp', 'mandopop.webp', 'electronic.webp',
    ])
    await tiles[4]!.trigger('click')
    expect(wrapper.findAll('.test-playlist span').slice(-4).map(track => track.text())).toEqual([
      'Body Language', 'Into the Sun', 'One More Night', 'Gravity',
    ])
    await tiles[1]!.trigger('click')
    expect(wrapper.findAll('.test-playlist span')).toHaveLength(6)
    expect(wrapper.get('.test-playlist').text()).toContain('WESTSIDE SUMMER')
    await tiles[2]!.trigger('click')
    expect(wrapper.findAll('.test-playlist span').map(track => track.text())).toEqual([
      'Christmas Sky', 'Snow on the Floor', 'Navidad', 'Nochebuena en la Mesa',
    ])
  })

  it.each([false, true])('adds the curated jazz and rock titles without displacing existing songs (already in jazz: %s)', async (alreadyInJazz) => {
    const velvet = song('0fef4b09-77a8-489f-be7a-f61490a9d848')
    velvet.song.title = 'Velvet Hours'
    const publishedJazz = Array.from({ length: 7 }, (_, index) => song(`jazz-${index + 1}`))
    const publishedRock = song('rock')
    mocks.shelves.mockResolvedValue({
      ...shelfData([]),
      genres: { 'jazz-soul': alreadyInJazz ? [...publishedJazz, velvet] : publishedJazz, rock: [publishedRock] },
    })
    mocks.list.mockImplementation(async (_tab: string, _offset: number, _genre: string, query: string) =>
      page(query === 'Velvet Hours' ? [velvet] : []))
    const wrapper = await open()
    const jazz = wrapper.get('#discover-jazz-soul .shelf-square')
    expect(jazz.findAll('.track-title').map(track => track.text())).toEqual([
      'Velvet Hours', 'CHRISTMAS FEELS LIKE HOME', 'Prayer Beneath the Stars', '醉花 Jazz', ...publishedJazz.map(track => track.song.title),
    ])
    const rock = wrapper.get('#discover-rock .shelf-square')
    expect(rock.findAll('.track-title').slice(0, 7).map(track => track.text())).toEqual([
      'Cardboard Corners', 'NOTHING LEFT TO LOSE', 'Your Side of the Tape',
      'Bicycle Weather', 'Southbank Under Rain', 'Town Hall Steps', publishedRock.song.title,
    ])
    await jazz.get('[aria-label="试听 醉花 Jazz"]').trigger('click')
    expect(mocks.toggle).toHaveBeenCalledWith(expect.objectContaining({
      id: 'zui-hua-jazz', audio: expect.stringMatching(/^\/media\/recommendations\/zui-hua-jazz-/),
    }))
    await rock.get('[aria-label="试听 Bicycle Weather"]').trigger('click')
    expect(mocks.toggle).toHaveBeenCalledWith(expect.objectContaining({
      id: 'bicycle-weather', audio: expect.stringMatching(/^\/media\/recommendations\/bicycle-weather-/),
    }))
    expect(mocks.record).not.toHaveBeenCalled()
  })

  it('keeps the Christmas playlist visible when its public artist lookup is unavailable', async () => {
    mocks.profile.mockRejectedValue(new Error('unavailable'))
    const wrapper = await open()
    const tiles = wrapper.findAll('.discover-playlist-tiles button')
    expect(tiles).toHaveLength(5)
    expect(tiles[2]!.get('strong').text()).toBe('圣诞')
    await tiles[2]!.trigger('click')
    expect(wrapper.get('.test-playlist').text()).toContain('圣诞')
    expect(wrapper.findAll('.test-playlist span')).toHaveLength(0)
  })

  it.each([
    ['zh-CN', '青风音乐'],
    ['en', 'Cheerful Music'],
  ] as const)('shows the brand and keeps only real artist credits in %s', async (language, brand) => {
    setLocale(language)
    const release = song('欧美作品')
    release.stageName = 'SergioBeats'
    mocks.shelves.mockResolvedValue({ ...shelfData([song('热门')]), genres: { 'global-pop': [release] } })
    const wrapper = await open()

    expect(wrapper.get('#discover-featured h2').text()).toBe(brand)
    expect(wrapper.get('#discover-featured .shelf-tracks').attributes('aria-label')).toBe(brand)
    expect(wrapper.find('#discover-playlists header a').exists()).toBe(false)
    expect(wrapper.findAll('.discover-shelf header button').map(button => button.element.closest('section')?.id))
      .toEqual(['discover-latest', 'discover-vocal', 'discover-today'])
    expect(wrapper.get('#discover-global-pop .shelf-square .track-artist').text()).toBe('SergioBeats')
    for (const variant of ['square', 'wide']) {
      const track = wrapper.findAll(`#discover-global-pop .shelf-${variant} .shelf-track`)
        .find(card => card.get('.track-title').text() === 'AFTER MIDNIGHT')
      expect(track?.find('.track-meta').exists()).toBe(false)
    }
  })

  it('cycles through the vocal, ranked, curated, and Christmas slides', async () => {
    const popular = Array.from({ length: 6 }, (_, i) => song(`热门${i + 1}`, 600 - i * 100))
    mocks.shelves.mockResolvedValue(shelfData([song('今日一')]))
    mocks.list.mockImplementation(async (tab: string) => page(tab === 'featured' ? [song('精选一')] : tab === 'popular' ? popular : [song(tab)]))
    const wrapper = await open()
    expect(mocks.list.mock.calls).toEqual([
      ['latest', 0, '', ''], ['featured', 0, '', ''], ['popular', 0, '', ''],
      ['latest', 0, '', '吉祥物'], ['latest', 0, '', 'Velvet Hours'], ['latest', 0, '', 'Streetlight'],
    ])
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    const walkedFarBackground = wrapper.get('.discover-hero-background').attributes('src')
    expect(wrapper.find('.discover-hero-cover').exists()).toBe(false)
    expect(wrapper.findAll('.discover-hero-dots button')).toHaveLength(7)
    expect(wrapper.get('[aria-label="查看推荐：走了那么远"]').attributes('aria-pressed')).toBe('true')
    expect(wrapper.get('.discover-ranking').text()).toContain('歌曲今日一')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门1')
    expect(wrapper.findAll('.discover-hero img')).toHaveLength(3)
    const songBackgrounds = new Set<string>()
    for (let i = 1; i <= 4; i++) {
      await wrapper.get(`[aria-label="查看推荐：歌曲热门${i}"]`).trigger('click')
      expect(wrapper.get('.discover-hero h2').text()).toBe(`歌曲热门${i}`)
      songBackgrounds.add(wrapper.get('.discover-hero-background').attributes('src')!)
    }
    expect(songBackgrounds.size).toBe(4)
    expect(songBackgrounds.has(walkedFarBackground!)).toBe(false)
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('Christmas Sky')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    expect(wrapper.get('.discover-hero-background').attributes('src')).toBe(walkedFarBackground)
    await wrapper.get('[aria-label="上一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('Christmas Sky')
    expect(wrapper.find('[aria-label="查看推荐：歌曲热门5"]').exists()).toBe(false)
    expect(wrapper.get('#discover-featured').text()).toContain('歌曲精选一')
  })

  it('plays the vocal recording and uses matching Christmas artwork for the carousel and latest releases', async () => {
    const christmas = song('d4b1ec5a-e68f-43e6-8624-226981ecef5c')
    christmas.song.title = 'Christmas Sky'
    mocks.profile.mockRejectedValue(new Error('unavailable'))
    mocks.list.mockImplementation(async (tab: string) => page(tab === 'featured' ? [] : [christmas]))
    const wrapper = await open()

    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    expect(wrapper.get('.discover-hero-background').attributes('src')).toContain('carousel-walked-far.webp')
    expect(wrapper.findAll('.discover-hero-dots button')).toHaveLength(3)
    expect(wrapper.find('[aria-label="查看音乐广场介绍"]').exists()).toBe(false)
    await wrapper.get('.discover-hero-listen').trigger('click')
    expect(mocks.toggle.mock.lastCall![0].id).toBe('vocal-zou-le-na-me-yuan')
    await wrapper.get('[aria-label="查看推荐：Christmas Sky"]').trigger('click')
    expect(wrapper.get('.discover-hero-background').attributes('src')).toContain('carousel-christmas-sky.webp')
    const thumbnail = wrapper.get('#discover-latest .shelf-track img').attributes('src')
    expect(thumbnail).toContain('christmas-sky-cover.webp')
    await wrapper.get('.discover-hero-listen').trigger('click')
    expect(mocks.toggle.mock.lastCall![0]).toMatchObject({ id: christmas.song.id, cover: thumbnail })
  })

  it.each([true, false])('replaces the second slide with Streetlight and keeps the ranking intact (in feed: %s)', async (inFeed) => {
    const replaced = song('acfaa9d5-ce74-477f-9db8-d3700311a26c')
    replaced.song.title = '老爷子的领地'
    const streetlight = song('0f831f4b-1f3f-4d14-b6cf-b33534863622')
    streetlight.song.title = 'Streetlight'
    streetlight.song.version = 2
    streetlight.stageName = 'SWALEN'
    const ranked = [song('第一'), replaced, song('第三'), song('第四'), song('第五')]
    if (inFeed) ranked.push(streetlight)
    mocks.shelves.mockResolvedValue(shelfData(ranked))
    mocks.list.mockImplementation(async (tab: string, _offset: number, _genre: string, query: string) =>
      page(tab === 'popular' ? ranked : query === 'Streetlight' ? [song('同名作品'), streetlight] : []))

    const wrapper = await open()
    const dots = wrapper.findAll('.discover-hero-dots button')
    expect(dots).toHaveLength(7)
    expect(dots[2]!.attributes('aria-label')).toBe('查看推荐：Streetlight')
    expect(wrapper.find('[aria-label="查看推荐：老爷子的领地"]').exists()).toBe(false)
    expect(wrapper.get('.discover-ranking').text()).toContain('老爷子的领地')
    expect(mocks.list.mock.calls.some(call => call[3] === 'Streetlight')).toBe(!inFeed)

    await dots[2]!.trigger('click')
    expect(wrapper.get('.discover-hero').text()).toContain('SWALEN')
    await wrapper.get('.discover-hero-listen').trigger('click')
    await flushPromises()
    expect(mocks.toggle.mock.calls[0]![0].id).toBe(streetlight.song.id)
    expect(mocks.record).toHaveBeenCalledWith(streetlight.song)
  })

  it.each([true, false])('pins both replacement slides and plays their matching media (mascot ranked: %s)', async (mascotRanked) => {
    const micangshan = song('09aaf684-2b68-438f-aa17-8730a352bf74')
    micangshan.song.title = '米仓山'
    const invincible = song('57bb7310-c64c-4873-b239-f2a268a7dedd')
    invincible.song.title = '无敌的歌'
    const streetlight = song('0f831f4b-1f3f-4d14-b6cf-b33534863622')
    streetlight.song.title = 'Streetlight'
    const mascot = song('1485ddee-9a1f-435b-bfc8-403cccb8c243')
    mascot.song.title = '吉祥物 （短剧插曲）'
    const mascotMedia = `/api/public/discover/songs/${mascot.song.id}/1`
    const prayerMedia = discoverMedia['prayer-beneath-the-stars']
    const popular = [song('航线'), micangshan, invincible, song('雨夜'), streetlight, ...(mascotRanked ? [mascot] : [])]
    mocks.list.mockImplementation(async (tab: string, _offset: number, _genre: string, query: string) =>
      page(tab === 'popular' ? popular : query === '吉祥物' && !mascotRanked ? [song('同名作品'), mascot] : []))
    mocks.shelves.mockResolvedValue(shelfData(popular))

    const wrapper = await open()
    const dots = wrapper.findAll('.discover-hero-dots button')
    expect(dots.map(dot => dot.attributes('aria-label'))).toEqual([
      '查看推荐：走了那么远', '查看推荐：歌曲航线', '查看推荐：Streetlight', '查看推荐：吉祥物 （短剧插曲）',
      '查看推荐：Prayer Beneath the Stars', '查看推荐：歌曲雨夜', '查看推荐：Christmas Sky',
    ])
    for (const [dot, title, banner, cover, audio] of [
      [dots[3]!, mascot.song.title, discoverMedia['jixiangwu-hero'].cover, `${mascotMedia}/cover`, `/api/public/discover/songs/${mascot.song.id}/${mascot.song.version}/audio`],
      [dots[4]!, 'Prayer Beneath the Stars', discoverMedia['prayer-beneath-the-stars-hero'].cover, prayerMedia.cover, prayerMedia.audio],
    ] as const) {
      await dot.trigger('click')
      expect(wrapper.get('.discover-hero h2').text()).toBe(title)
      expect(wrapper.get('.discover-hero-background').attributes('src')).toBe(banner)
      expect(wrapper.get('.discover-hero-main source').attributes('srcset')).toBe(banner)
      await wrapper.get('.discover-hero-listen').trigger('click')
      expect(mocks.toggle.mock.lastCall![0]).toMatchObject({ title, cover, audio })
    }
    expect(wrapper.findAll('.discover-ranking-info strong').map(title => title.text()))
      .toEqual(popular.slice(0, 5).map(item => item.song.title))
  })

  it('uses the same backup image in the side preview and the active slide when the CDN route fails', async () => {
    const wrapper = await open()
    await wrapper.get('[aria-label="查看推荐：歌曲popular"]').trigger('click')
    const preview = wrapper.get('.discover-hero-preview-after')
    expect(preview.get('source').attributes('srcset')).toBe(prayerHeroArtwork.compact)
    await preview.get('img').trigger('error')
    expect(preview.get('source').attributes('srcset')).toBe(prayerHeroArtwork.fallback)
    await wrapper.get('[aria-label="查看推荐：Prayer Beneath the Stars"]').trigger('click')
    expect(wrapper.get('.discover-hero-background').attributes('src')).toBe(prayerHeroArtwork.fallback)
    expect(wrapper.get('.discover-hero-main source').attributes('srcset')).toBe(prayerHeroArtwork.fallback)
  })

  it('keeps the main songs usable when recommendations fail and recovers the side feed on retry', async () => {
    mocks.profile.mockRejectedValue(new Error('unavailable'))
    let failed = true
    mocks.shelves.mockImplementation(async () => {
      if (failed) throw new Error('unavailable')
      return shelfData([song('popular')])
    })
    mocks.list.mockImplementation(async (tab: string) => {
      if (failed && tab !== 'latest') throw new Error('unavailable')
      return page([song(tab)])
    })
    const wrapper = await open()
    expect(wrapper.get('#discover-latest').text()).toContain('歌曲latest')
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    expect(wrapper.find('#discover-featured .shelf-tracks').exists()).toBe(false)
    expect(wrapper.find('.discover-hero-next').exists()).toBe(true)
    expect(wrapper.get('.discover-sidebar').text()).toContain('今日播放排行暂不可用。')
    failed = false
    await wrapper.get('.discover-sidebar .text-button').trigger('click')
    await flushPromises()
    expect(wrapper.get('.discover-ranking').text()).toContain('歌曲popular')
    expect(wrapper.get('#discover-latest').text()).toContain('歌曲latest')
  })

  it('fills empty picks and daily charts with public releases and labeled cumulative plays', async () => {
    const newest = song('最新')
    const sameCreator = { ...song('同歌手'), artistId: newest.artistId }
    const nextCreator = song('不同歌手')
    mocks.shelves.mockResolvedValue({ ...shelfData([]), listeningDataAvailable: false })
    mocks.list.mockImplementation(async (tab: string) => {
      if (tab === 'featured') return page([])
      if (tab === 'popular') return page([song('累计热门', 123), song('无播放', 0)])
      return page([newest, sameCreator, nextCreator])
    })
    const wrapper = await open()
    const featured = wrapper.get('#discover-featured')
    expect(featured.get('header').text()).toContain('新声推荐')
    expect(featured.findAll('.shelf-square .track-title').map(title => title.text())).toEqual(['歌曲最新', '歌曲不同歌手'])
    const hot = wrapper.get('#discover-today')
    expect(hot.get('header h2').text()).toBe('今日热歌')
    expect(hot.find('header p').exists()).toBe(false)
    expect(hot.findAll('.shelf-square .track-title').map(title => title.text())).toEqual(['歌曲累计热门'])
    expect(hot.get('.track-meta').text()).toBe('歌手累计热门')
    expect(wrapper.get('#discover-popular-title').text()).toBe('累计热歌榜')
  })

  it('does not fabricate featured songs or ranking positions for empty feeds', async () => {
    mocks.profile.mockRejectedValue(new Error('unavailable'))
    mocks.list.mockResolvedValue(page([]))
    mocks.shelves.mockResolvedValue(shelfData([]))
    const wrapper = await open()
    expect(wrapper.find('#discover-featured .shelf-tracks').exists()).toBe(false)
    expect(wrapper.find('.discover-ranking').exists()).toBe(false)
    expect(wrapper.find('.discover-hero-cover').exists()).toBe(false)
    expect(wrapper.get('#discover-latest').text()).toContain('暂时没有歌曲')
    expect(wrapper.get('.discover-hero-listen').attributes('aria-label')).toBe('试听 走了那么远')
  })

  it('preserves genre, search, paging and deduplication without filtering editorial recommendations', async () => {
    mocks.list.mockImplementation(async (tab: string, offset: number) => page(offset ? [song('latest'), song('第二页')] : [song(tab)], !offset))
    const wrapper = await open()
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    await wrapper.get('.discover-genre').setValue('folk')
    await flushPromises()
    await wrapper.get('input[type="search"]').setValue(' 海风 ')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(mocks.list).toHaveBeenLastCalledWith('latest', 0, 'folk', '海风')
    expect(wrapper.get('.discover-song-meta').text()).toBe('歌手latest')
    expect(wrapper.find('.discover-song-meta [aria-label]').exists()).toBe(false)
    await wrapper.get('.discover-more button').trigger('click')
    await flushPromises()
    expect(mocks.list).toHaveBeenLastCalledWith('latest', 1, 'folk', '海风')
    expect(wrapper.findAll('#discover-tracks .discover-song')).toHaveLength(2)
    expect(wrapper.find('.discover-hero').exists()).toBe(false)
    expect(wrapper.get('.discover-ranking').text()).toContain('歌曲popular')
    expect(wrapper.find('#discover-featured').exists()).toBe(false)
    await wrapper.get('.discover-back').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲popular')
  })

  it('ignores a late initial response after a newer search', async () => {
    const old = deferred<ReturnType<typeof page>>()
    mocks.list.mockImplementation((tab: string, _offset: number, _genre: string, query: string) => tab === 'latest' && !query ? old.promise : Promise.resolve(page([song(query || tab)])))
    const wrapper = await open()
    await wrapper.get('input[type="search"]').setValue('新搜索')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    old.resolve(page([song('旧结果')]))
    await flushPromises()
    expect(wrapper.get('#discover-tracks').text()).toContain('歌曲新搜索')
    expect(wrapper.get('#discover-tracks').text()).not.toContain('歌曲旧结果')
  })

  it('opens the public artist page from song bylines without starting playback', async () => {
    const release = song('单曲')
    mocks.list.mockResolvedValue(page([release]))
    mocks.shelves.mockResolvedValue({ ...shelfData([release]), genres: { 'global-pop': [release] } })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/artist/:id', name: 'artist-home', component: { template: '<div />' } },
        { path: '/:pathMatch(.*)*', component: { template: '<div />' } },
      ],
    })
    await router.push('/discover')
    const wrapper = mount(DiscoverPage, { global: { plugins: [router] } })
    wrappers.push(wrapper)
    await flushPromises()

    const expectedUrl = '/artist/' + encodeURIComponent(release.artistId)
    for (const selector of [
      '#discover-featured .track-artist',
      '#discover-latest .track-artist',
      '#discover-today .track-artist',
      '#discover-global-pop .shelf-square .track-artist',
      '#discover-global-pop .shelf-wide .track-artist',
      '.discover-ranking-info a:not(.discover-song-title-link)',
    ]) {
      const link = wrapper.get(selector)
      expect(link.attributes('href')).toBe(expectedUrl)
      expect(link.element.closest('button')).toBeNull()
    }
    await wrapper.get('#discover-latest .track-artist').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value).toMatchObject({ name: 'artist-home', params: { id: release.artistId } })
    expect(mocks.toggle).not.toHaveBeenCalled()
    expect(mocks.record).not.toHaveBeenCalled()

    const songLink = wrapper.get('#discover-latest .track-title')
    expect(songLink.attributes('href')).toBe('/discover/songs/' + encodeURIComponent(release.song.id) + '/1')
    await songLink.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe(songLink.attributes('href'))
    expect(mocks.toggle).not.toHaveBeenCalled()

    await wrapper.get('#discover-latest .shelf-track-play').trigger('click')
    expect(mocks.toggle.mock.lastCall![0].id).toBe(release.song.id)
  })

  it('hides song play counts, preserves ranking order and shows popular creator totals', async () => {
    mocks.shelves.mockResolvedValue(shelfData([song('每日第一', 202), song('每日第二', 300)]))
    mocks.list.mockImplementation(async (tab: string) => ({
      ...page([song(tab)]), artists: [{ artistId: 'a', stageName: '广场创作者', avatarKey: null, songs: 2, plays: 502 }],
    }))
    const wrapper = await open()
    expect(wrapper.findAll('#discover-today .track-title').map(row => row.text()))
      .toEqual(['歌曲每日第一', '歌曲每日第二'])
    expect(wrapper.findAll('.discover-ranking-info strong').map(row => row.text()))
      .toEqual(['歌曲每日第一', '歌曲每日第二'])
    expect(wrapper.get('#discover-today').text()).not.toMatch(/202|300|播放量/)
    expect(wrapper.get('.discover-ranking').text()).not.toMatch(/202|300/)
    expect(wrapper.get('#discover-artists .discover-side-row div span').text()).toBe('2 首作品 · 502 次播放')
  })

  it('plays the selected ranking queue, records playback once and refreshes the ranking', async () => {
    mocks.shelves.mockImplementation(async () => shelfData([song('共同作品', 12 + mocks.record.mock.calls.length), song('榜单第二')]))
    mocks.list.mockResolvedValue(page([song('共同作品')]))
    const wrapper = await open()
    expect(mocks.shelves).toHaveBeenCalledTimes(1)
    await wrapper.get('.discover-ranking-play').trigger('click')
    await flushPromises()
    expect(mocks.queue.mock.calls[0]![0].map((track: PlayableTrack) => track.id)).toEqual(['共同作品', '榜单第二'])
    expect(mocks.record).toHaveBeenCalledTimes(1)
    expect(mocks.shelves).toHaveBeenCalledTimes(2)
    await wrapper.get('.discover-ranking-play').trigger('click')
    await wrapper.get('.discover-ranking-play').trigger('click')
    await flushPromises()
    expect(mocks.record).toHaveBeenCalledTimes(1)
  })

  it('keeps failed playback out of play statistics and opens the actual playlist', async () => {
    mocks.toggle.mockImplementation(async () => undefined)
    const wrapper = await open()
    await wrapper.get('.discover-ranking-play').trigger('click')
    await flushPromises()
    expect(mocks.record).not.toHaveBeenCalled()
    const firstTitle = wrapper.get('.discover-playlist-title strong').text()
    await wrapper.get('.discover-playlist-tiles button').trigger('click')
    expect(wrapper.get('.test-playlist').text()).toContain(firstTitle)
    expect(wrapper.get('.test-playlist').attributes('hide-plays')).toBeDefined()
  })

  it('shows popular slides even when the featured request is still pending', async () => {
    const pending = deferred<ReturnType<typeof page>>()
    mocks.list.mockImplementation((tab: string) => tab === 'featured' ? pending.promise : Promise.resolve(page([song(tab)])))
    const wrapper = await open()
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲popular')
    expect(wrapper.get('.discover-ranking').text()).toContain('歌曲popular')
    pending.resolve(page([song('精选')]))
    await flushPromises()
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲popular')
  })

  it('plays a hero song using all visible tracks as its queue without starting audio on slide changes', async () => {
    mocks.list.mockImplementation(async (tab: string) => page(tab === 'popular' ? Array.from({ length: 7 }, (_, i) => song(`热门${i + 1}`)) : [song(tab)]))
    const wrapper = await open()
    await wrapper.get('[aria-label="查看推荐：歌曲热门4"]').trigger('click')
    expect(mocks.toggle).not.toHaveBeenCalled()
    expect(mocks.record).not.toHaveBeenCalled()
    await wrapper.get('.discover-hero-listen').trigger('click')
    await flushPromises()
    expect(mocks.toggle.mock.calls[0]![0].id).toBe('热门4')
    expect(mocks.queue.mock.calls[0]![0].map((track: PlayableTrack) => track.id)).toEqual([
      'vocal-zou-le-na-me-yuan', '热门1', '热门2', '热门3', 'prayer-beneath-the-stars', '热门4', 'd4b1ec5a-e68f-43e6-8624-226981ecef5c',
    ])
    expect(mocks.record).toHaveBeenCalledTimes(1)
  })

  it('rotates every 4 seconds, pauses on hover or focus and supports explicit pause and resume', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    mocks.list.mockImplementation(async (tab: string) => page(tab === 'popular' ? [song('热门一'), song('热门二')] : [song(tab)]))
    const wrapper = await open()
    await vi.advanceTimersByTimeAsync(3_999)
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    await vi.advanceTimersByTimeAsync(1)
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门一')
    await wrapper.get('.discover-hero').trigger('mouseenter')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门一')
    await wrapper.get('.discover-hero').trigger('mouseleave')
    await vi.advanceTimersByTimeAsync(4_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门二')
    await wrapper.get('.discover-hero').trigger('focusin')
    await vi.advanceTimersByTimeAsync(30_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门二')
    await wrapper.get('.discover-hero').trigger('focusout', { relatedTarget: null })
    await wrapper.get('[aria-label="暂停轮播"]').trigger('click')
    await vi.advanceTimersByTimeAsync(30_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲热门二')
    await wrapper.get('[aria-label="继续轮播"]').trigger('click')
    await vi.advanceTimersByTimeAsync(4_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('Prayer Beneath the Stars')
    await vi.advanceTimersByTimeAsync(4_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('Christmas Sky')
    expect(mocks.toggle).not.toHaveBeenCalled()
  })

  it('does not rotate while hidden and clears the timer when leaving the page', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    const wrapper = await open()
    expect(vi.getTimerCount()).toBe(1)
    visibility.mockReturnValue('hidden')
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(vi.getTimerCount()).toBe(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    visibility.mockReturnValue('visible')
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(vi.getTimerCount()).toBe(1)
    wrapper.unmount()
    wrappers.splice(wrappers.indexOf(wrapper), 1)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('respects reduced motion and keeps arrows available with only one popular song', async () => {
    mocks.profile.mockRejectedValue(new Error('unavailable'))
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() } as unknown as MediaQueryList)
    const wrapper = await open()
    expect(wrapper.findAll('.discover-hero-dots button')).toHaveLength(3)
    expect(vi.getTimerCount()).toBe(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('歌曲popular')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('Prayer Beneath the Stars')
    await wrapper.get('[aria-label="下一张推荐"]').trigger('click')
    expect(wrapper.get('.discover-hero h2').text()).toBe('走了那么远')
  })
})
