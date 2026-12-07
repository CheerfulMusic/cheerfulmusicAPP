<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { discoverHref, locale, t } from '../../shared/i18n'
import { homePaths } from '../../shared/i18n/home-seo'
import { loadEditorialPage } from '../../shared/http/editorial'
import { useEditorialReturnRefresh } from '../../shared/http/editorial-refresh'
import { editorialCapture, editorialPublicationReporter } from '../../shared/http/editorial-capture'
import LanguageSwitcher from '../../shared/i18n/LanguageSwitcher.vue'
import { usePlayer } from '../../shared/player/store'
import BrandLogo from '../../shared/ui/BrandLogo.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
import PlaybackIcon from '../../shared/ui/PlaybackIcon.vue'
import EditorialCounts from '../../shared/ui/EditorialCounts.vue'
import { useDiscoverCoverFallback } from '../artist/model/discover-shelves'
import { hotStat, loadHotSongs } from '../home/model/hot-songs'
import { getDiscoverShelves } from '../artist/api/artist'
import { publicDiscoverTrack } from '../artist/model/discover-shelves'
import { useSummitAccess } from './use-summit-access'
import EventArtists from './EventArtists.vue'
import { eventPublicUrl, type MusicEvent } from './event'
import { eventPlaylistReferences, loadEventPlaylist, publishedEventPlaylist, type EventTrack } from './playlist'

const props = defineProps<{ event: MusicEvent }>()
const player = usePlayer()
const { canCreate, canResume, awaitingLogin, loading: accessLoading, starting, message: accessMessage, errorKey,
  start, login, retry } = useSummitAccess(props.event.path)
const guestsUnavailable = ref(false)
const playlist = ref<EventTrack[]>([])
const guests = ref<EventTrack[]>([])
const loading = ref(false)
const unavailable = ref(false)
const editorialStale = ref(false)
let curatedPlaylist: EventTrack[] = []
async function refreshPublishedPlaylist() {
  if (loading.value || !props.event.editorialPlacement || showSamples) return
  let failed = false
  const page = await loadEditorialPage('summit', false, () => { failed = true })
  editorialStale.value = failed
  const slot = page[props.event.editorialPlacement]
  if (slot) playlist.value = publishedEventPlaylist(slot, curatedPlaylist)
}
useEditorialReturnRefresh(refreshPublishedPlaylist)
const expanded = ref(false)
const expandGuests = ref(false)
const preview = import.meta.env.DEV && import.meta.env.VITE_NEW_YORK_PREVIEW === 'true'
const showSamples = preview &&
  !props.event.recordings.length
const playlistPreviewSize = 5
const visibleTracks = computed(() => expanded.value ? playlist.value : playlist.value.slice(0, playlistPreviewSize))
const guestPreviewSize = 4
const visibleGuests = computed(() => expandGuests.value ? guests.value : guests.value.slice(0, guestPreviewSize))
const currentPlaylistTrack = computed(() => playlist.value.find(({ track }) => track.audio === player.current?.audio))
const playlistPlaying = computed(() => !!currentPlaylistTrack.value && (player.playing || player.starting))

