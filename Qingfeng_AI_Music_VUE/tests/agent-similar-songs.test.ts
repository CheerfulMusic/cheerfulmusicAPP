// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { computed } from 'vue'
import AgentSimilarSongs from '../src/modules/agent/components/AgentSimilarSongs.vue'
import { getDiscoverShelves, listDiscoverSongs, recordDiscoverPlay, type DiscoverSong } from '../src/modules/artist/api/artist'
import { usePreviewTracks, type PreviewTrack } from '../src/modules/home/model/tracks'
import { recordPlay } from '../src/modules/home/model/hot-songs'
import { setLocale } from '../src/shared/i18n'
import { usePlayer, type PlayableTrack } from '../src/shared/player/store'
import type { DiscoverShelfTrack } from '../src/modules/artist/model/discover-shelves'

const editorial = vi.hoisted(() => ({ jazz: [] as DiscoverShelfTrack[], rock: [] as DiscoverShelfTrack[] }))

vi.mock('../src/modules/artist/api/artist', async original => ({
  ...await original<typeof import('../src/modules/artist/api/artist')>(),
  getDiscoverShelves: vi.fn(), listDiscoverSongs: vi.fn(), recordDiscoverPlay: vi.fn(),
}))
vi.mock('../src/modules/home/model/tracks', async original => ({
  ...await original<typeof import('../src/modules/home/model/tracks')>(),
  usePreviewTracks: vi.fn(),
}))
vi.mock('../src/modules/home/model/hot-songs', async original => ({
  ...await original<typeof import('../src/modules/home/model/hot-songs')>(),
  recordPlay: vi.fn(),
}))
vi.mock('../src/modules/artist/model/discover-genre-tracks', () => ({
  discoverJazzRows: editorial.jazz, discoverRockRows: editorial.rock,
}))
function release(id: string, genre = 'rock', version = 1): DiscoverSong {
  return {
    artistId: `artist-${id}`, stageName: `歌手-${id}`, genre, publishedAt: '2026-11-20T00:00:00Z',
    song: { id, version, title: `广场歌曲-${id}`, hasCover: true, coverVersion: 'cover-2' },
  }
}
function preview(id: string, genre = 'pop'): PreviewTrack {
  return {
    id, title: `试听歌曲-${id}`, cover: `/media/${id}.jpg`, audio: `/media/${id}.mp3`,
    provenance: 'SAMPLE', recipient: '', subtitle: '', style: genre, occasion: '', description: '',
    quote: '', category: genre, genre, durationSeconds: 180, filters: [genre], tags: [genre],
  }
}

let view: VueWrapper | undefined
let player: ReturnType<typeof usePlayer>
let previews: PreviewTrack[]
const list = vi.mocked(listDiscoverSongs)
const shelves = vi.mocked(getDiscoverShelves)
const songs = () => view!.findAll('button.similar-song')
const song = (title: string) => songs().find(row => row.text().includes(title))!
const filter = (label: string) => view!.findAll('button.similar-filter').find(row => row.text().includes(label))!
async function open(current?: PlayableTrack) {
  view = mount(AgentSimilarSongs, { props: { current } })
  await flushPromises()
}
beforeEach(() => {
  vi.resetAllMocks()
  editorial.jazz.length = 0
  editorial.rock.length = 0
  setLocale('zh-CN')
  setActivePinia(createPinia())
  player = usePlayer()
  vi.spyOn(player, 'toggle').mockResolvedValue(undefined)
  previews = [preview('local-pop'), preview('local-folk', 'folk')]
  vi.mocked(usePreviewTracks).mockImplementation(() => computed(() => previews.map(row => ({
    ...row, titleKey: row.titleKey, genre: row.genre ?? row.category,
  }))))
  list.mockResolvedValue({ songs: [], hasMore: false })
  shelves.mockResolvedValue({ listeningDataAvailable: true, today: [], vocal: [], genres: {} })
})
afterEach(() => { view?.unmount(); view = undefined })

it('offers 24 recommendations initially and expands the list without including the current song', async () => {
  previews = Array.from({ length: 31 }, (_, i) => preview(`pop-${i}`))
  await open(previews[0])
  expect(songs()).toHaveLength(24)
  expect(songs().some(row => row.text().includes(previews[0]!.title))).toBe(false)
  await view!.get('button.similar-more').trigger('click')
  await flushPromises()
  expect(songs()).toHaveLength(30)
  expect(new Set(songs().map(row => row.text())).size).toBe(30)
  expect(view!.find('button.similar-more').exists()).toBe(false)
  expect(player.toggle).not.toHaveBeenCalled()
})

it('filters by musical style and queues public releases with their artist and version metadata', async () => {
  const a = release('rock-a', 'rock', 4), b = release('rock-b', 'rock', 7)
  const folk = release('folk-c', 'folk')
  list.mockResolvedValue({ songs: [a, b, folk], hasMore: false })
  shelves.mockResolvedValue({ listeningDataAvailable: true, today: [a], vocal: [], genres: { rock: [a, b] } })
  await open(previews[0])
  expect(song(a.song.title).text()).toContain(a.stageName)
  await filter('摇滚').trigger('click')
  expect(songs()).toHaveLength(2)
  expect(view!.text()).not.toContain(folk.song.title)
  await song(a.song.title).trigger('click')
  await flushPromises()
  expect(player.tracks.map(track => track.audio)).toEqual([
    '/api/public/artists/artist-rock-a/songs/rock-a/4/audio',
    '/api/public/artists/artist-rock-b/songs/rock-b/7/audio',
  ])
  expect(player.tracks[0]?.publication).toEqual({ artistId: a.artistId, stageName: a.stageName, song: a.song })
  expect(player.toggle).toHaveBeenCalledExactlyOnceWith(player.tracks[0])
  await filter('全部风格').trigger('click')
  expect(song(folk.song.title).exists()).toBe(true)
  expect(song(previews[1]!.title).exists()).toBe(true)
})

