import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { apiUrl, requestJson } from '../http/api-client'
import { memberMusicLocked } from '../identity/music-membership'
import { getPlaybackLyrics, syncPlaybackLyrics, type PlaybackLyrics } from '../../modules/works/api/detail'
import discoverMedia from '../../modules/artist/model/discover-media.json'
import { eventLyricsByAudio } from '../../modules/music-events/recording-lyrics'
import recordingLyrics from './recording-lyrics.json'
import { lyricPosition, plainLyricLines, playbackLyricStatus } from './lyric-timeline'
import { usePlayer, type PlayableTrack } from './store'

type RecordingLyrics = { text: string; transcribed?: boolean } | { instrumental: boolean }
const recordings: Readonly<Partial<Record<string, RecordingLyrics>>> = recordingLyrics

/** Parse only our known playback routes; a cover, download, or arbitrary external URL is not a lyrics source. */
export function lyricsSource(audio: string) {
  if (!audio) return undefined
  let url: URL
  try { url = new URL(audio, location.href) } catch { return undefined }
  const api = new URL(apiUrl(''), location.href)
  if (url.origin !== location.origin && url.origin !== api.origin) return undefined
  const path = url.pathname
  if (path.startsWith('/media/')) {
    const eventText = eventLyricsByAudio.get(path)
    const recording: RecordingLyrics | undefined = recordings[path] ?? (eventText ? { text: eventText } : undefined)
    if (recording && ('text' in recording || recording.instrumental)) return { kind: 'recording' as const, recording }
    const discoverTrack = Object.values(discoverMedia).find(track => 'audio' in track && track.audio === path)
    if (discoverTrack && !('synchronizedLyrics' in discoverTrack && discoverTrack.synchronizedLyrics)) return undefined
    const sample = path.match(/^\/media\/sample-([a-z0-9-]+)-v1-preview-128\.mp3$/)
    if (sample) return { kind: 'public' as const, path: `public/hot-songs/${sample[1]}/lyrics` }
    const supplied = path.match(/^\/media\/recommendations\/([a-z0-9-]+)-([a-f0-9]{12})-preview-128\.mp3$/)
    if (supplied) return { kind: 'public' as const, path: `public/hot-songs/${supplied[1]}/lyrics?audioHash=${supplied[2]}` }
    return undefined
  }
  if (url.origin !== api.origin || !path.startsWith(api.pathname)) return undefined
  const route = path.slice(api.pathname.length)
  const own = route.match(/^app\/works\/([^/]+)\/audio\/([^/]+)$/)
  if (own) {
    try { return { kind: 'owner' as const, work: decodeURIComponent(own[1]!), asset: decodeURIComponent(own[2]!) } } catch { return undefined }
  }
  const discover = route.match(/^public\/discover\/songs\/([^/]+)\/(\d+)\/audio$/)
  if (discover) return { kind: 'public' as const, path: `public/discover/songs/${discover[1]}/${discover[2]}/lyrics` }
  const published = route.match(/^public\/artists\/([^/]+)\/songs\/([^/]+)\/(\d+)\/(profile-)?audio$/)
  if (published) return { kind: 'public' as const, path: `public/artists/${published[1]}/songs/${published[2]}/${published[3]}/${published[4] ?? ''}lyrics` }
  return undefined
}