const highlights = [
  { icon: 'music', title: 'AI 音乐创作', detail: '把纽约故事写成原创歌曲' },
  { icon: 'people', title: '现场参与', detail: '聆听峰会嘉宾的创作' },
  { icon: 'queue', title: '峰会专属歌单', detail: '一起听见纽约的声音' },
  { icon: 'share', title: '可选全球发行', detail: '让更多人听见你的作品' },
]
async function loadCollections() {
  loading.value = true
  editorialStale.value = false
  const live = getDiscoverShelves().catch(() => null)
  const placement = props.event.editorialPlacement
  const capture = placement ? editorialCapture('summit') : undefined
  try {
    if (showSamples) {
      const { tracks } = await import('../home/model/tracks')
      const samples = (ids: string[]) => ids.flatMap(id => {
        const track = tracks.find(item => item.id === id)
        return track ? [{ track, credit: track.subtitle, durationSeconds: track.durationSeconds }] : []
      })
      playlist.value = samples(['river-instrumental', 'hometown-electronic', 'rain-disco', 'love'])
    } else {
      const [curated, published] = await Promise.all([
        loadEventPlaylist(props.event.recordings, props.event.pinnedRecordingIds),
        placement ? loadEditorialPage('summit', false, () => { editorialStale.value = true }).then(page => page[placement]) : undefined,
      ])
      curatedPlaylist = curated.tracks
      playlist.value = published ? publishedEventPlaylist(published, curated.tracks) : curated.tracks
      unavailable.value = !published && curated.unavailable
      if (capture && capture.key === placement) capture.send(curated.unavailable
        ? undefined : eventPlaylistReferences(props.event.recordings, props.event.pinnedRecordingIds))
    }
    const shelves = await live
    guestsUnavailable.value = shelves === null
    guests.value = (shelves?.summit ?? []).map(row => ({
      track: publicDiscoverTrack(row), credit: row.stageName, durationSeconds: 0,
    }))
  } finally { loading.value = false }
}
onMounted(() => {
  const report = props.event.editorialPlacement === 'summit.new-york' ? editorialPublicationReporter('summit') : undefined
  if (report) { void report(); return }
  void loadCollections()
  void loadHotSongs()
})

function displayCounts(track: EventTrack['track']) {
  if (track.editorialCounts) return track.editorialCounts
  if (track.publication || track.editorialUpload) return undefined
  const stat = hotStat(track.id)
  return stat.plays || stat.likes ? stat : undefined
}

function playing(item: EventTrack) {
  return player.current?.audio === item.track.audio && (player.playing || player.starting)
}
function play(item: EventTrack, queue: EventTrack[]) {
  player.setQueue(queue.map(entry => entry.track))
  void player.toggle(item.track)
}
function playPlaylist() {
  const item = currentPlaylistTrack.value ?? playlist.value[0]
  if (item) play(item, playlist.value)
}
function duration(seconds: number) {
  if (!Number.isFinite(seconds) || seconds <= 0) return ''
  const whole = Math.floor(seconds)
  return `${String(Math.floor(whole / 60)).padStart(2, '0')}:${String(whole % 60).padStart(2, '0')}`
}

const shareDialog = ref<HTMLDialogElement>()
const shareUrl = computed(() => eventPublicUrl(props.event))
</script>

