<script setup lang="ts">
import {computed,ref,nextTick,onMounted,watch} from 'vue'
import {t,locale,discoverHref} from '../../../shared/i18n'
import {previewFilters} from '../model/tracks'
import {usePreviewPlaylists,filterPlaylists} from '../model/playlists'
import {hotFailure,hotLoginHint,loadHotSongs,loadMyReactions,signedIn,sortByHeat} from '../model/hot-songs'
import { loadEditorialPage, type EditorialPage } from '../../../shared/http/editorial'
import { useEditorialReturnRefresh } from '../../../shared/http/editorial-refresh'
import { editorialPreviewTrack } from '../model/editorial-tracks'
import { loadHouseRecommendations } from '../model/published-recommendations'
import { discoverInspirationPlaylists, inspirationGenres } from '../model/inspiration-genres'
import { getDiscoverShelves, type DiscoverShelves } from '../../artist/api/artist'
import { captureRef, editorialCapture, editorialPublicationReporter } from '../../../shared/http/editorial-capture'
import PlaylistCard from './PlaylistCard.vue'
import PlaylistDetails from './PlaylistDetails.vue'
const originalPlaylists=usePreviewPlaylists(),filter=ref('all'),more=ref(false),gallery=ref<HTMLElement>(),selectedPlaylist=ref('')
const defaultPlaylistLimit = 4
const featuredPlaylistOrder = new Map([
  ['global-pop', 0],
  ['hip-hop-rnb', 1],
  ['mandopop', 2],
  ['electronic', 3],
])
const playlistsExpanded = ref(false)
const placements=ref<EditorialPage>({})
const discoverPlacements=ref<EditorialPage>({})
const editorialStale=ref(false)
let placementRequest=0
async function refreshPlacements() {
  const request=++placementRequest
  let failed=false
  const failure=()=>{failed=true}
  const [discover,home]=await Promise.all([loadEditorialPage('discover',true,failure),loadEditorialPage('home',false,failure)])
  if(request===placementRequest){placements.value=home;discoverPlacements.value=discover;editorialStale.value=failed}
  return home
}
useEditorialReturnRefresh(refreshPlacements)
const discoverShelves=ref<DiscoverShelves>()
const playlists=computed(() => originalPlaylists.value.flatMap(playlist => {
  const slot = placements.value['home.trending.' + playlist.id]
  if (!slot) return [playlist]
  return slot.enabled && slot.tracks.length
    ? [{ ...playlist, tracks: slot.tracks.map(track => editorialPreviewTrack(track, playlist.tracks)) }] : []
}))
const englishHeading = 'Creation Inspiration'
const moreToggle=ref<HTMLButtonElement>()
const primaryFilters=previewFilters.slice(0,8),extraFilters=previewFilters.slice(8)
const selectedExtra=computed(()=>extraFilters.find(option=>option.id===filter.value))
// 热度顺序在打开页面时定一次：点赞或播放后不会把卡片在眼皮底下重排。
const ranking=ref<Record<string,number>>({})
function freezeRanking(){const all=playlists.value.flatMap(playlist=>playlist.tracks);ranking.value=Object.fromEntries(sortByHeat(all).map((track,index)=>[track.id,index]))}
const rankedPlaylists=computed(()=>playlists.value.map(playlist=>({
  ...playlist,
  tracks:[...playlist.tracks].sort((a,b)=>(ranking.value[a.id]??99)-(ranking.value[b.id]??99)),
})))
const genrePlaylists=computed(()=>discoverInspirationPlaylists(discoverPlacements.value,discoverShelves.value,
  originalPlaylists.value.flatMap(playlist=>playlist.tracks)))
