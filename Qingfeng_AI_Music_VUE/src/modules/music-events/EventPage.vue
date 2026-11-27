<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { discoverHref, locale, t } from '../../shared/i18n'
import { homePaths } from '../../shared/i18n/home-seo'
import LanguageSwitcher from '../../shared/i18n/LanguageSwitcher.vue'
import { usePlayer } from '../../shared/player/store'
import BrandLogo from '../../shared/ui/BrandLogo.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
import PlaybackIcon from '../../shared/ui/PlaybackIcon.vue'
import { useDiscoverCoverFallback } from '../artist/model/discover-shelves'
import { eventPublicUrl, type MusicEvent } from './event'
import { loadEventPlaylist, type EventTrack } from './playlist'

const props = defineProps<{ event: MusicEvent }>()
const player = usePlayer()
const playlist = ref<EventTrack[]>([])
const guests = ref<EventTrack[]>([])
const loading = ref(false)
const unavailable = ref(false)
const expanded = ref(false)
const showSamples = import.meta.env.DEV && import.meta.env.VITE_NEW_YORK_PREVIEW === 'true' &&
  !props.event.recordings.length && !props.event.guestRecordings.length
const visibleTracks = computed(() => expanded.value ? playlist.value : playlist.value.slice(0, 3))
const currentPlaylistTrack = computed(() => playlist.value.find(({ track }) => track.audio === player.current?.audio))
const playlistPlaying = computed(() => !!currentPlaylistTrack.value && (player.playing || player.starting))

async function loadCollections() {
  loading.value = true
  try {
    if (showSamples) {
      const { tracks } = await import('../home/model/tracks')
      const samples = (ids: string[]) => ids.flatMap(id => {
        const track = tracks.find(item => item.id === id)
        return track ? [{ track, credit: track.subtitle, durationSeconds: track.durationSeconds }] : []
      })
      playlist.value = samples(['river-instrumental', 'hometown-electronic', 'rain-disco'])
      guests.value = samples(['tomorrow-rock', 'scenery-folk'])
    } else {
      const [curated, live] = await Promise.all([
        loadEventPlaylist(props.event.recordings),
        loadEventPlaylist(props.event.guestRecordings),
      ])
      playlist.value = curated.tracks
      guests.value = live.tracks
      unavailable.value = curated.unavailable || live.unavailable
    }
  } finally { loading.value = false }
}
onMounted(() => { void loadCollections() })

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
  return `${Math.floor(whole / 60)}:${String(whole % 60).padStart(2, '0')}`
}

const qrDialog = ref<HTMLDialogElement>()
const qrCode = ref('')
const qrLoading = ref(false)
const shareUrl = computed(() => eventPublicUrl(props.event))
async function openQr() {
  qrDialog.value?.showModal()
  if (qrCode.value || qrLoading.value) return
  qrLoading.value = true
  try {
    const { default: QRCode } = await import('qrcode')
    qrCode.value = await QRCode.toDataURL(shareUrl.value, { width: 224, margin: 4, errorCorrectionLevel: 'M' })
  } catch {
    // The link underneath is available even if QR generation fails.
  } finally { qrLoading.value = false }
}
</script>