export function usePlaybackLyrics(getTrack: () => PlayableTrack | undefined | null) {
  const player = usePlayer(), data = ref<PlaybackLyrics>(), loading = ref(false), readFailed = ref(false)
  const track = computed(getTrack)
  const currentSource = computed(() => track.value && lyricsSource(track.value.audio))
  const recording = computed(() => currentSource.value?.kind === 'recording' ? currentSource.value.recording : undefined)
  const inlineText = computed(() => track.value?.lyrics?.trim() || '')
  const pollingStopped = ref(false)
  const pending = computed(() => data.value?.status === 'PREPARING' || data.value?.status === 'FETCHING' || data.value?.status === 'UNKNOWN')
  let generation = 0, timer: ReturnType<typeof setTimeout> | undefined, disposed = false
  let attempted = false, deadline = 0, failures = 0
  function clear() { clearTimeout(timer); timer = undefined }
  async function load(turn: number, sync = false): Promise<void> {
    if (!track.value || turn !== generation || disposed) return
    const source = currentSource.value
    if (!source || source.kind === 'recording') return
    loading.value = true
    try {
      let value: PlaybackLyrics
      if (source.kind === 'owner' && sync) {
        // Share the detail panel's idempotency key. Unknown external results must not be re-submitted.
        const name = `qingfeng.lyrics.timing:${source.asset}`
        let key = ''
        try { key = sessionStorage.getItem(name) || '' } catch { /* Private browsing. */ }
        if (!/^[a-f0-9-]{36}$/i.test(key)) key = crypto.randomUUID()
        try { sessionStorage.setItem(name, key) } catch { /* This mount still attempts only once. */ }
        value = await syncPlaybackLyrics(source.work, source.asset, key)
      } else value = source.kind === 'owner'
        ? await getPlaybackLyrics(source.work, source.asset)
        : await requestJson<PlaybackLyrics>(source.path)
      if (turn !== generation || disposed) return
      data.value = value; failures = 0; readFailed.value = false
    } catch {
      if (turn !== generation || disposed) return
      failures++
      readFailed.value = true
      // A lost POST response may still be processing. Read its state; never submit a second job.
      if (sync) data.value = { status: 'UNKNOWN', text: data.value?.text || '', lines: [], canSync: false }
    } finally {
      if (turn === generation && !disposed) { loading.value = false; follow(turn) }
    }
  }
  function follow(turn: number) {
    clear()
    if (disposed || turn !== generation) return
    if (Date.now() >= deadline || failures >= 3) { pollingStopped.value = pending.value; return }
    const source = currentSource.value
    if (source?.kind === 'owner' && !memberMusicLocked.value && track.value?.audio === player.current?.audio && !inlineText.value && data.value?.status === 'NOT_REQUESTED' && data.value.canSync && player.playing && !attempted) {
      attempted = true; void load(turn, true); return
    }
    if (pending.value || !data.value && failures)
      timer = setTimeout(() => { void load(turn) }, Math.min(15000, 3000 * 2 ** failures))
  }
  watch([() => track.value?.id, () => track.value?.audio, () => track.value?.lyricLines], () => {
    const turn = ++generation
    clear(); data.value = undefined; loading.value = false; readFailed.value = false; pollingStopped.value = false
    attempted = false; failures = 0; deadline = Date.now() + 180000
    const lines = track.value?.lyricLines
    if (lines?.length) {
      data.value = { status: 'READY', text: '', lines: [...lines], canSync: false }
      return
    }
    void load(turn)
  }, { immediate: true })
  watch(() => player.playing, playing => {
    if (loading.value) return
    if (playing && pollingStopped.value && pending.value) retryRead()
    else follow(generation)
  })
  function visible() {
    if (document.visibilityState === 'visible' && pollingStopped.value && pending.value) retryRead()
  }
  onMounted(() => document.addEventListener('visibilitychange', visible))
  onBeforeUnmount(() => { disposed = true; generation++; clear(); document.removeEventListener('visibilitychange', visible) })
  const instrumental = computed(() => data.value?.status === 'INSTRUMENTAL' || !!(recording.value && 'instrumental' in recording.value))
  const timedLines = computed(() => !instrumental.value && data.value?.status === 'READY' ? data.value.lines : [])
  const transcribed = computed(() => !inlineText.value && !timedLines.value.length
    && recording.value && 'text' in recording.value && recording.value.transcribed)
  const fullLyrics = computed(() => {
    if (instrumental.value) return ''
    if (timedLines.value.length) return timedLines.value.map(row => row.text).join('\n')
    return data.value?.text.trim() || inlineText.value
      || (recording.value && 'text' in recording.value ? recording.value.text : '')
  })
  const preview = computed(() => plainLyricLines(fullLyrics.value)
    .find(row => !/^\[.*\]$|^[（(]?(?:verse|pre[- ]?chorus|chorus|bridge|intro|outro)\s*\d*[)）]?$/i.test(row)))
  const line = computed(() => {
    const lines = timedLines.value
    const position = lyricPosition(lines, player.time)
    if (position.active >= 0) return { text: lines[position.active]!.text, literal: true }
    if (lines.length) return { text: player.time < lines[0]!.start ? '前奏…' : player.time >= lines[lines.length - 1]!.end ? '尾奏…' : '间奏…', literal: false }
    if (pending.value) return { text: pollingStopped.value ? '歌词仍在准备，可刷新查看进度。' : playbackLyricStatus(data.value?.status), literal: false }
    if (preview.value) return { text: preview.value, literal: true }
    if (instrumental.value) return { text: playbackLyricStatus('INSTRUMENTAL'), literal: false }
    if (readFailed.value && !loading.value) return { text: '歌词暂时加载失败', literal: false }
    return { text: playbackLyricStatus(data.value?.status ?? (loading.value ? 'FETCHING' : undefined), data.value?.canSync), literal: false }
  })
  function retryRead() {
    if (loading.value) return
    clear(); failures = 0; pollingStopped.value = false; deadline = Date.now() + 180000
    void load(generation)
  }
  const canRefresh = computed(() => !loading.value && (readFailed.value || pollingStopped.value))
  return { line, fullLyrics, timedLines, transcribed, canRefresh, retryRead }
}
