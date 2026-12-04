<script setup lang="ts">
import { computed } from 'vue'
import { locale, t } from '../../../shared/i18n'
import { usePlayer } from '../../../shared/player/store'
import PlaybackIcon from '../../../shared/ui/PlaybackIcon.vue'
import EditorialCounts from '../../../shared/ui/EditorialCounts.vue'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import { discoverSongHref } from '../api/discover-song'
import { useDiscoverCoverFallback, type DiscoverShelfTrack } from '../model/discover-shelves'

const props = defineProps<{
  rows: DiscoverShelfTrack[]
  variant: 'square' | 'compact' | 'wide'
  label: string
  loading?: boolean
  failed?: boolean
  empty?: string
  showPlays?: boolean
  expanded?: boolean
  upcoming?: { title: string; cover: string }
  mobileList?: 'latest' | 'ranked'
  mobileExtraRows?: DiscoverShelfTrack[]
}>()
const emit = defineEmits<{ play: [row: DiscoverShelfTrack]; retry: [] }>()
const player = usePlayer()
const entries = computed(() => {
  const visible = new Set(props.rows.map(row => row.track.audio))
  return [
    ...props.rows.map(row => ({ row, mobileOnly: false })),
    ...(props.mobileExtraRows ?? []).filter(row => !visible.has(row.track.audio)).map(row => ({ row, mobileOnly: true })),
  ]
})
const formatCount = computed(() => new Intl.NumberFormat(locale.value, {
  notation: 'compact', maximumFractionDigits: 2, useGrouping: true,
}))

function isCurrent(row: DiscoverShelfTrack) {
  return player.current?.audio === row.track.audio
}

function isPlaying(row: DiscoverShelfTrack) {
  return isCurrent(row) && (player.playing || player.starting)
}

function clock(seconds: number) {
  const value = Math.max(0, Math.floor(seconds))
  return `${Math.floor(value / 60)}:${String(value % 60).padStart(2, '0')}`
}
</script>

<template>
  <ul v-if="entries.length" class="shelf-tracks" :class="[`shelf-${variant}`, { 'is-expanded': expanded, 'shelf-mobile-list': mobileList, 'shelf-mobile-ranked': mobileList === 'ranked', 'shelf-mobile-only': !rows.length }]" :aria-label="label" tabindex="0">
    <li v-for="({ row, mobileOnly }, index) in entries" :key="row.track.audio" :class="{ 'shelf-mobile-only': mobileOnly }">
      <div class="shelf-track" :class="{ 'is-playing': isPlaying(row) }">
        <span v-if="mobileList === 'ranked'" class="mobile-rank">{{ String(index + 1).padStart(2, '0') }}</span>
        <button type="button" class="shelf-track-play" :aria-pressed="isPlaying(row)"
          :aria-label="t(isPlaying(row) ? '暂停 {title}' : '试听 {title}', { title: row.track.title })"
          @click="emit('play', row)">
          <span v-if="mobileList" class="mobile-track-play" aria-hidden="true"><PlaybackIcon :playing="isPlaying(row)" /></span>
        </button>
        <span class="track-art">
          <img :src="row.track.cover" alt="" loading="lazy" decoding="async" @error="useDiscoverCoverFallback"
            :style="variant === 'wide' && row.wideCoverPosition ? { objectPosition: row.wideCoverPosition } : undefined">
          <span class="track-play" aria-hidden="true"><PlaybackIcon :playing="isPlaying(row)" /></span>
        </span>
        <span class="track-text">
          <RouterLink v-if="row.song && row.publishedAt" class="track-title" :to="discoverSongHref(row.song)" :title="row.track.title">{{ row.track.title }}</RouterLink>
          <span v-else class="track-title" :title="row.track.title">{{ row.track.title }}</span>
          <span v-if="row.stageName || (showPlays && row.plays !== undefined)" class="track-meta">
            <RouterLink v-if="row.stageName && row.artistId" class="track-artist"
              :to="{ name: 'artist-home', params: { id: row.artistId } }">{{ row.stageName }}</RouterLink>
            <span v-else-if="row.stageName" class="track-artist">{{ row.stageName }}</span>
            <span v-if="showPlays && row.plays !== undefined" class="track-count"><NavIcon name="play" />{{ formatCount.format(row.plays) }}</span>
          </span>
          <EditorialCounts v-if="row.track.editorialCounts" class="track-meta" :counts="row.track.editorialCounts" />
          <span v-if="props.variant === 'compact'" class="track-progress" aria-hidden="true">
            <progress :value="isCurrent(row) ? player.time : 0" :max="(isCurrent(row) && player.duration) || row.durationSeconds || 1" />
            {{ clock(isCurrent(row) ? player.time : 0) }} / {{ isCurrent(row) && player.duration ? clock(player.duration) : row.durationSeconds ? clock(row.durationSeconds) : '—' }}
          </span>
        </span>
      </div>
    </li>
    <li v-if="upcoming" key="upcoming">
      <div class="shelf-track shelf-track-upcoming">
        <span class="track-art">
          <img :src="upcoming.cover" alt="" loading="lazy" decoding="async">
        </span>
        <span class="track-text">
          <span class="track-title" :title="upcoming.title">{{ upcoming.title }}</span>
          <span class="track-meta">{{ t('待上线') }}</span>
        </span>
      </div>
    </li>
  </ul>
  <p v-else-if="loading" class="shelf-status" role="status">{{ t('正在加载歌曲…') }}</p>
  <div v-else-if="failed" class="shelf-status" role="alert">
    {{ t('暂时无法加载广场歌曲，请重试。') }}
    <button type="button" class="text-button" @click="emit('retry')">{{ t('重试') }}</button>
  </div>
  <p v-else class="shelf-status">{{ empty || t('暂时没有歌曲') }}</p>