it('keeps local songs available after a public-feed error and retries successfully', async () => {
  const a = release('recovered', 'folk')
  list.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ songs: [a], hasMore: false })
  shelves.mockRejectedValueOnce(new Error('offline'))
  await open()
  expect(songs()).toHaveLength(2)
  await song(previews[0]!.title).trigger('click')
  expect(player.toggle).toHaveBeenCalledOnce()
  await view!.get('button.similar-retry').trigger('click')
  await flushPromises()
  expect(song(a.song.title).exists()).toBe(true)
  expect(view!.find('button.similar-retry').exists()).toBe(false)
  expect(list.mock.calls.map(call => call[1])).toEqual([0, 0])
})

it('advances pagination by returned rows while showing duplicate releases only once', async () => {
  previews = []
  const a = release('page-a'), b = release('page-b'), c = release('page-c')
  list.mockResolvedValueOnce({ songs: [a, b], hasMore: true })
    .mockResolvedValueOnce({ songs: [b, c], hasMore: false })
  await open()
  expect(songs()).toHaveLength(2)
  await view!.get('button.similar-more').trigger('click')
  await flushPromises()
  expect(songs()).toHaveLength(3)
  expect(list.mock.calls).toEqual([['popular', 0, '', ''], ['popular', 2, '', '']])
  await song(c.song.title).trigger('click')
  expect(player.tracks.map(track => track.id)).toEqual([a.song.id, b.song.id, c.song.id])
  expect(view!.find('button.similar-more').exists()).toBe(false)
})

it('does not carry a late response from an unmounted panel into a new panel', async () => {
  let resolveFirst!: (value: Awaited<ReturnType<typeof listDiscoverSongs>>) => void
  list.mockImplementationOnce(() => new Promise(resolve => { resolveFirst = resolve }))
    .mockResolvedValueOnce({ songs: [release('fresh')], hasMore: false })
  await open()
  view!.unmount()
  view = undefined
  await open()
  resolveFirst({ songs: [release('stale')], hasMore: true })
  await flushPromises()
  expect(song('广场歌曲-fresh').exists()).toBe(true)
  expect(view!.text()).not.toContain('广场歌曲-stale')
  expect(list).toHaveBeenCalledTimes(2)
  expect(player.toggle).not.toHaveBeenCalled()
})

it('localizes style filters while keeping authored titles and unclassified music intact', async () => {
  setLocale('en')
  const unknown = release('unknown-style', 'ambient-drone')
  list.mockResolvedValue({ songs: [unknown], hasMore: false })
  await open()
  expect(filter('All styles').exists()).toBe(true)
  expect(filter('Pop').exists()).toBe(true)
  await filter('Other styles').trigger('click')
  expect(songs()).toHaveLength(1)
  expect(song(unknown.song.title).text()).toContain(unknown.stageName)
  expect(songs()[0]!.text()).toContain('Discover')
})

it('does not count either a public song or preview when playback fails to start', async () => {
  const a = release('failed-play', 'rock')
  list.mockResolvedValue({ songs: [a], hasMore: false })
  vi.mocked(player.toggle).mockImplementation(async track => {
    player.current = track
    player.playing = false
    player.error = 'Audio unavailable'
  })
  await open()
  await song(a.song.title).trigger('click')
  await flushPromises()
  await song(previews[0]!.title).trigger('click')
  await flushPromises()
  expect(player.toggle).toHaveBeenCalledTimes(2)
  expect(recordDiscoverPlay).not.toHaveBeenCalled()
  expect(recordPlay).not.toHaveBeenCalled()
})

it('includes Discover editorial songs with their real style, artist, and playable audio', async () => {
  const actual = await vi.importActual<typeof import('../src/modules/artist/model/discover-genre-tracks')>(
    '../src/modules/artist/model/discover-genre-tracks',
  )
  const rock = actual.discoverRockRows[0]!, jazz = actual.discoverJazzRows[0]!
  editorial.rock.push(rock)
  editorial.jazz.push(jazz)
  previews = [preview(rock.track.id, 'rock')]
  await open()
  await filter('摇滚').trigger('click')
  expect(songs()).toHaveLength(1)
  expect(song(rock.track.title).text()).toContain(rock.stageName)
  expect(song(rock.track.title).get('.similar-source').text()).toContain('广场')
  await filter('爵士').trigger('click')
  expect(songs()).toHaveLength(1)
  expect(song(jazz.track.title).text()).toContain(jazz.stageName)
  await song(jazz.track.title).trigger('click')
  expect(player.tracks).toHaveLength(1)
  expect(player.tracks[0]?.audio).toBe(jazz.track.audio)
  expect(player.toggle).toHaveBeenCalledExactlyOnceWith(player.tracks[0])
})
