// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { expect, it, vi } from 'vitest'
import { computed } from 'vue'
import ExploreMusic from '../src/modules/home/components/ExploreMusic.vue'
import PlaylistDetails from '../src/modules/home/components/PlaylistDetails.vue'
import { getDiscoverShelves } from '../src/modules/artist/api/artist'
import { discoverAudioUrl } from '../src/modules/artist/api/discover-song'
import { readInviteStatus } from '../src/modules/beta-access/api'
import { editorialPreviewTrack } from '../src/modules/home/model/editorial-tracks'
import { tracks } from '../src/modules/home/model/tracks'
import { loadEditorialPage } from '../src/shared/http/editorial'
import { usePlayer } from '../src/shared/player/store'

vi.mock('../src/modules/artist/api/artist', async original => ({
  ...await original<typeof import('../src/modules/artist/api/artist')>(),
  getDiscoverShelves: vi.fn().mockResolvedValue({ listeningDataAvailable: true, today: [], vocal: [], genres: {} }),
}))
vi.mock('../src/modules/beta-access/api', async original => ({
  ...await original<typeof import('../src/modules/beta-access/api')>(),
  readInviteStatus: vi.fn().mockResolvedValue({ enabled: true, admitted: true, csrfToken: '', expiresAt: '' }),
}))
vi.mock('../src/shared/http/editorial', async original => ({
  ...await original<typeof import('../src/shared/http/editorial')>(),
  loadEditorialPage: vi.fn().mockResolvedValue({}),
}))
vi.mock('../src/modules/home/model/published-recommendations', () => ({
  useHouseRecommendations: () => computed(() => []),
  recordPreviewPlay: vi.fn(),
}))
vi.mock('../src/modules/home/model/hot-songs', async original => ({
  ...await original<typeof import('../src/modules/home/model/hot-songs')>(),
  loadHotSongs: vi.fn(),
  loadMyReactions: vi.fn(),
  signedIn: () => false,
}))

class PreviewAudio extends EventTarget {
  src = ''
  paused = true
  duration = 30
  currentTime = 0
  getAttribute() { return this.src || null }
  removeAttribute() { this.src = '' }
  load() {}
  pause() { this.paused = true }
  async play() {
    this.paused = false
    this.dispatchEvent(new Event('play'))
  }
}

it('converts an uploaded editorial song into a playable track with the supplied lyrics', () => {
  const id = '4c487bd7-77be-4afd-b75f-5501a0dd6a21'
  const upload = {
    ref: { source: 'UPLOADED' as const, id, version: 0 },
    title: '运营曲目', artist: '运营艺人', audio: '/api/public/editorial/uploads/' + id + '/audio', cover: '/cover.svg',
  }
  const plain = editorialPreviewTrack({ ...upload, lyrics: '第一句\n第二句' }, [])
  expect(plain.audio).toBe(upload.audio)
  expect(plain.lyrics).toBe('第一句\n第二句')
  expect(plain.lyricLines).toEqual([])
  const timed = editorialPreviewTrack({ ...upload, lyrics: '[00:03.50]第二句\n[00:01.20]第一句' }, [])
  expect(timed.lyricLines?.[0]).toEqual({ start: 1.2, end: 3.5, text: '第一句' })
  expect(timed.lyricLines?.[1]?.text).toBe('第二句')
})

it('hides sample and editorial play counts when opening a Discover playlist', async () => {
  const sample = tracks[0]!
  const upload = { ...sample, id: 'editorial-upload', editorialUpload: true, editorialCounts: { plays: 42, likes: 7 } }
  const wrapper = mount(PlaylistDetails, {
    props: { playlist: { id: 'test', title: '测试歌单', subtitle: '', cover: sample.cover, tracks: [sample, upload] }, hidePlays: true },
    global: { plugins: [createPinia()], stubs: { RouterLink: true } },
  })
  try {
    const rows = document.querySelectorAll('.playlist-dialog .hot-song-meta')
    expect(rows).toHaveLength(2)
    expect(rows[0]?.textContent).not.toContain('播放量')
    expect(rows[1]?.textContent).toBe('点赞 7')
    await wrapper.setProps({ hidePlays: false })
    expect(rows[0]?.textContent).toContain('播放量')
    expect(rows[1]?.textContent).toBe('42 次播放 · 点赞 7')
  } finally {
    wrapper.unmount()
  }
})