<template>
  <div class="event-page">
    <header class="event-top">
      <RouterLink :to="homePaths[locale]" :aria-label="t('Cheerful Music 青风音乐首页')"><BrandLogo compact /></RouterLink>
      <div class="event-top-actions">
        <RouterLink class="event-discover" :to="discoverHref">{{ t('广场') }}</RouterLink>
        <LanguageSwitcher />
        <button class="event-qr-button" type="button" :aria-label="t('活动二维码')" @click="openQr">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" aria-hidden="true"><path d="M3 3h6v6H3zM15 3h6v6h-6zM3 15h6v6H3zM13 13h4v4m4-4v3m-8 5v-4m4 4h4v-2M6 6h.01m12 0h.01M6 18h.01"/></svg>
        </button>
      </div>
    </header>

    <section class="event-hero" aria-labelledby="event-title">
      <img class="event-hero-photo" :src="event.artwork" :style="{ objectPosition: event.artworkPosition }" alt="" width="1500" height="1000" fetchpriority="high">
      <div class="event-hero-copy">
        <p>{{ event.copy[locale].name }} <span aria-hidden="true">·</span> <time :datetime="event.date">{{ event.copy[locale].date }}</time></p>
        <h1 id="event-title" lang="en">{{ event.title }}</h1>
        <button v-if="playlist.length" type="button" class="event-main-action" @click="playPlaylist">
          <PlaybackIcon :playing="playlistPlaying" />{{ t(playlistPlaying ? '暂停峰会歌单' : '播放峰会歌单') }}
        </button>
        <a v-else class="event-main-action" href="#event-playlist">{{ t('查看峰会歌单') }} <span aria-hidden="true">↓</span></a>
      </div>
    </section>

    <div class="event-collections">
      <p v-if="showSamples" class="event-notice">{{ t('本地预览使用平台试听样例。') }}</p>
      <div v-if="unavailable" class="event-notice" role="status">
        {{ t('部分峰会歌曲暂时无法加载。') }}
        <button type="button" class="event-retry" :disabled="loading" @click="loadCollections">{{ t('重试') }}</button>
      </div>
      <section id="event-playlist" class="event-playlist" aria-labelledby="event-playlist-title">
        <h2 id="event-playlist-title">{{ t('峰会精选歌单') }}</h2>
        <p class="event-section-note" lang="en">{{ event.playlistTitle }}</p>
        <ul v-if="playlist.length" class="event-tracks">
          <li v-for="item in visibleTracks" :key="item.track.id">
            <button type="button" class="event-track" :aria-label="t(playing(item) ? '暂停 {title}' : '试听 {title}', { title: item.track.title })" @click="play(item, playlist)">
              <img :src="item.track.cover" alt="" width="44" height="44" loading="lazy" @error="useDiscoverCoverFallback">
              <span class="event-track-name"><strong>{{ item.track.title }}</strong><small>{{ showSamples ? t(item.credit) : item.credit }}</small></span>
              <span v-if="duration(item.durationSeconds)" class="event-track-time">{{ duration(item.durationSeconds) }}</span>
              <span class="event-track-play"><PlaybackIcon :playing="playing(item)" /></span>
            </button>
          </li>
        </ul>
        <p v-else class="event-placeholder" role="status">{{ t(loading ? '正在加载歌曲…' : unavailable ? '暂时无法加载峰会歌单。' : '峰会歌单即将公布。') }}</p>
        <button v-if="playlist.length > 3" type="button" class="event-more" :aria-expanded="expanded" @click="expanded = !expanded">
          {{ t(expanded ? '收起' : '查看全部 {count} 首', { count: playlist.length }) }}
        </button>
      </section>
      <section class="event-guest-section" aria-labelledby="event-guest-title">
        <h2 id="event-guest-title">{{ event.copy[locale].guestTitle }}</h2>
        <p class="event-section-note">{{ t('峰会嘉宾创作的音乐') }}</p>
        <ul v-if="guests.length" class="event-guests">
          <li v-for="item in guests" :key="item.track.id">
            <button type="button" class="event-guest" :aria-label="t(playing(item) ? '暂停 {title}' : '试听 {title}', { title: item.track.title })" @click="play(item, guests)">
              <span class="event-guest-art">
                <img :src="item.track.cover" alt="" width="260" height="146" loading="lazy" @error="useDiscoverCoverFallback">
                <span class="event-guest-play"><PlaybackIcon :playing="playing(item)" /></span>
              </span>
              <span class="event-track-name"><strong>{{ item.track.title }}</strong><small>{{ showSamples ? t(item.credit) : item.credit }}</small></span>
            </button>
          </li>
        </ul>
        <p v-else class="event-placeholder" role="status">{{ t(loading ? '正在加载歌曲…' : '这里将展示现场嘉宾的作品。') }}</p>
      </section>
    </div>
    <dialog ref="qrDialog" class="event-share" aria-labelledby="event-share-title">
      <header><h2 id="event-share-title">{{ t('活动二维码') }}</h2><button type="button" :aria-label="t('关闭')" @click="qrDialog?.close()"><NavIcon name="close" /></button></header>
      <img v-if="qrCode" :src="qrCode" :alt="t('扫描二维码打开峰会页面')" width="224" height="224">
      <p v-else-if="qrLoading" role="status">{{ t('加载中…') }}</p>
      <p v-else role="status">{{ t('二维码暂不可用，可以复制活动链接。') }}</p>
      <p class="event-share-url">{{ shareUrl }}</p>
    </dialog>
  </div>
</template>

