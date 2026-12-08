// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createApp, h, nextTick, reactive, type App } from 'vue'
import GlobalPlayer from '../src/shared/player/GlobalPlayer.vue'
import { updateMusicMembership } from '../src/shared/identity/music-membership'
import type { PlaybackLyrics } from '../src/modules/works/api/detail'
import { lyricsSource } from '../src/shared/player/current-lyrics'
import discoverMedia from '../src/modules/artist/model/discover-media.json'
import summitRecordings from '../src/modules/music-events/new-york-recordings.json'
import summitLyrics from '../src/modules/music-events/new-york-lyrics.json'
import { tracks } from '../src/modules/home/model/tracks'
import { vocalPerformanceRows } from '../src/modules/artist/model/vocal-performances'
import { discoverJazzRows, discoverRockRows } from '../src/modules/artist/model/discover-genre-tracks'
const api = vi.hoisted(() => ({ get: vi.fn(), sync: vi.fn(), public: vi.fn() }))
vi.mock('../src/modules/works/api/detail', () => ({ getPlaybackLyrics: api.get, syncPlaybackLyrics: api.sync }))
vi.mock('../src/shared/http/api-client', () => ({ currentCreatorId: () => 'owner', requestJson: api.public, apiUrl: (path: string) => '/api/' + path }))
vi.mock('../src/shared/player/store', () => ({ usePlayer: () => player }))
let player: any, app: App | undefined
const lines = [{ text: '第一句唱词', start: 10, end: 15 }, { text: '第二句唱词', start: 18, end: 24 }]
const snapshot = (status: PlaybackLyrics['status'] = 'READY', canSync = false): PlaybackLyrics =>
  ({ status, text: '已归档歌词', canSync, lines: status === 'READY' ? lines : [] })