const allPlaylists=computed(()=>[...rankedPlaylists.value,...genrePlaylists.value])
const fullQueues=computed(()=>new Map(allPlaylists.value.map(playlist=>[playlist.id,playlist.tracks])))
const visible=computed(()=>{
  const genre=inspirationGenres.find(item=>item.filter===filter.value)
  if(genre)return genrePlaylists.value.filter(playlist=>playlist.id===genre.id)
  const matches = filterPlaylists(filter.value==='all'?allPlaylists.value:rankedPlaylists.value,filter.value)
  const position = (id: string) => featuredPlaylistOrder.get(id) ?? featuredPlaylistOrder.size
  return matches.sort((a, b) => position(a.id) - position(b.id))
})
const shownPlaylists = computed(() => playlistsExpanded.value ? visible.value : visible.value.slice(0, defaultPlaylistLimit))
const details=computed(()=>allPlaylists.value.find(playlist=>playlist.id===selectedPlaylist.value))
const resultCount=computed(()=>shownPlaylists.value.reduce((total,playlist)=>total+playlist.tracks.length,0))
async function togglePlaylists() {
  playlistsExpanded.value = !playlistsExpanded.value
  if (playlistsExpanded.value) {
    await nextTick()
    gallery.value?.children.item(defaultPlaylistLimit)?.scrollIntoView({ block: 'nearest', inline: 'start' })
  }
}
async function choose(id:string){filter.value=id;more.value=false;playlistsExpanded.value=false;await nextTick();gallery.value?.scrollTo({left:0,behavior:'instant'});if(extraFilters.some(option=>option.id===id))moreToggle.value?.focus({preventScroll:true})}
onMounted(async()=>{
  const report=editorialPublicationReporter('home')
  if(report){await report();return}
  void getDiscoverShelves().then(value=>{discoverShelves.value=value}).catch(()=>{})
  const capture = editorialCapture('home')
  const [available, , houseReady] = await Promise.all([refreshPlacements(), loadHotSongs(),
    capture?.key === 'home.trending.electronic' ? loadHouseRecommendations() : Promise.resolve(true)])
  freezeRanking()
  if (capture) {
    const source = rankedPlaylists.value.find(playlist => capture.key === 'home.trending.' + playlist.id)
    capture.send(!houseReady || hotFailure.value || available[capture.key] ? undefined : source?.tracks.map(track => captureRef(track)))
  }
  void loadMyReactions()
})
// 登录状态变化后重新读取「我的点赞 / 收藏」，避免登出后仍显示已点赞。
watch(()=>signedIn(),()=>{void loadMyReactions()})
</script>
<template><section id="inspiration" class="p-width explore-music playlist-explore">
  <p v-if="editorialStale" role="status">{{t('推荐内容暂未更新，正在保留上次内容。')}} <button type="button" @click="refreshPlacements">{{t('重试')}}</button></p>
  <header class="explore-heading">
    <div>
      <h2>{{ locale === 'en' ? englishHeading : '创作灵感' }}</h2>
      <p v-if="locale !== 'en'" class="explore-heading-en" lang="en">{{ englishHeading }}</p>
    </div>
    <RouterLink class="explore-discover" :to="discoverHref">{{t('发现更多')}} <span aria-hidden="true">↗</span></RouterLink>
  </header>
  <p v-if="hotLoginHint" class="hot-notice" role="status">{{t(hotLoginHint)}}</p>
  <p v-if="hotFailure" class="hot-notice error" role="status">{{t(hotFailure)}}</p>
  <div class="explore-toolbar"><nav class="genre-tabs" :aria-label="t('筛选试听作品')"><button type="button" :class="{selected:filter==='all'}" :aria-pressed="filter==='all'" @click="choose('all')">{{t('全部')}}</button><button v-for="option in primaryFilters" :key="option.id" type="button" :class="{selected:filter===option.id}" :aria-pressed="filter===option.id" @click="choose(option.id)">{{t(option.label)}}</button><button ref="moreToggle" type="button" :class="{selected:!!selectedExtra}" :aria-expanded="more" aria-controls="explore-style-filters" @click="more=!more">{{selectedExtra?t(selectedExtra.label):t(more?'收起风格':'更多风格')}} <span aria-hidden="true">{{more?'−':'+'}}</span></button></nav><p class="swipe-hint">{{t('左右滑动，探索更多作品')}} <span aria-hidden="true">↔</span></p></div>
  <div v-if="more" id="explore-style-filters" class="playlist-style-filters"><nav class="genre-tabs" :aria-label="t('更多试听风格')"><button v-for="option in extraFilters" :key="option.id" type="button" :class="{selected:filter===option.id}" :aria-pressed="filter===option.id" @click="choose(option.id)">{{t(option.label)}}</button></nav></div>
  <p class="sr-only" role="status" aria-live="polite">{{ t('找到 {count} 首歌曲',{count:resultCount}) }}</p>
  <div id="inspiration-playlists" ref="gallery" class="explore-gallery" :class="{'is-filtered':filter!=='all'}" tabindex="0" :aria-label="t('试听歌单列表')"><PlaylistCard v-for="playlist in shownPlaylists" :key="playlist.id" :playlist="playlist" :queue="fullQueues.get(playlist.id)!" @more="selectedPlaylist=playlist.id"/></div>
  <button v-if="visible.length > defaultPlaylistLimit" class="explore-playlists-toggle" type="button" :aria-expanded="playlistsExpanded" aria-controls="inspiration-playlists" @click="togglePlaylists">
    {{ t(playlistsExpanded ? '收起' : '更多') }}
  </button>
  <p v-if="!visible.length" class="explore-no-results" role="status">{{t('这个风格的歌曲即将上新，先听听其他风格吧。')}}</p>
  <footer class="explore-footer"><h3>{{t('下一首，听见你的创作')}}</h3><RouterLink class="p-button" to="/create">{{t('开始创作')}} <span aria-hidden="true">↗</span></RouterLink></footer>
  <PlaylistDetails v-if="details" :playlist="details" hide-metrics @close="selectedPlaylist=''"/>
</section></template>