it('renders a formally published home playlist for a visitor without an invite', async () => {
  // ExploreMusic requests Discover before Home. No draft data is supplied to either public response.
  vi.mocked(loadEditorialPage).mockResolvedValueOnce({}).mockResolvedValueOnce({
    'home.trending.mandopop': { enabled: true, version: 2, tracks: [{
      ref: { source: 'UPLOADED', id: 'public-home-upload', version: 0 },
      title: '正式发布的首页歌曲', artist: '运营艺人', audio: '/api/public/editorial/uploads/public-home-upload/audio', cover: '/public-cover.jpg',
    }] },
  })
  const wrapper=mount(ExploreMusic,{global:{plugins:[createPinia()],stubs:{RouterLink:true}}})
  try {
    await flushPromises()
    const card=wrapper.findAll('.playlist-card').find(item=>item.get('h3').text()==='华语流行')!
    expect(card.findAll('.explore-track-copy strong').map(item=>item.text())).toEqual(['正式发布的首页歌曲'])
    expect(wrapper.text()).not.toContain('仅草稿歌名')
  } finally { wrapper.unmount() }
})

it('loads public recommendations without requesting beta admission', async () => {
  vi.mocked(readInviteStatus).mockClear()
  const wrapper = mount(ExploreMusic, { global: { plugins: [createPinia()], stubs: { RouterLink: true } } })
  try {
    await flushPromises()
    expect(wrapper.find('.explore-music').exists()).toBe(true)
    expect(loadEditorialPage).toHaveBeenCalledWith('discover', true, expect.any(Function))
    expect(readInviteStatus).not.toHaveBeenCalled()
  } finally {
    wrapper.unmount()
  }
})

function publishedGenreTrack(id: string, title: string) {
  return { artistId: 'artist-' + id, stageName: '公开歌手', publishedAt: '2026-11-30T00:00:00Z',
    song: { id, version: 1, title, hasCover: false } }
}

const jazzTrack = publishedGenreTrack('public-jazz', '公开爵士')
const rockTrack = publishedGenreTrack('public-rock', '公开摇滚')

function publishGenreFixtures() {
  vi.mocked(getDiscoverShelves).mockResolvedValueOnce({
    listeningDataAvailable: true, today: [], vocal: [],
    genres: { 'jazz-soul': [jazzTrack], rock: [rockTrack] },
  })
}

it('expands the remaining inspiration playlists only after clicking More', async () => {
  publishGenreFixtures()
  const wrapper = mount(ExploreMusic, { global: { plugins: [createPinia()], stubs: { RouterLink: true } } })
  try {
    await flushPromises()
    const toggle = wrapper.get('.explore-playlists-toggle')
    const playlistTitles = () => wrapper.findAll('.playlist-card h3').map(heading => heading.text())
    expect(playlistTitles()).toEqual(['欧美流行', 'Hip-Hop&R&B', '华语流行', '电子'])
    expect(toggle.text()).toBe('更多')
    expect(toggle.attributes('aria-expanded')).toBe('false')

    await toggle.trigger('click')
    expect(playlistTitles()).toEqual(['欧美流行', 'Hip-Hop&R&B', '华语流行', '电子', '独立摇滚', '爵士与灵魂乐'])
    expect(toggle.text()).toBe('收起')
    expect(toggle.attributes('aria-expanded')).toBe('true')

    await toggle.trigger('click')
    expect(wrapper.findAll('.playlist-card')).toHaveLength(4)
    await wrapper.findAll('nav button').find(button => button.text() === '爵士')!.trigger('click')
    expect(wrapper.findAll('.playlist-card')).toHaveLength(1)
    expect(wrapper.find('.explore-playlists-toggle').exists()).toBe(false)
  } finally {
    wrapper.unmount()
  }
})

it('omits More when there are exactly four inspiration playlists', async () => {
  const disabledSlot = { enabled: false, version: 1, tracks: [] }
  vi.mocked(loadEditorialPage).mockResolvedValueOnce({
    'discover.genre.rock': disabledSlot,
    'discover.genre.jazz-soul': disabledSlot,
  })
  const wrapper = mount(ExploreMusic, { global: { plugins: [createPinia()], stubs: { RouterLink: true } } })
  try {
    await flushPromises()
    expect(wrapper.findAll('.playlist-card')).toHaveLength(4)
    expect(wrapper.find('.explore-playlists-toggle').exists()).toBe(false)
  } finally {
    wrapper.unmount()
  }
})