<template>
  <div class="event-page">
    <header class="event-top">
      <RouterLink :to="homePaths[locale]" :aria-label="t('Cheerful Music 青风音乐首页')"><BrandLogo compact /></RouterLink>
      <nav class="event-top-nav" :aria-label="t('主导航')">
        <RouterLink :to="homePaths[locale]">{{ t('首页') }}</RouterLink>
        <button v-if="accessLoading || canCreate" type="button" :disabled="accessLoading || starting" @click="start">{{ t('开始创作') }}</button>
        <button v-else-if="awaitingLogin" type="button" @click="login">{{ t('开始创作') }}</button>
        <RouterLink v-else-if="canResume" to="/works">{{ t('我的音乐') }}</RouterLink>
        <RouterLink v-else to="/create">{{ t('开始创作') }}</RouterLink>
        <RouterLink :to="homePaths[locale] + '#inspiration'">{{ t('推荐') }}</RouterLink>
        <RouterLink :to="discoverHref">{{ t('广场') }}</RouterLink>
        <RouterLink :to="event.path" aria-current="page">{{ event.copy[locale].name }}</RouterLink>
      </nav>
      <div class="event-top-actions">
        <LanguageSwitcher />
        <button class="event-share-button" type="button" :aria-label="t('分享峰会页面')" @click="shareDialog?.showModal()">
          <NavIcon name="share" />
        </button>
      </div>
    </header>

    <section class="event-hero" aria-labelledby="event-title">
      <img class="event-hero-photo" :src="event.heroArtwork" :style="{ '--event-hero-position': event.heroArtworkPosition }" alt="" width="1500" height="1000" fetchpriority="high">
      <div class="event-hero-copy">
        <p class="event-hero-kicker" lang="en">Cheerful Music × AI Summit</p>
        <h1 id="event-title" lang="en"><span>{{ event.heroTitle[0] }}</span> {{ event.heroTitle[1] }}</h1>
        <p class="event-tagline">{{ t('人人都能成为创作者') }}</p>
        <p class="event-hero-date"><time :datetime="event.date">{{ event.copy[locale].date }}</time></p>
        <div class="event-hero-actions">
          <button v-if="canCreate" type="button" class="event-main-action" :disabled="starting" @click="start">
            {{ t(starting ? '正在开启创作…' : '立即创作我的纽约歌曲') }} <span aria-hidden="true">↗</span>
          </button>
          <button v-else-if="awaitingLogin" type="button" class="event-main-action" @click="login">
            {{ t('登录并解锁创作') }}
          </button>
          <RouterLink v-else-if="canResume" to="/works" class="event-main-action">{{ t('我的音乐') }}</RouterLink>
          <button v-if="playlist.length" type="button" class="event-listen-action" @click="playPlaylist">
            <PlaybackIcon :playing="playlistPlaying" />{{ t(playlistPlaying ? '暂停峰会歌单' : '试听活动歌单') }}
          </button>
          <a v-else class="event-listen-action" href="#event-playlist">{{ t('查看峰会歌单') }}</a>
        </div>
        <p class="event-access-note" role="status">{{ accessLoading ? t('正在确认签到状态…') : accessMessage }}
          <button v-if="errorKey === '暂时无法确认峰会签到，请重试。'" type="button" class="event-access-retry" @click="retry">{{ t('重试') }}</button>
        </p>
      </div>
    </section>

    <div class="event-collections">
      <ul class="event-highlights">
        <li v-for="{ icon, title, detail } in highlights" :key="title">
          <NavIcon :name="icon" />
          <div><strong>{{ t(title) }}</strong><span>{{ t(detail) }}</span></div>
        </li>
      </ul>
      <p v-if="showSamples" class="event-notice">{{ t('本地预览包含试听曲目与音乐人示例。') }}</p>
      <p v-if="editorialStale" class="event-notice" role="status">{{ t('推荐内容暂未更新，正在保留上次内容。') }} <button type="button" class="event-retry" @click="refreshPublishedPlaylist">{{ t('重试') }}</button></p>
      <div v-if="unavailable" class="event-notice" role="status">
        {{ t('部分峰会歌曲暂时无法加载。') }}
        <button type="button" class="event-retry" :disabled="loading" @click="loadCollections">{{ t('重试') }}</button>
      </div>
      <section id="event-playlist" class="event-playlist" aria-labelledby="event-playlist-title">
        <header class="event-section-heading">
          <div><h2 id="event-playlist-title" lang="en">{{ event.playlistHeading }}</h2><p class="event-section-note">{{ t('纽约 AI 峰会专属歌单') }}</p></div>
          <button v-if="playlist.length" type="button" class="event-play-all" @click="playPlaylist">
            <PlaybackIcon :playing="playlistPlaying" />{{ t(playlistPlaying ? '暂停' : '播放全部') }}
          </button>
        </header>
        <div class="event-playlist-layout" :style="{ '--event-playlist-preview-size': playlistPreviewSize }">
          <div class="event-album">
            <img :src="event.playlistCover.artwork" alt="" width="1000" height="800" loading="lazy">
            <span class="event-album-copy" lang="en">
              <span>{{ event.playlistCover.title[0] }}</span>
              <strong>{{ event.playlistCover.title[1] }}</strong>
              <span>{{ event.playlistCover.title[2] }}</span>
            </span>
            <button v-if="playlist.length" class="event-cover-play" type="button" :aria-label="t(playlistPlaying ? '暂停峰会歌单' : '播放峰会歌单')" @click="playPlaylist"><PlaybackIcon :playing="playlistPlaying" /></button>
          </div>
          <div class="event-playlist-songs">
            <ol v-if="playlist.length" id="event-playlist-tracks" class="event-tracks">
              <li v-for="(item, index) in visibleTracks" :key="item.track.id">
                <button type="button" class="event-track" :aria-label="t(playing(item) ? '暂停 {title}' : '试听 {title}', { title: item.track.title })" @click="play(item, playlist)">
                  <span class="event-track-number" aria-hidden="true">{{ index + 1 }}</span>
                  <img :src="item.track.cover" alt="" width="44" height="44" loading="lazy" @error="useDiscoverCoverFallback">
                  <span class="event-track-name">
                    <strong>{{ item.track.title }}</strong>
                    <small v-if="displayCounts(item.track)"><EditorialCounts :counts="displayCounts(item.track)!" /></small>
                  </span>
                  <span v-if="duration(item.durationSeconds)" class="event-track-time">{{ duration(item.durationSeconds) }}</span>
                  <span class="event-track-play"><PlaybackIcon :playing="playing(item)" /></span>
                </button>
              </li>
            </ol>
            <p v-else class="event-placeholder" role="status">{{ t(loading ? '正在加载歌曲…' : unavailable ? '暂时无法加载峰会歌单。' : '峰会歌单即将公布。') }}</p>
            <button v-if="playlist.length > playlistPreviewSize" type="button" class="event-more event-playlist-more"
              aria-controls="event-playlist-tracks" :aria-expanded="expanded" @click="expanded = !expanded">
              {{ t(expanded ? '收起' : '查看更多') }} <span aria-hidden="true">{{ expanded ? '⌃' : '›' }}</span>
            </button>
          </div>
        </div>
      </section>
      <section id="event-live-creations" class="event-guest-section" aria-labelledby="event-guest-title">
        <header class="event-section-heading">
          <div class="event-guest-title"><h2 id="event-guest-title">{{ event.copy[locale].guestTitle }}</h2><span v-if="locale === 'zh-CN'" lang="en">Live Creations</span></div>
          <button v-if="guests.length > guestPreviewSize" type="button" class="event-more event-guest-more"
            aria-controls="event-guest-tracks" :aria-expanded="expandGuests" @click="expandGuests = !expandGuests">
            {{ t(expandGuests ? '收起' : '查看更多') }} <span aria-hidden="true">{{ expandGuests ? '⌃' : '›' }}</span>
          </button>
        </header>
        <ul v-if="guests.length" id="event-guest-tracks" class="event-guests">
          <li v-for="item in visibleGuests" :key="item.track.id">
            <button type="button" class="event-guest" :aria-label="t(playing(item) ? '暂停 {title}' : '试听 {title}', { title: item.track.title })" @click="play(item, guests)">
              <span class="event-guest-art">
                <img :src="item.track.cover" alt="" width="260" height="146" loading="lazy" @error="useDiscoverCoverFallback">
                <span class="event-guest-play" aria-hidden="true"><PlaybackIcon :playing="playing(item)" /></span>
              </span>
              <span class="event-track-name">
                <strong :title="item.track.title">{{ item.track.title }}</strong>
                <small :title="item.credit">{{ item.credit }}</small>
              </span>
            </button>
          </li>
        </ul>
        <p v-else class="event-placeholder" role="status">
          {{ t(loading ? '正在加载歌曲…' : guestsUnavailable ? '暂时无法加载现场作品。' : '这里将展示现场嘉宾的作品。') }}
          <button v-if="guestsUnavailable && !loading" type="button" class="event-retry" @click="loadCollections">{{ t('重试') }}</button>
        </p>
      </section>
      <EventArtists />
    </div>
    <dialog ref="shareDialog" class="event-share" aria-labelledby="event-share-title">
      <header><h2 id="event-share-title">{{ t('分享峰会页面') }}</h2><button type="button" :aria-label="t('关闭')" @click="shareDialog?.close()"><NavIcon name="close" /></button></header>
      <a class="event-share-url" :href="shareUrl">{{ shareUrl }}</a>
    </dialog>
  </div>
