// @vitest-environment happy-dom
import { flushPromises, shallowMount } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import EventPage from '../src/modules/music-events/EventPage.vue'
import { newYorkSummit } from '../src/modules/music-events/event'

vi.mock('../src/modules/music-events/use-summit-access', () => ({ useSummitAccess: () => ({}) }))
vi.mock('../src/shared/ui/BrandLogo.vue', () => ({ default: { template: '<span />' } }))
vi.mock('../src/shared/player/store', () => ({ usePlayer: () => ({}) }))
vi.mock('../src/modules/artist/api/artist', () => ({ getDiscoverShelves: async () => ({ summit: [] }) }))
vi.mock('../src/modules/home/model/hot-songs', () => ({
  loadHotSongs: async () => {},
  hotStat: (id: string) => ({ plays: id === 'counted' ? 31 : 0, likes: 0 }),
}))

it('omits both creator names and placeholder credits from playlist rows while retaining counts', async () => {
  const recording = { audio: '/music.mp3', cover: '/cover.jpg', durationSeconds: 87, createdAt: '2026-12-01T12:00:00Z' }
  const wrapper = shallowMount(EventPage, {
    props: { event: { ...newYorkSummit, editorialPlacement: undefined, recordings: [
      { ...recording, id: 'counted', title: 'First song', credit: 'Example artist' },
      { ...recording, id: 'uncounted', title: 'Second song', credit: '无' },
    ] } },
    global: { stubs: { RouterLink: true, EditorialCounts: false } },
  })
  try {
    await flushPromises()
    const rows = wrapper.findAll('#event-playlist-tracks .event-track-name')
    expect(rows.map(row => row.get('strong').text())).toEqual(['First song', 'Second song'])
    expect(rows[0]!.get('small').text()).toContain('31')
    expect(rows[0]!.text()).not.toContain('Example artist')
    expect(rows[1]!.text()).toBe('Second song')
    expect(rows[1]!.find('small').exists()).toBe(false)
  } finally {
    wrapper.unmount()
  }
})