</template>

<style scoped>
.shelf-tracks {
  display: grid;
  grid-auto-flow: column;
  gap: 24px;
  overflow-x: auto;
  margin: 0;
  padding: 0 0 10px;
  list-style: none;
  scrollbar-color: auto;
}
.shelf-tracks::-webkit-scrollbar { height: 4px; }
.shelf-tracks::-webkit-scrollbar-thumb { border-radius: 6px; background: #ced5ce; }
@supports not selector(::-webkit-scrollbar) {
  .shelf-tracks { scrollbar-color: #ced5ce transparent; scrollbar-width: thin; }
}
.shelf-tracks:focus-visible, .shelf-track-play:focus-visible { outline: 2px solid #c63b2a; outline-offset: -2px; }
.shelf-square { grid-auto-columns: 152px; }
.shelf-compact { grid-template-rows: repeat(4, 54px); grid-auto-columns: calc((100% - 72px) / 5); gap: 9px 18px; }
.shelf-wide { grid-auto-columns: calc((100% - 66px) / 3.42); gap: 22px; }
.shelf-tracks.is-expanded { grid-auto-flow: row; grid-template-columns: repeat(auto-fill, 152px); overflow-x: visible; }
.shelf-wide.is-expanded { grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); }
.shelf-tracks li, .track-text, .track-artist { min-width: 0; }
.shelf-track {
  position: relative;
  display: block;
  width: 100%;
  text-align: start;
}
.shelf-track-play { position: absolute; z-index: 1; inset: 0; width: 100%; padding: 0; border: 0; border-radius: inherit; background: transparent; }
a.track-artist, a.track-title { position: relative; z-index: 2; color: inherit; }
a.track-artist:is(:hover, :focus-visible), a.track-title:is(:hover, :focus-visible) { text-decoration: underline; }
.track-art { position: relative; display: block; overflow: hidden; border-radius: 4px; background: #eef0ed; }
.track-art img { display: block; width: 100%; height: 100%; object-fit: cover; }
.shelf-square .track-art { aspect-ratio: 1; }
.track-play {
  position: absolute;
  inset: auto 8px 8px auto;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: #17231cc2;
  color: white;
  opacity: 0;
}
.track-play svg, .track-count svg { width: 12px; height: 12px; }
.shelf-track:hover .track-play, .shelf-track-play:focus-visible + .track-art .track-play { opacity: 1; }
@media (hover: none) {
  .shelf-wide .track-play, .shelf-compact .track-play, .shelf-track.is-playing .track-play { opacity: 1; }
}
.track-text { display: block; margin-top: 7px; }
.track-title, .track-artist { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.track-title { font-size: 14px; font-weight: 500; line-height: 1.4; }
.track-meta { display: flex; align-items: center; justify-content: space-between; gap: 6px; margin-top: 3px; color: var(--discover-muted); font-size: 12px; }
.track-count { display: flex; flex: none; align-items: center; gap: 3px; font-size: 11px; }
.shelf-compact .shelf-track { display: grid; grid-template-columns: 44px minmax(0, 1fr); align-items: center; gap: 12px; height: 54px; border-bottom: 1px solid #eef0ee; }
.shelf-compact .shelf-track-play { inset: 5px auto auto 0; width: 44px; height: 44px; border-radius: 6px; }
.shelf-compact .track-art { width: 44px; height: 44px; }
.shelf-compact .track-play { inset: auto 3px 3px auto; width: 22px; height: 22px; }
.shelf-compact .track-text { margin: 0; padding-right: 4px; }
.shelf-compact .track-title { font-size: 13px; }
.shelf-compact .track-meta { margin-top: 2px; font-size: 11px; }
.shelf-compact .shelf-track:is(:hover, :focus-within, .is-playing) { border-color: transparent; border-radius: 4px; background: #f1f6f2; }
.track-progress { display: none; align-items: center; gap: 5px; margin-top: 3px; color: #426957; font-size: 9px; line-height: 1; white-space: nowrap; }
.shelf-track:is(:hover, :focus-within, .is-playing) .track-progress { display: flex; }
.track-progress progress { flex: 1; width: 0; height: 3px; accent-color: #547d64; }
.shelf-wide .shelf-track { display: flex; align-items: flex-end; height: 114px; padding: 12px 42px 12px 14px; overflow: hidden; isolation: isolate; border-radius: 6px; color: #fff; }
.shelf-wide .track-art { position: absolute; z-index: -1; inset: 0; }
.shelf-wide .track-art::after { position: absolute; inset: 0; background: linear-gradient(0deg, #111924d9, transparent 80%); content: ''; }
.shelf-wide .track-play { z-index: 1; }
.shelf-wide .track-title { font-size: 16px; font-weight: 600; }
.shelf-wide .track-meta { color: #f0f5ef; font-size: 11px; }
.shelf-track-upcoming .track-meta { width: fit-content; padding: 2px 7px; border-radius: 4px; background: #162824d9; }
.mobile-rank, .mobile-track-play, .shelf-mobile-only { display: none; }
.shelf-status { margin: 0; padding: 14px 0; color: var(--discover-muted); font-size: 13px; }
.shelf-status button { margin-inline-start: 6px; }
@media (max-width: 1100px) {
  .shelf-compact { grid-auto-columns: max(154px, (100% - 72px) / 5); }
  .shelf-wide { grid-auto-columns: max(200px, (100% - 66px) / 3.42); }
}
@media (max-width: 760px) {
  .shelf-compact { grid-template-rows: 54px; }
  li.shelf-mobile-only { display: list-item; }
  .shelf-square.shelf-mobile-only { display: grid; }
  .shelf-square:not(.shelf-mobile-list), .shelf-wide:not(.is-expanded) {
    margin-inline-end: calc(-1 * var(--discover-gutter));
    padding-inline-end: var(--discover-gutter);
    gap: 12px;
    scroll-snap-type: x proximity;
    scrollbar-width: none;
  }
  .shelf-square:not(.shelf-mobile-list) { grid-auto-columns: clamp(97px, 32.3vw, 143px); }
  .shelf-wide:not(.is-expanded) { grid-auto-columns: clamp(188px, 55vw, 245px); }
  .shelf-square:not(.shelf-mobile-list) li, .shelf-wide:not(.is-expanded) li { scroll-snap-align: start; }
  .shelf-square:not(.shelf-mobile-list) .track-title { font-weight: 600; }
  .shelf-wide .shelf-track { height: 107px; }
  .shelf-mobile-list, .shelf-mobile-list.is-expanded {
    display: block;
    padding: 0;
    overflow: visible;
  }
  .shelf-mobile-list:not(.is-expanded) > li:nth-child(n+4) { display: none; }
  .shelf-mobile-list .shelf-track {
    display: grid;
    grid-template-columns: 46px minmax(0, 1fr) 44px;
    align-items: center;
    column-gap: 10px;
    height: auto;
    min-height: 60px;
    border-bottom: 1px solid var(--discover-line);
  }
  .shelf-mobile-ranked .shelf-track { grid-template-columns: 19px 40px minmax(0, 1fr) 44px; }
  .shelf-mobile-list .track-art { grid-column: 1; grid-row: 1; width: 46px; height: 46px; }
  .shelf-mobile-ranked .track-art { grid-column: 2; width: 40px; height: 40px; }
  .shelf-mobile-list .track-text { grid-column: 2; grid-row: 1; margin: 0; padding: 0; }
  .shelf-mobile-ranked .track-text { grid-column: 3; }
  .shelf-mobile-list .track-title { font-size: 14px; font-weight: 600; }
  .shelf-mobile-list .track-meta { margin-top: 2px; font-size: 12px; }
  .shelf-mobile-list .track-play, .shelf-mobile-list .track-progress { display: none; }
  .shelf-mobile-list .shelf-track-play {
    position: static;
    grid-column: 3;
    grid-row: 1;
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    border-radius: 50%;
  }
  .shelf-mobile-ranked .shelf-track-play { grid-column: 4; }
  .mobile-track-play {
    display: grid;
    place-items: center;
    width: 30px;
    height: 30px;
    border-radius: 50%;
    color: #293b32;
    background: #eef2ec;
  }
  .mobile-track-play svg { width: 13px; height: 13px; }
  .mobile-rank { display: block; grid-column: 1; grid-row: 1; color: var(--discover-muted); font-variant-numeric: tabular-nums; }
  .shelf-mobile-ranked li:first-child .mobile-rank { color: var(--discover-accent); font-weight: 700; }
}
@media (max-width: 600px) {
  .shelf-square.is-expanded { grid-template-columns: repeat(auto-fill, 122px); }
  .shelf-compact { grid-auto-columns: 150px; column-gap: 14px; }
  .shelf-compact:not(.shelf-mobile-list) .shelf-track { gap: 8px; }
}
@media (max-width: 760px) and (hover: none) {
  .shelf-square:not(.shelf-mobile-list) .track-play { opacity: 1; }
}
</style>