const track = (id = 'one') => ({ id, title: '我的歌曲', cover: '/cover.png', audio: `/api/app/works/work/audio/${id}` })
async function flush() { for (let i = 0; i < 20; i++) await nextTick() }
function mount() { app = createApp({ render: () => h(GlobalPlayer) }); app.mount(document.body.appendChild(document.createElement('div'))) }
beforeEach(() => {
  vi.useFakeTimers(); vi.clearAllMocks(); sessionStorage.clear()
  player = reactive({ current: track(), playing: true, starting: false, buffering: false, error: '', time: 0, duration: 30,
    seekVersion: 0,
    volume: 0.6, muted: false, hasQueue: true, repeatMode: 'default', setRepeatMode: vi.fn(), toggle: vi.fn(), next: vi.fn(), seek: vi.fn(), close: vi.fn(), setVolume: vi.fn(), toggleMute: vi.fn() })
  api.get.mockResolvedValue(snapshot()); api.public.mockResolvedValue(snapshot()); api.sync.mockResolvedValue(snapshot())
  Object.defineProperty(window, 'matchMedia', { configurable: true, value: vi.fn(() => Object.assign(new EventTarget(), { matches: false })) })
  Object.defineProperty(HTMLElement.prototype, 'scrollTo', { configurable: true, value: vi.fn() })
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function(this: HTMLElement) {
    const top = this.dataset.line ? 100 + Number(this.dataset.line) * 80 : 100
    return { top, left: 0, right: 300, bottom: top + 40, width: 300, height: 40, x: 0, y: top, toJSON() {} }
  })
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', { configurable: true, get() { return 200 } })
  Object.defineProperty(HTMLElement.prototype, 'offsetHeight', { configurable: true, get() { return 40 } })
})
afterEach(() => { app?.unmount(); app = undefined; document.body.innerHTML = ''; updateMusicMembership(false); vi.useRealTimers(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

it('uses the compact controls on mobile and collapses the sheet without stopping playback', async () => {
  vi.stubGlobal('matchMedia', () => Object.assign(new EventTarget(), { matches: true }))
  player.time = 12
  player.duration = 40
  mount(); await flush()
  const mini = document.querySelector<HTMLElement>('.q-mobile-player')!
  const sheet = mini.querySelector('dialog')!
  if (!sheet.showModal) {
    sheet.showModal = () => { sheet.open = true }
    sheet.close = () => { sheet.open = false }
  }
  expect(document.querySelector('.q-player')).toBeNull()
  expect(mini.style.getPropertyValue('--q-progress')).toBe('30%')
  mini.querySelector<HTMLButtonElement>('.q-mobile-entry')!.click()
  expect(sheet.open).toBe(true)
  sheet.querySelector<HTMLButtonElement>('button[title="歌词全文"]')!.click()
  await flush()
  expect(sheet.querySelector('#q-mobile-lyrics')?.textContent).toContain('第二句唱词')
  sheet.querySelector<HTMLButtonElement>('.q-mobile-collapse')!.click()
  await flush()
  expect(sheet.open).toBe(false)
  expect(sheet.querySelector('#q-mobile-lyrics')).toBeNull()
  expect(player.close).not.toHaveBeenCalled()
  expect(player.playing).toBe(true)
  mini.querySelector<HTMLButtonElement>('[aria-label="下一首"]')!.click()
  expect(player.next).toHaveBeenCalledOnce()

  mini.querySelector<HTMLButtonElement>('.q-mobile-entry')!.click()
  player.guestPreview = true
  await flush()
  expect(sheet.querySelector<HTMLInputElement>('.q-mobile-progress')!.max).toBe('30')
  player.previewPrompt = true
  await flush()
  expect(sheet.open).toBe(false)
})

it.each([false, true])('previews a progress drag and seeks only once on release (mobile=%s)', async mobile => {
  vi.stubGlobal('matchMedia', () => Object.assign(new EventTarget(), { matches: mobile }))
  player.time = 12
  player.duration = 180
  player.seek = vi.fn((time: number) => { player.time = time })
  mount(); await flush()
  const slider = document.querySelector<HTMLInputElement>('input[aria-label="播放进度"]')!
  for (const value of [25, 52, 90]) {
    slider.value = String(value)
    slider.dispatchEvent(new Event('input', { bubbles: true }))
    await flush()
  }
  expect(player.seek).not.toHaveBeenCalled()
  expect(player.time).toBe(12)
  expect(document.body.textContent).toContain('01:30')
  player.time = 13; await flush()
  expect(slider.value).toBe('90')
  slider.dispatchEvent(new Event('change', { bubbles: true })); await flush()
  expect(player.seek).toHaveBeenCalledExactlyOnceWith(90)
  player.time = 91; await flush()
  expect(slider.value).toBe('91')

  player.seek.mockClear()
  slider.value = '100'
  slider.dispatchEvent(new Event('input', { bubbles: true }))
  slider.dispatchEvent(new Event('change', { bubbles: true })); await flush()
  expect(player.seek).toHaveBeenCalledExactlyOnceWith(100)
})

it('does not cancel a pointer commit when WebKit blurs the range before release', async () => {
  player.duration = 180
  mount(); await flush()
  const slider = document.querySelector<HTMLInputElement>('input[aria-label="播放进度"]')!
  slider.dispatchEvent(new Event('pointerdown', { bubbles: true }))
  slider.value = '90'
  slider.dispatchEvent(new Event('input', { bubbles: true }))
  slider.dispatchEvent(new Event('blur')); await flush()
  expect(slider.value).toBe('90')
  expect(player.seek).not.toHaveBeenCalled()
  slider.dispatchEvent(new Event('pointerup', { bubbles: true }))
  slider.dispatchEvent(new Event('change', { bubbles: true }))
  expect(player.seek).toHaveBeenCalledExactlyOnceWith(90)
})

it.each(['blur', 'pointercancel', 'track-change'])('discards a pending progress drag on %s', async action => {
  player.duration = 180
  player.time = 12
  mount(); await flush()
  const slider = document.querySelector<HTMLInputElement>('input[aria-label="播放进度"]')!
  slider.value = '90'
  slider.dispatchEvent(new Event('input', { bubbles: true })); await flush()
  if (action === 'track-change') player.current = track('two')
  else slider.dispatchEvent(new Event(action, { bubbles: true }))
  player.time = 14; await flush()
  expect(slider.value).toBe('14')
  slider.dispatchEvent(new Event('change', { bubbles: true }))
  expect(player.seek).not.toHaveBeenCalled()
})

it('keeps Discover lyrics in the same publication scope as the audio', () => {
  expect(lyricsSource('/api/public/discover/songs/release/4/audio')).toEqual({
    kind: 'public', path: 'public/discover/songs/release/4/lyrics',
  })
  expect(lyricsSource('/api/public/artists/person/songs/release/4/profile-audio')).toEqual({
    kind: 'public', path: 'public/artists/person/songs/release/4/profile-lyrics',
  })
})

it('follows exact singing boundaries, pause and seek without showing provenance', async () => {
  mount(); await flush(); expect(document.body.textContent).toContain('前奏…')
  player.time = 10; await flush(); expect(document.body.textContent).toContain('第一句唱词')
  player.playing = false; await flush(); expect(document.body.textContent).toContain('第一句唱词')
  player.time = 16; await flush(); expect(document.body.textContent).toContain('间奏…')
  player.time = 20; await flush(); expect(document.body.textContent).toContain('第二句唱词')
  player.time = 12; await flush(); expect(document.body.textContent).toContain('第一句唱词')
  player.time = 25; await flush(); expect(document.body.textContent).toContain('尾奏…')
  expect(document.body.textContent).not.toMatch(/AI生成作品|示例歌曲试听/)
})
it.each([false, true])('the full player lyrics follow, seek and resume after manual scroll (mobile=%s)', async mobile => {
  vi.stubGlobal('matchMedia', () => Object.assign(new EventTarget(), { matches: mobile }))
  player.seek = vi.fn((time: number) => { player.time = time; player.seekVersion++ })
  mount(); await flush()
  if (mobile) {
    const sheet = document.querySelector<HTMLDialogElement>('dialog')!
    sheet.showModal ||= () => { sheet.open = true }
    sheet.close ||= () => { sheet.open = false }
    document.querySelector<HTMLButtonElement>('.q-mobile-entry')!.click()
    sheet.querySelector<HTMLButtonElement>('button[title="歌词全文"]')!.click()
  } else document.querySelector<HTMLButtonElement>('.q-player-lyric-summary button')!.click()
  await flush()
  const body = document.querySelector<HTMLElement>('.q-player-lyrics-body')!
  const scroll = vi.mocked(body.scrollTo)
  player.time = 12; await flush()
  expect(body.querySelector('.active')?.textContent).toContain('第一句唱词')
  player.time = 20; await flush()
  expect(body.querySelector('.active')?.textContent).toContain('第二句唱词')
  expect(scroll).toHaveBeenCalled()
  player.playing = false; await flush()
  expect(body.querySelector('.active')?.textContent).toContain('第二句唱词')
  body.dispatchEvent(new Event('wheel')); scroll.mockClear()
  player.time = 12; await flush()
  expect(scroll).not.toHaveBeenCalled()
  expect(document.body.textContent).toContain('回到正在唱的歌词')
  player.seekVersion++; await flush()
  expect(scroll).toHaveBeenCalled()
  expect(document.body.textContent).not.toContain('回到正在唱的歌词')
  body.querySelector<HTMLButtonElement>('[data-line="1"] button')!.click(); await flush()
  expect(player.seek).toHaveBeenLastCalledWith(18)
  player.time = 16; await flush(); expect(body.querySelector('.active')).toBeNull()
  player.time = 25; await flush(); expect(body.querySelector('.active')).toBeNull()
  expect(api.sync).not.toHaveBeenCalled()
})
it('explains a long queue with words, refreshes on visibility return and never resubmits', async () => {
  api.get.mockResolvedValue(snapshot('PREPARING'))
  player.current = { ...track(), lyrics: '第一句原词\n第二句原词' }
  mount(); await flush()
  expect(document.querySelector('.q-player-lyric-summary')?.textContent).toContain('歌词准备中')
  await vi.advanceTimersByTimeAsync(184000); await flush()
  expect(document.body.textContent).toContain('歌词仍在准备，可刷新查看进度。')
  expect([...document.querySelectorAll('button')].some(button => button.textContent === '刷新歌词')).toBe(true)
  api.get.mockResolvedValue(snapshot())
  Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'visible' })
  document.dispatchEvent(new Event('visibilitychange')); await flush()
  player.time = 20; await flush()
  expect(document.querySelector('.q-player-lyric-summary')?.textContent).toContain('第二句唱词')
  expect(api.sync).not.toHaveBeenCalled()
})
it('a late response for a previous version never replaces the new lyric', async () => {
  let finish!: (value: PlaybackLyrics) => void
  api.get.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  mount(); await flush(); player.current = track('two'); await flush(); player.time = 20; await flush()
  finish({ ...snapshot(), lines: [{ text: '上一版本不能出现', start: 0, end: 100 }] }); await flush()
  expect(document.body.textContent).toContain('第二句唱词'); expect(document.body.textContent).not.toContain('上一版本不能出现')
})
it('syncs an owner asset once only after playback and shares the existing request key', async () => {
  api.get.mockResolvedValue(snapshot('NOT_REQUESTED', true)); player.playing = false; mount(); await flush()
  expect(api.sync).not.toHaveBeenCalled(); player.playing = true; await flush()
  expect(api.sync).toHaveBeenCalledTimes(1); expect(api.sync.mock.calls[0]![2]).toBe(sessionStorage.getItem('qingfeng.lyrics.timing:one'))
  player.playing = false; await flush(); player.playing = true; await flush(); expect(api.sync).toHaveBeenCalledTimes(1)
})
it('reads owner lyrics without starting a sync job when membership expires before playback', async () => {
  api.get.mockResolvedValue(snapshot('NOT_REQUESTED', true))
  player.playing = false
  mount(); await flush()
  updateMusicMembership(true, null)
  player.playing = true; await flush()
  expect(api.get).toHaveBeenCalledWith('work', 'one')
  expect(api.sync).not.toHaveBeenCalled()
})
it('unknown outcomes are read again but never re-submitted and polling stops on close', async () => {
  api.get.mockResolvedValue(snapshot('NOT_REQUESTED', true)); api.sync.mockResolvedValue(snapshot('UNKNOWN', true))
  mount(); await flush(); api.get.mockResolvedValue(snapshot('UNKNOWN', true)); await vi.advanceTimersByTimeAsync(9000)
  expect(api.sync).toHaveBeenCalledTimes(1); player.current = null; await flush(); const calls = api.get.mock.calls.length
  await vi.advanceTimersByTimeAsync(200000); expect(api.get).toHaveBeenCalledTimes(calls); expect(document.querySelector('.q-player')).toBeNull()
})
it('reads only the versioned public route without starting a timing job', async () => {
  player.current = { ...track(), audio: '/api/public/artists/person/songs/release/4/audio' }
  mount(); await flush(); expect(api.public).toHaveBeenCalledWith('public/artists/person/songs/release/4/lyrics')
  expect(api.get).not.toHaveBeenCalled(); expect(api.sync).not.toHaveBeenCalled()
})
it('a lost sync response polls the existing job instead of posting again', async () => {
  api.get.mockResolvedValueOnce(snapshot('NOT_REQUESTED', true)).mockResolvedValue(snapshot())
  api.sync.mockRejectedValueOnce(new Error('response lost'))
  mount(); await flush(); expect(api.sync).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(7000); await flush(); player.time = 12; await flush()
  expect(document.body.textContent).toContain('第一句唱词'); expect(api.sync).toHaveBeenCalledTimes(1)
})
it('missing sample timing is honest and curated timing can be supplied without network calls', async () => {
  api.public.mockResolvedValue({...snapshot('EMPTY'),text:''}); player.current = { ...track(), audio: '/media/sample-feng-ye-xing-v1-preview-128.mp3' }; mount(); await flush()
  expect(document.body.textContent).toContain('暂无歌词'); expect(api.get).not.toHaveBeenCalled()
  player.current = { ...player.current, lyricLines: lines }; player.time = 20; await flush()
  expect(document.body.textContent).toContain('第二句唱词')
})
it('buffering and playback errors have priority over lyric text', async () => {
  mount(); player.time = 12; await flush(); player.buffering = true; await flush(); expect(document.body.textContent).toContain('正在缓冲')
  player.error = '播放失败'; await flush(); expect(document.body.textContent).toContain('播放失败'); expect(document.body.textContent).not.toContain('第一句唱词')
})
it('volume controls expose accessible percentage, mute and the slider action', async () => {
  mount(); await flush(); const slider = document.querySelector<HTMLInputElement>('[aria-label="音量"]')!
  expect(slider.getAttribute('aria-valuetext')).toBe('60%'); slider.value = '0.25'; slider.dispatchEvent(new Event('input')); expect(player.setVolume).toHaveBeenCalledWith(0.25)
  document.querySelector<HTMLButtonElement>('[aria-label="静音"]')!.click(); expect(player.toggleMute).toHaveBeenCalledOnce()
})

it('opens playback modes, disables playlist repeat for one song and closes the menu on selection', async () => {
  player.hasQueue = false
  mount(); await flush()
  const trigger = document.querySelector<HTMLButtonElement>('[aria-label="播放模式：默认播放"]')!
  trigger.click(); await flush()
  const menu = document.querySelector('[aria-label="播放模式"]')!
  const options = Array.from(menu.querySelectorAll('button'))
  expect(options.map(option => option.textContent?.trim().replace(/\s+✓$/, ''))).toEqual(['默认播放', '单曲循环', '列表循环'])
  expect(options[2]?.disabled).toBe(true)
  options[1]?.click(); await flush()
  expect(player.setRepeatMode).toHaveBeenCalledWith('one')
  expect(trigger.getAttribute('aria-expanded')).toBe('false')
  expect(document.activeElement).toBe(trigger)
})

it('hot songs read their catalog timeline and never start a provider job', async () => {
  player.current={...track(),audio:'/media/sample-feng-ye-xing-v1-preview-128.mp3'}
  mount(); await flush(); player.time=12; await flush()
  expect(api.public).toHaveBeenCalledWith('public/hot-songs/feng-ye-xing/lyrics')
  expect(document.body.textContent).toContain('第一句唱词'); expect(api.sync).not.toHaveBeenCalled()
})
it('new hash-named samples read the timeline for that audio version and keep authored words literal', async () => {
  player.current={...track(),audio:'/media/recommendations/body-language-8e59749c37e9-preview-128.mp3'}
  api.public.mockResolvedValue({...snapshot(),lines:[{text:"Don't talk, just dance",start:10,end:15}]})
  mount();await flush();player.time=12;await flush()
  expect(api.public).toHaveBeenCalledWith('public/hot-songs/body-language/lyrics?audioHash=8e59749c37e9')
  expect(document.body.textContent).toContain("Don't talk, just dance");expect(api.sync).not.toHaveBeenCalled()
})
it('explicit instrumental metadata is shown without polling or sync attempts', async () => {
  player.current={...track(),audio:'/media/recommendations/euphoric-drop-bceceadc198d-preview-128.mp3'}
  api.public.mockResolvedValue({status:'INSTRUMENTAL',text:'',lines:[],canSync:false})
  mount();await flush();expect(document.body.textContent).toContain('纯音乐（无歌词）')
  await vi.advanceTimersByTimeAsync(60000);expect(api.public).toHaveBeenCalledTimes(1);expect(api.sync).not.toHaveBeenCalled()
})
it('changing a recommendation audio hash invalidates an in-flight response for the old recording', async () => {
  let finish!: (value:PlaybackLyrics)=>void
  api.public.mockReturnValueOnce(new Promise(resolve=>{finish=resolve})).mockResolvedValue({...snapshot(),lines:[{text:'新版录音唱词',start:10,end:15}]})
  player.current={...track(),audio:'/media/recommendations/body-language-8e59749c37e9-preview-128.mp3'}
  mount();await flush()
  player.current={...player.current,audio:'/media/recommendations/body-language-123456789abc-preview-128.mp3'}
  await flush();player.time=12;await flush();finish(snapshot());await flush()
  expect(api.public).toHaveBeenLastCalledWith('public/hot-songs/body-language/lyrics?audioHash=123456789abc')
  expect(document.body.textContent).toContain('新版录音唱词');expect(document.body.textContent).not.toContain('第一句唱词')
})
it('rejects non-audio and malformed recommendation paths instead of treating a cover as a lyric source', () => {
  expect(lyricsSource('/media/recommendations/body-language-c251e80045fe-cover.jpg')).toBeUndefined()
  expect(lyricsSource('/media/recommendations/body-language-short-preview-128.mp3')).toBeUndefined()
  expect(lyricsSource('/media/recommendations/body-language-8e59749c37e9-preview-128.mp3/private')).toBeUndefined()
})
it('resolves every built-in preview to its own recording or a catalog lyrics endpoint', () => {
  const previews = [...tracks, ...[...vocalPerformanceRows, ...discoverJazzRows, ...discoverRockRows].map(row => row.track)]
  for (const track of previews) {
    const source = lyricsSource(track.audio)
    expect(source, track.audio).toBeDefined()
    if (source?.kind === 'recording' && 'text' in source.recording) expect(source.recording.text.trim(), track.audio).not.toBe('')
  }
})
it('keeps event lyrics with the same audio even outside the event playlist', () => {
  const texts: Record<string, string> = summitLyrics
  for (const { id, audio } of summitRecordings) {
    expect(lyricsSource(audio)).toEqual({ kind: 'recording', recording: { text: texts[id] } })
    expect(lyricsSource(audio.replace(/-[a-f0-9]{12}-original/, '-000000000000-original'))).toBeUndefined()
  }
})
it('recognizes only the configured API and media locations', () => {
  expect(lyricsSource(new URL(track().audio, location.href).href + '?v=2')).toMatchObject({ kind: 'owner', asset: 'one' })
  for (const audio of [track().audio, discoverMedia['zui-hua-jazz'].audio]) {
    expect(lyricsSource('https://elsewhere.example' + audio)).toBeUndefined()
  }
  expect(lyricsSource('/other' + track().audio)).toBeUndefined()
})
it('keeps an open timeline on a cover update without issuing another lyrics request', async () => {
  mount(); await flush()
  document.querySelector<HTMLButtonElement>('.q-player-lyric-summary button')!.click()
  player.current = { ...player.current, cover: '/updated-cover.jpg' }; await flush()
  expect(api.get).toHaveBeenCalledTimes(1)
  expect(document.querySelector('.q-player-lyrics-body')?.textContent).toContain('第二句唱词')
})
it('lets keyboard users read the sheet and return to its trigger with Escape', async () => {
  mount(); await flush()
  const trigger = document.querySelector<HTMLButtonElement>('.q-player-lyric-summary button')!
  trigger.click(); await flush()
  const body = document.querySelector('.q-player-lyrics-body')!
  expect(document.activeElement).toBe(body)
  // A user key arrives after mount; Vue ignores bubbled events stamped at listener attachment time.
  await vi.advanceTimersByTimeAsync(1)
  body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); await flush()
  expect(document.querySelector('.q-player-lyrics-body')).toBeNull()
  expect(document.activeElement).toBe(trigger)
})
it('can read pending lyrics again after automatic updates stop', async () => {
  player.current = { ...track(), audio: '/api/public/discover/songs/one/2/audio' }
  api.public.mockResolvedValue({ ...snapshot('PREPARING'), text: '' })
  mount(); await flush(); await vi.advanceTimersByTimeAsync(184000)
  const refresh = document.querySelector<HTMLButtonElement>('.q-player-lyric button')!
  expect(refresh.textContent).toBe('刷新歌词')
  api.public.mockResolvedValue(snapshot()); refresh.click(); await flush()
  expect(document.querySelector('.q-player-lyric')?.textContent).toContain('歌词全文')
  expect(api.sync).not.toHaveBeenCalled()
})
it('does not show inline words for a confirmed instrumental recording', async () => {
  player.current = { ...track(), audio: '/media/sample-river-instrumental-v1-preview-128.mp3', lyrics: '旧资料', lyricLines: lines }
  mount(); await flush()
  expect(document.querySelector('.q-player-lyric')?.textContent).toBe('纯音乐（无歌词）')
})
it('shows the recording transcript or instrumental label for legacy previews without requesting hot-song lyrics', async () => {
  player.current = { ...track(), audio: discoverMedia['zui-hua-jazz'].audio }
  mount(); await flush()
  const button = document.querySelector<HTMLButtonElement>('.q-player-lyric button')!
  expect(button.textContent).toContain('自动识别歌词')
  button.click(); await flush(); expect(document.querySelector('.q-player-lyrics-body')?.textContent?.trim()).toBeTruthy()
  player.current = { ...track(), audio: '/media/sample-river-instrumental-v1-preview-128.mp3' }; await flush()
  expect(document.body.textContent).toContain('纯音乐（无歌词）')
  expect(document.querySelector('.q-player-lyrics-body')).toBeNull()
  expect(api.public).not.toHaveBeenCalled()
})
it('loads the version-bound synchronized lyrics for discover rock tracks', () => {
  expect(lyricsSource(discoverMedia['bicycle-weather'].audio)).toEqual({
    kind: 'public', path: 'public/hot-songs/bicycle-weather/lyrics?audioHash=efad57f38eeb',
  })
  expect(lyricsSource(discoverMedia['cardboard-corners'].audio)).toEqual({
    kind: 'public', path: 'public/hot-songs/cardboard-corners/lyrics?audioHash=468267313021',
  })
})
it('preparing public songs update automatically when the background timeline is ready', async () => {
  player.current={...track(),audio:'/api/public/artists/a/songs/b/2/audio'}
  api.public.mockResolvedValueOnce(snapshot('PREPARING')).mockResolvedValue(snapshot())
  mount(); await flush(); expect(document.body.textContent).toContain('歌词准备中')
  await vi.advanceTimersByTimeAsync(3000); await flush();player.time=20;await flush()
  expect(document.body.textContent).toContain('第二句唱词');expect(api.sync).not.toHaveBeenCalled()
})
it('displays archived words and opens the full text when timing is unavailable', async () => {
  api.public.mockResolvedValue({ ...snapshot('UNKNOWN'), text: '[Verse]\n第一行原词\n第二行原词' })
  player.current = { ...track(), audio: '/api/public/discover/songs/release/2/audio' }
  mount(); await flush()
  expect(document.querySelector('.q-player-lyric')?.textContent).toContain('歌词准备结果待确认')
  document.querySelector<HTMLButtonElement>('.q-player-lyric button')!.click(); await flush()
  expect(document.querySelector('.q-player-lyrics-body')?.textContent).toContain('第二行原词')
  expect(api.sync).not.toHaveBeenCalled()
})
it('keeps supplied words through a failed read and upgrades to the real timeline on recovery', async () => {
  player.current = { ...track(), lyrics: '随歌曲提供的原词' }
  api.get.mockRejectedValueOnce(new Error('offline'))
  mount(); await flush(); expect(document.body.textContent).toContain('随歌曲提供的原词')
  player.time = 12; await vi.advanceTimersByTimeAsync(6000); await flush()
  expect(document.querySelector('.q-player-lyric')?.textContent).toContain('第一句唱词')
})
it('a failed lyrics request is never presented as absent lyrics and a track change clears it', async () => {
  api.public.mockRejectedValueOnce(new Error('403'))
  player.current={...track(),audio:'/api/public/artists/a/songs/b/2/audio'}
  mount(); await flush(); expect(document.body.textContent).toContain('歌词暂时加载失败');expect(document.body.textContent).not.toContain('暂无歌词')
  player.current=track('other');await flush();player.time=12;await flush();expect(document.body.textContent).toContain('第一句唱词');expect(document.body.textContent).not.toContain('加载失败')
})
it.each([['REVIEW','歌词时间轴待校验'],['FAILED','歌词暂未准备成功'],['UNKNOWN','歌词准备结果待确认']] as const)('explains %s without exposing a candidate or reposting',async(status,label)=>{
  api.public.mockResolvedValue({...snapshot(status),text:''});player.current={...track(),audio:'/api/public/artists/a/songs/b/2/audio'}
  mount();await flush();expect(document.body.textContent).toContain(label);expect(api.sync).not.toHaveBeenCalled()
})
