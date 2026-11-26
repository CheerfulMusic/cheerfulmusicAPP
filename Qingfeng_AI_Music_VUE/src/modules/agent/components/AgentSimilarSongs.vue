<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import PlaybackIcon from '../../../shared/ui/PlaybackIcon.vue'
import { usePlayer, type PlayableTrack } from '../../../shared/player/store'
import { getDiscoverShelves, listDiscoverSongs, publicSongPlaceholder, type DiscoverSong } from '../../artist/api/artist'
import { discoverJazzRows, discoverRockRows } from '../../artist/model/discover-genre-tracks'
import { usePreviewTracks } from '../../home/model/tracks'
import { sortByHeat } from '../../home/model/hot-songs'
import { recordPreviewPlay } from '../../home/model/published-recommendations'
import { buildSimilarGroups, recommendationGenreLabels, type RecommendationGenre, type RecommendationRow } from '../model/similar-recommendations'

const props = defineProps<{ current?: PlayableTrack; currentGenre?: string }>()
const player = usePlayer(), previews = usePreviewTracks()
const releases = ref<DiscoverSong[]>([]), shelfSongs = ref<DiscoverSong[]>([])
const pageLoading = ref(false), shelvesLoading = ref(false), pageFailed = ref(false), shelvesFailed = ref(false)
const hasMore = ref(false), selectedGenre = ref(''), visibleLimit = ref(24)
let offset = 0, disposed = false
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
const label = (genre: RecommendationGenre) => {
  const labels = recommendationGenreLabels[genre]
  return tr(labels.zh, labels.en)
}
const editorial: RecommendationRow[] = [
  ...discoverRockRows.map(row => ({ ...row, genre: 'rock' as const, source: 'discover' as const })),
  ...discoverJazzRows.map(row => ({ ...row, genre: 'jazz-soul' as const, source: 'discover' as const })),
]
const groups = computed(() => buildSimilarGroups(sortByHeat(previews.value), [...releases.value, ...shelfSongs.value], props.current, props.currentGenre, editorial))
const filteredGroups = computed(() => groups.value.filter(group => !selectedGenre.value || group.genre === selectedGenre.value))
const queue = computed(() => filteredGroups.value.flatMap(group => group.rows.map(row => row.track)))
const visibleGroups = computed(() => {
  let remaining = visibleLimit.value
  return filteredGroups.value.flatMap(group => {
    const rows = group.rows.slice(0, Math.max(0, remaining))
    remaining -= rows.length
    return rows.length ? [{ ...group, rows }] : []
  })
})
const loading = computed(() => pageLoading.value || shelvesLoading.value)
const failed = computed(() => pageFailed.value || shelvesFailed.value)
const canShowMore = computed(() => queue.value.length > visibleLimit.value || hasMore.value)
watch(selectedGenre, () => { visibleLimit.value = 24 })