it('opens the corresponding Discover genre playlist and queues its songs from the home filters', async () => {
  publishGenreFixtures()
  vi.stubGlobal('Audio', PreviewAudio)
  const pinia = createPinia()
  const player = usePlayer(pinia)
  const wrapper = mount(ExploreMusic, { global: { plugins: [pinia], stubs: { RouterLink: true } } })
  try {
    await flushPromises()
    await wrapper.findAll('nav button').find(button => button.text() === '爵士')!.trigger('click')
    expect(wrapper.findAll('.playlist-card h3').map(heading => heading.text())).toEqual(['爵士与灵魂乐'])
    await wrapper.get('.explore-track-row').trigger('click')
    expect(player.tracks.map(song => song.title)).toContain(jazzTrack.song.title)
    expect(player.current?.audio).toBe(discoverAudioUrl(jazzTrack.song))

    await wrapper.findAll('nav button').find(button => button.text() === '摇滚')!.trigger('click')
    expect(wrapper.findAll('.playlist-card h3').map(heading => heading.text())).toEqual(['独立摇滚'])
    await wrapper.get('.explore-track-row').trigger('click')
    expect(player.tracks.map(song => song.title)).toContain(rockTrack.song.title)
    expect(player.tracks.map(song => song.title)).not.toContain(jazzTrack.song.title)
    expect(player.current?.audio).toBe(discoverAudioUrl(rockTrack.song))
  } finally {
    wrapper.unmount()
    player.reset()
    vi.unstubAllGlobals()
  }
})

it('honors configured Discover playlists and shows public genre releases to visitors', async () => {
  vi.mocked(loadEditorialPage).mockResolvedValueOnce({
    'discover.genre.jazz-soul': {
      enabled: true, version: 1,
      tracks: [{
        ref: { source: 'UPLOADED', id: 'test-jazz', version: 0 },
        title: '运营爵士', artist: '爵士乐手', audio: '/jazz.mp3', cover: '/jazz.jpg',
      }],
    },
  })
  vi.mocked(getDiscoverShelves).mockResolvedValueOnce({
    listeningDataAvailable: true, today: [], vocal: [],
    genres: { rock: [{ artistId: 'artist-rock', stageName: '摇滚乐手', publishedAt: '2026-11-30T00:00:00Z', song: {
      id: 'public-rock', version: 1, title: '公开摇滚', hasCover: false,
    } }] },
  })
  const wrapper = mount(ExploreMusic, { global: { plugins: [createPinia()], stubs: { RouterLink: true } } })
  try {
    await flushPromises()
    await wrapper.findAll('nav button').find(button => button.text() === '爵士')!.trigger('click')
    expect(wrapper.findAll('.explore-track-copy strong').map(title => title.text())).toEqual(['运营爵士'])

    await wrapper.findAll('nav button').find(button => button.text() === '摇滚')!.trigger('click')
    expect(wrapper.text()).toContain('公开摇滚')
    expect(wrapper.text()).not.toContain('Cardboard Corners')
  } finally {
    wrapper.unmount()
  }
})

it('plays the complete ranked recommendation playlist even when the home preview is filtered', async () => {
  vi.stubGlobal('Audio', PreviewAudio)
  const pinia = createPinia()
  const player = usePlayer(pinia)
  const wrapper = mount(ExploreMusic, {
    attachTo: document.body,
    global: { plugins: [pinia], stubs: { RouterLink: true } },
  })
  try {
    await flushPromises()
    await wrapper.findAll('nav button').find(button => button.text() === '轻音乐')!.trigger('click')
    const card = wrapper.findAll('.playlist-card').find(section => section.get('h3').text() === '华语流行')!
    expect(card.findAll('.explore-track-row')).toHaveLength(1)
    await card.get('.explore-track-row').trigger('click')
    expect(player.current?.id).toBe('river-instrumental')
    expect(player.tracks).toHaveLength(14)
    expect(player.tracks.some(song => song.id === 'feng-ye-xing')).toBe(true)

    await card.get('.playlist-more').trigger('click')
    const dialog = document.querySelector<HTMLDialogElement>('.playlist-dialog')!
    expect(Array.from(dialog.querySelectorAll('.explore-track-copy strong')).map(title => title.textContent))
      .toEqual(player.tracks.map(song => song.title))
    const repeat = dialog.querySelector<HTMLButtonElement>('.mode-trigger')!
    expect(repeat.disabled).toBe(false)
    repeat.click()
    await flushPromises()
    Array.from(dialog.querySelectorAll('.mode-options button')).find(option => option.textContent?.trim() === '列表循环')!
      .dispatchEvent(new Event('click', { bubbles: true }))
    await flushPromises()
    expect(player.repeatMode).toBe('list')
    expect(repeat.getAttribute('aria-label')).toBe('播放模式：列表循环')
  } finally {
    wrapper.unmount()
    player.reset()
    vi.unstubAllGlobals()
  }
})