<style scoped>
.event-page { --event-ink:#182337; --event-muted:#536075; --event-orange:#a63e2e; --event-line:#e4e7ed; --event-paper:#f2f5f9; max-width:1240px; margin-inline:auto; padding:0 12px 32px; color:var(--event-ink); }
.event-top { display:flex; justify-content:space-between; align-items:center; gap:8px; min-height:60px; padding-inline:3px; }
.event-top-actions { display:flex; align-items:center; gap:10px; }
.event-discover { display:none; }
.event-qr-button, .event-share header button { display:grid; place-items:center; width:44px; height:44px; padding:0; border:0; border-radius:50%; background:transparent; color:var(--event-ink); }
.event-qr-button:hover, .event-share header button:hover { background:var(--event-paper); }
.event-top-actions svg, .event-share header svg { width:20px; height:20px; }
.event-hero { position:relative; isolation:isolate; display:flex; align-items:flex-end; overflow:hidden; min-height:255px; padding:20px; border-radius:16px; color:#fff9ed; background:#121d34; }
.event-hero-photo, .event-hero::before { position:absolute; inset:0; height:100%; width:100%; }
.event-hero-photo { z-index:-2; object-fit:cover; }
.event-hero::before { z-index:-1; background:linear-gradient(90deg,#0b142deb,#111a3692 56%,#111a3624); content:''; }
.event-hero-copy p { margin:0 0 9px; color:#ffe2b6; font-size:12px; line-height:1.45; font-weight:650; }
.event-hero-copy p span { margin-inline:3px; }
.event-hero h1 { max-width:9ch; margin:0 0 16px; color:#fff8eb; font-size:clamp(39px,11vw,68px); font-weight:800; line-height:.94; letter-spacing:-.07em; }
.event-main-action { display:inline-flex; align-items:center; justify-content:center; gap:8px; min-height:44px; padding:7px 15px; border:0; border-radius:24px; color:#21150f; background:#ff995f; font-size:13px; font-weight:750; text-decoration:none; }
.event-main-action:hover { color:#21150f; background:#ffb280; }
.event-main-action svg { width:15px; height:15px; }
.event-collections { display:grid; gap:22px; padding:19px 4px 0; }
.event-collections h2 { margin:0; color:var(--event-ink); font-size:21px; line-height:1.22; letter-spacing:-.035em; }
.event-section-note { margin:4px 0 8px; color:var(--event-muted); font-size:12px; line-height:1.45; }
.event-tracks, .event-guests { margin:0; padding:0; list-style:none; }
.event-track { display:grid; grid-template-columns:44px minmax(0,1fr) auto auto; align-items:center; gap:9px; width:100%; min-height:53px; padding:4px 0; border:0; border-bottom:1px solid var(--event-line); background:transparent; color:inherit; text-align:left; }
.event-track:hover, .event-track:focus-visible { background:var(--event-paper); }
.event-track img { width:44px; height:44px; border-radius:7px; object-fit:cover; }
.event-track-name { display:grid; gap:3px; min-width:0; }
.event-track-name strong { overflow-wrap:anywhere; font-size:13px; font-weight:750; line-height:1.25; }
.event-track-name small, .event-track-time { color:var(--event-muted); font-size:11px; line-height:1.2; }
.event-track-time { justify-self:end; font-variant-numeric:tabular-nums; }
.event-track-play { display:grid; place-items:center; grid-column:4; width:28px; color:var(--event-orange); }
.event-track-play svg, .event-guest-play svg { width:14px; height:14px; }
.event-more, .event-retry { min-height:44px; padding:4px 0; border:0; color:var(--event-orange); background:none; font-size:13px; font-weight:700; text-align:left; }
.event-more:hover, .event-retry:hover { text-decoration:underline; }
.event-guests { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:10px; }
.event-guest { display:block; width:100%; height:100%; overflow:hidden; padding:0; border:0; border-radius:10px; color:inherit; background:var(--event-paper); text-align:left; }
.event-guest-art { position:relative; display:block; }
.event-guest-art img { width:100%; height:auto; aspect-ratio:1.8; object-fit:cover; display:block; }
.event-guest-play { position:absolute; inset:auto 7px 7px auto; display:grid; place-items:center; width:30px; height:30px; border-radius:50%; color:#fff; background:#101a29e0; }
.event-guest .event-track-name { padding:8px; }
.event-notice, .event-placeholder { margin:0; color:var(--event-muted); font-size:13px; }
.event-notice { grid-column:1/-1; }
.event-placeholder { padding:12px 0; border-top:1px solid var(--event-line); }
.event-retry { margin-inline-start:8px; }
.event-share { width:min(320px,calc(100% - 26px)); margin:auto; padding:16px; border:1px solid var(--event-line); border-radius:17px; color:var(--event-ink); background:white; text-align:center; }
.event-share::backdrop { background:#111a36ac; }
.event-share header { display:flex; justify-content:space-between; align-items:center; gap:7px; text-align:left; }
.event-share h2 { margin:0; font-size:18px; }
.event-share p { margin:8px 0 0; font-size:13px; }
.event-share img { display:block; max-width:100%; height:auto; margin-inline:auto; }
.event-share-url { overflow-wrap:anywhere; user-select:all; }
@media (min-width:700px) {
  .event-page { padding:0 24px 48px; }
  .event-top { min-height:70px; padding-inline:10px; }
  .event-discover { display:inline-flex; color:var(--event-orange); font-size:13px; font-weight:650; }
  .event-top-actions { gap:18px; }
  .event-hero { min-height:360px; padding:clamp(25px,5vw,58px); }
  .event-hero h1 { font-size:clamp(60px,7.8vw,106px); margin-bottom:22px; }
  .event-hero-copy p { font-size:14px; }
  .event-collections { grid-template-columns:minmax(0,1.1fr) minmax(0,1fr); gap:24px 36px; padding:26px 10px 0; }
  .event-collections h2 { font-size:25px; }
  .event-track { grid-template-columns:44px minmax(0,1fr) auto 29px; }
}
</style>