</template>

<style scoped>
.event-page { --event-ink:#171923; --event-muted:#5c5b65; --event-red:#c91f27; --event-pink:#fcf2f1; --event-line:#ece7e6; max-width:1280px; margin-inline:auto; padding-bottom:36px; color:var(--event-ink); }
.event-top { display:flex; align-items:center; justify-content:space-between; gap:16px; min-height:64px; padding-inline:16px; }
.event-top-nav { display:none; }
.event-top-actions { display:flex; align-items:center; gap:6px; }
.event-share-button, .event-share header button { display:grid; place-items:center; width:44px; height:44px; padding:0; border:0; border-radius:50%; background:transparent; color:var(--event-ink); }
.event-share-button:hover, .event-share header button:hover { background:var(--event-pink); }
.event-top-actions svg, .event-share header svg { width:20px; height:20px; }
.event-hero { position:relative; isolation:isolate; display:flex; align-items:center; min-height:345px; padding:28px 18px; overflow:hidden; color:#fff; background:#102038; }
.event-hero-photo, .event-hero::before { position:absolute; inset:0; height:100%; width:100%; }
.event-hero-photo { z-index:-2; object-fit:cover; object-position:var(--event-hero-position,65% 45%); }
.event-hero::before { z-index:-1; background:linear-gradient(90deg,#07152ee8,#08193391 79%,#08193346); content:''; }
.event-hero-kicker { margin:0 0 13px; font-size:11px; letter-spacing:.07em; text-transform:uppercase; }
.event-hero h1 { margin:0 0 13px; color:#fff; font-size:clamp(34px,9vw,50px); font-weight:800; line-height:1.02; letter-spacing:-.06em; }
.event-hero h1 span { display:block; }
.event-tagline { margin:0; color:#fff; font-size:clamp(15px,4vw,19px); line-height:1.22; font-weight:600; }
.event-hero-date { margin:7px 0 20px; color:#fff4ed; font-size:12px; }
.event-hero-actions { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
.event-main-action, .event-listen-action, .event-play-all { display:inline-flex; gap:7px; align-items:center; justify-content:center; min-height:42px; padding:6px 12px; border:1px solid transparent; border-radius:26px; font-size:12px; font-weight:720; text-decoration:none; }
.event-main-action { color:white; background:#d5232b; }
.event-main-action:hover { color:white; background:#b71721; text-decoration:none; }
.event-listen-action { border-color:#eee7e4; color:#fff; background:#030f2040; }
.event-listen-action:hover { color:#fff; background:#030f20bd; text-decoration:none; }
.event-listen-action svg, .event-play-all svg { width:14px; height:14px; }
.event-collections { display:grid; gap:23px; padding:12px 16px 0; }
.event-highlights { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:13px 11px; padding:13px 10px; margin:0; border:1px solid #f4e9e7; border-radius:8px; background:#fcf8f7; list-style:none; }
.event-highlights li { display:flex; gap:7px; align-items:flex-start; min-width:0; }
.event-highlights svg { flex:none; width:17px; height:17px; color:var(--event-red); }
.event-highlights strong, .event-highlights span { display:block; }
.event-highlights strong { font-size:12px; line-height:1.28; }
.event-highlights span { margin-top:3px; color:var(--event-muted); font-size:11px; line-height:1.3; }
.event-section-heading { display:flex; justify-content:space-between; align-items:center; gap:10px; margin-bottom:12px; }
.event-section-heading h2 { margin:0; color:var(--event-ink); font-size:clamp(21px,2.5vw,29px); line-height:1.15; letter-spacing:-.035em; }
.event-section-note { margin:4px 0 0; color:var(--event-muted); font-size:12px; font-weight:600; }
.event-play-all { flex:none; min-height:36px; padding-inline:10px; color:var(--event-ink); background:white; border-color:var(--event-line); }
.event-play-all:hover { background:var(--event-pink); }
.event-access-note { margin:12px 0 0; font-size:14px; line-height:1.5; color:#fff; }
.event-access-retry { border:0; background:none; color:inherit; text-decoration:underline; padding:4px 8px; }
.event-main-action:disabled { opacity:.7; }
.event-playlist { scroll-margin-top:12px; }
.event-playlist-layout { display:grid; align-items:start; gap:8px; }
.event-playlist-songs { min-width:0; }
.event-album {
  position:relative;
  isolation:isolate;
  width:100%;
  max-width:360px;
  margin-inline:auto;
  aspect-ratio:5 / 4;
  overflow:hidden;
  border-radius:9px;
  color:#fff;
  background:#27334a;
}
.event-album img { position:absolute; z-index:-1; inset:0; width:100%; height:100%; object-fit:cover; }
.event-album-copy {
  position:absolute;
  inset:15% 6% auto;
  display:grid;
  justify-items:center;
  text-align:center;
  font-size:clamp(15px,1.35vw,20px);
  font-weight:500;
  letter-spacing:.035em;
  line-height:1.2;
  text-shadow:0 1px 5px #141524b3;
}
.event-album-copy strong {
  font-family:Georgia, 'Times New Roman', serif;
  font-size:1.94em;
  font-weight:700;
  letter-spacing:0;
  line-height:1.05;
}
.event-album-copy > span:last-child { font-size:.9em; }
.event-playlist .event-section-note { color:var(--event-ink); font-size:clamp(13px,1.3vw,18px); font-weight:700; }
.event-playlist-more { display:flex; align-items:center; gap:5px; margin-inline-start:auto; padding-inline:6px; }
.event-cover-play:focus-visible { outline:2px solid white; outline-offset:2px; }
.event-cover-play, .event-guest-play { position:absolute; right:8px; bottom:8px; display:grid; place-items:center; width:34px; height:34px; padding:0; border:1px solid #fff; border-radius:50%; color:white; background:#111724b8; }
.event-cover-play svg, .event-guest-play svg { width:14px; height:14px; }
.event-tracks, .event-guests { margin:0; padding:0; list-style:none; }
.event-track { display:grid; grid-template-columns:12px 38px minmax(0,1fr) auto 21px; align-items:center; gap:7px; width:100%; min-height:52px; padding:4px; border:0; border-bottom:1px solid var(--event-line); background:transparent; color:inherit; text-align:left; }
.event-track:hover, .event-track:focus-visible { background:var(--event-pink); }
.event-track img { width:38px; height:38px; border-radius:5px; object-fit:cover; }
.event-track-name { display:grid; gap:4px; min-width:0; }
.event-track-name strong { overflow-wrap:anywhere; font-size:13px; font-weight:750; line-height:1.23; }
.event-track-number, .event-track-name small, .event-track-time { color:var(--event-muted); font-size:11px; line-height:1.2; }
.event-track-time { justify-self:end; font-variant-numeric:tabular-nums; }
.event-track-play { display:grid; place-items:center; grid-column:5; color:var(--event-ink); }
.event-track-play svg { width:14px; height:14px; }
.event-more, .event-retry { min-height:36px; padding:4px 0; border:0; color:var(--event-red); background:none; font-size:12px; font-weight:700; text-align:left; }
.event-more:hover, .event-retry:hover { text-decoration:underline; }
.event-guest-section { scroll-margin-top:12px; }
.event-guest-title { display:flex; align-items:baseline; flex-wrap:wrap; gap:5px 9px; }
.event-guest-title h2 { font-size:clamp(19px,2vw,26px); }
.event-guest-title span { color:var(--event-muted); font-size:13px; }
.event-guest-more { flex:none; display:flex; align-items:center; gap:5px; min-height:44px; color:var(--event-muted); }
.event-guests { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:18px 12px; }
.event-guest { display:block; width:100%; padding:0; border:0; border-radius:8px; color:inherit; background:none; text-align:left; }
.event-guest:focus-visible { outline:2px solid var(--event-red); outline-offset:4px; }
.event-guest-art { position:relative; display:block; overflow:hidden; border-radius:8px; }
.event-guest-art img { display:block; width:100%; height:auto; aspect-ratio:1.84; object-fit:cover; }
.event-guest .event-track-name { gap:3px; padding:8px 1px 0; }
.event-guest .event-track-name > * { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.event-guest .event-track-name small { font-size:12px; }
.event-guest-play { pointer-events:none; }
@media (hover:hover) and (pointer:fine) {
  .event-guest-play { opacity:0; }
  .event-guest:is(:hover,:focus-visible) .event-guest-play { opacity:1; }
}
.event-notice, .event-placeholder { margin:0; color:var(--event-muted); font-size:12px; }
.event-notice { margin-block:-8px; }
.event-placeholder { padding:12px 0; border-top:1px solid var(--event-line); }
.event-retry { margin-inline-start:8px; }
.event-share { width:min(320px,calc(100% - 26px)); margin:auto; padding:16px; border:1px solid var(--event-line); border-radius:17px; color:var(--event-ink); background:white; text-align:center; }
.event-share::backdrop { background:#111a36ac; }
.event-share header { display:flex; justify-content:space-between; align-items:center; gap:7px; text-align:left; }
.event-share h2 { margin:0; font-size:18px; }
.event-share-url { display:block; margin-top:8px; font-size:13px; overflow-wrap:anywhere; user-select:all; }
@media (min-width:650px) {
  .event-top { padding-inline:28px; }
  .event-hero { min-height:380px; padding:32px clamp(28px,5vw,65px); }
  .event-hero::before { background:linear-gradient(90deg,#07152eee,#08193387 56%,#08193318 100%); }
  .event-hero h1 { font-size:clamp(51px,5.45vw,76px); }
  .event-hero-kicker { font-size:13px; }
  .event-tagline { font-size:23px; }
  .event-hero-date { font-size:14px; }
  .event-main-action, .event-listen-action { min-height:45px; padding-inline:17px; font-size:14px; }
  .event-collections { gap:26px; padding:15px clamp(25px,3.8vw,50px) 0; }
  .event-highlights { grid-template-columns:repeat(4,minmax(0,1fr)); gap:0; padding:14px 8px; }
  .event-highlights li { gap:10px; padding-inline:12px; }
  .event-highlights li + li { border-inline-start:1px solid var(--event-line); }
  .event-highlights svg { width:22px; height:22px; }
  .event-highlights strong { font-size:13px; }
  .event-highlights span { font-size:12px; }
  .event-track-name strong { font-size:14px; }
  .event-guests { grid-template-columns:repeat(4,minmax(0,1fr)); gap:20px 16px; }
}
@media (min-width:760px) {
  .event-playlist-layout {
    --event-playlist-row-height:clamp(38px,4.1vw,56px);
    --event-playlist-cover-width:calc(var(--event-playlist-row-height) * var(--event-playlist-preview-size) * 1.25);
    grid-template-columns:var(--event-playlist-cover-width) minmax(0,1fr);
    gap:22px;
  }
  .event-track {
    --event-track-cover-size:clamp(31px,3.2vw,44px);
    grid-template-columns:18px var(--event-track-cover-size) minmax(0,1fr) 50px 36px;
    gap:11px;
    box-sizing:border-box;
    height:var(--event-playlist-row-height);
    min-height:0;
    padding-block:2px;
  }
  .event-track img { width:var(--event-track-cover-size); height:var(--event-track-cover-size); }
  .event-track .event-track-name { gap:2px; }
  .event-track .event-track-name strong { font-size:clamp(14px,1.2vw,16px); }
  .event-track-number, .event-track .event-track-name small, .event-track-time { font-size:clamp(11px,1vw,13px); }
  .event-track .event-track-name > * { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
}
@media (min-width:820px) {
  .event-top-nav { display:flex; align-items:stretch; gap:clamp(12px,2vw,26px); margin-right:auto; }
  .event-top-nav a, .event-top-nav button { position:relative; display:grid; align-items:center; min-height:64px; color:var(--event-ink); font-size:13px; white-space:nowrap; }
  .event-top-nav button { padding:0; border:0; background:transparent; font-family:inherit; cursor:pointer; }
  .event-top-nav [aria-current] { color:var(--event-red); font-weight:750; }
  .event-top-nav [aria-current]::after { position:absolute; inset:auto 0 6px; height:2px; background:currentColor; content:''; }
  .event-top { gap:clamp(20px,4vw,52px); }
}
</style>