async function loadPage() {
  if (pageLoading.value || disposed) return
  pageLoading.value = true
  pageFailed.value = false
  try {
    const page = await listDiscoverSongs('popular', offset, '', '')
    if (disposed) return
    const unique = new Map(releases.value.map(song => [song.song.id, song]))
    for (const song of page.songs) unique.set(song.song.id, song)
    releases.value = [...unique.values()]
    offset += page.songs.length
    hasMore.value = page.hasMore && page.songs.length > 0
  } catch { if (!disposed) pageFailed.value = true }
  finally { if (!disposed) pageLoading.value = false }
}
async function loadShelves() {
  if (shelvesLoading.value || disposed) return
  shelvesLoading.value = true
  shelvesFailed.value = false
  try {
    const shelves = await getDiscoverShelves()
    if (!disposed) shelfSongs.value = shelves ? [...Object.values(shelves.genres).flat(), ...shelves.today, ...shelves.vocal] : []
  } catch { if (!disposed) shelvesFailed.value = true }
  finally { if (!disposed) shelvesLoading.value = false }
}
function retry() {
  if (pageFailed.value) void loadPage()
  if (shelvesFailed.value) void loadShelves()
}
async function more() {
  visibleLimit.value += 24
  if (hasMore.value) await loadPage()
}
async function play(row: RecommendationRow) {
  const wasPlaying = player.current?.audio === row.track.audio && (player.playing || player.starting)
  player.setQueue(queue.value)
  await player.toggle(row.track)
  if (!wasPlaying && player.playing && player.current?.audio === row.track.audio) void recordPreviewPlay(row.track)
}
function coverFallback(event: Event) {
  const image = event.target as HTMLImageElement
  if (!image.src.endsWith(publicSongPlaceholder)) image.src = publicSongPlaceholder
}
onMounted(() => { void loadPage(); void loadShelves() })
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <div class="similar-recommendations">
    <p class="similar-intro">{{ tr('发现更多好歌，同风格优先', 'Discover more songs, with similar styles first') }}</p>
    <div class="similar-filters" :aria-label="tr('按音乐风格筛选', 'Filter by music style')">
      <button type="button" class="similar-filter" :aria-pressed="selectedGenre === ''" @click="selectedGenre = ''">{{ tr('全部风格', 'All styles') }}</button>
      <button v-for="group in groups" :key="group.genre" type="button" class="similar-filter" :aria-pressed="selectedGenre === group.genre" @click="selectedGenre = group.genre">{{ label(group.genre) }}</button>
    </div>
    <p v-if="loading" class="similar-status" role="status">{{ tr('正在加载广场歌曲…', 'Loading songs from Discover…') }}</p>
    <p v-if="failed" class="similar-status" role="status">{{ tr('部分广场歌曲暂时无法加载', 'Some Discover songs are unavailable') }} <button type="button" class="similar-retry" :disabled="loading" @click="retry">{{ tr('重试', 'Retry') }}</button></p>
    <section v-for="group in visibleGroups" :key="group.genre" class="similar-group">
      <h3>{{ label(group.genre) }}<span v-if="group.similar" class="similar-match">{{ tr('同风格', 'Similar style') }}</span><span>{{ filteredGroups.find(item => item.genre === group.genre)?.rows.length }} {{ tr('首', 'songs') }}</span></h3>
      <button v-for="row in group.rows" :key="row.track.id" type="button" class="similar-song" :aria-label="tr('播放 ', 'Play ') + row.track.title" @click="play(row)">
        <img :src="row.track.cover" alt="" loading="lazy" @error="coverFallback"/>
        <span class="similar-song-copy"><strong>{{ row.track.title }}</strong><small>{{ row.stageName || (row.source === 'discover' ? tr('广场作品', 'Discover') : tr('精选试听', 'Featured preview')) }}</small></span>
        <span v-if="row.source === 'discover'" class="similar-source">{{ tr('广场', 'Discover') }}</span>
        <PlaybackIcon :playing="false"/>
      </button>
    </section>
    <p v-if="!queue.length && !loading" class="similar-status">{{ tr('暂无该风格的其他歌曲，试试其他风格', 'No other songs in this style yet. Try another style.') }}</p>
    <button v-if="canShowMore" type="button" class="similar-more" :disabled="loading" @click="more">{{ tr('加载更多歌曲', 'Load more songs') }}</button>
  </div>
</template>

<style scoped>
.similar-recommendations { text-align: left; }
.similar-intro { font-size: 11px; }
.similar-filters { display: flex; gap: 6px; overflow-x: auto; padding: 2px 2px 6px; margin-bottom: 8px; }
.similar-recommendations button { font: inherit; cursor: pointer; }
.similar-filter { flex: none; padding: 3px 10px; border: 1px solid #dcd0ef; border-radius: 16px; background: #ffffff66; color: #695778; font-size: 11px !important; }
.similar-filter[aria-pressed=true] { border-color: #9065db; background: #e7dbfa; color: #6230be; }
.similar-group + .similar-group { margin-top: 16px; }
.similar-group h3 { display: flex; align-items: center; gap: 8px; margin: 0 0 6px; color: #594472; font-size: 13px; }
.similar-group h3 span { font-size: 10px; font-weight: 400; color: #80738f; }
.similar-group h3 .similar-match { color: #7147a1; }
.similar-song { display: flex; align-items: center; gap: 10px; width: 100%; min-height: 58px; padding: 7px; border: 0; border-radius: 10px; background: transparent; color: #4e405f; text-align: left; }
.similar-song:hover { background: #ffffff80; }
.similar-song img { flex: none; width: 42px; height: 42px; border-radius: 8px; object-fit: cover; background: #e1d7ef; }
.similar-song-copy { display: grid; flex: 1; min-width: 0; line-height: 1.5; }
.similar-song-copy strong { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12px; font-weight: 600; }
.similar-song-copy small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 10px; color: #80738f; }
.similar-source { flex: none; font-size: 9px; color: #7955a7; }
.similar-song > svg { flex: none; width: 17px; height: 17px; color: #8051bd; }
.similar-more { width: 100%; margin-top: 14px; padding: 8px; border: 1px solid #d7c4ed; border-radius: 10px; background: #ffffff60; color: #7147a1; }
.similar-status { font-size: 11px; color: #80738f; }
.similar-retry { border: 0; background: transparent; color: #7147a1; text-decoration: underline; }
.similar-recommendations button:focus-visible { outline: 2px solid #8051bd; outline-offset: 2px; }
.similar-recommendations button:disabled { opacity: .55; cursor: wait; }
</style>
