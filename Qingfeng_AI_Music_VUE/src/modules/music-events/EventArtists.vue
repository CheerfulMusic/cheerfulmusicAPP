<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { t } from '../../shared/i18n'
import { publicAvatarUrl } from '../artist/api/artist'
import ArtistAvatar from '../artist/components/ArtistAvatar.vue'
import { getSummitArtists, summitArtistPage, type SummitArtistPage } from './artists'

const props = withDefaults(defineProps<{ full?: boolean }>(), { full: false })
const route = useRoute()
const result = ref<SummitArtistPage>()
const loading = ref(true)
const unavailable = ref(false)
const retry = ref(0)
const requestedPage = computed(() => props.full ? summitArtistPage(route.query.page) : 1)
const pages = computed(() => Math.max(1, Math.ceil((result.value?.total ?? 0) / 24)))
const page = computed(() => result.value?.page ?? requestedPage.value)

watch([requestedPage, () => props.full, retry], async ([requested, full], _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  loading.value = true
  unavailable.value = false
  result.value = undefined
  try {
    const response = await getSummitArtists(full, requested)
    if (current) result.value = response
  } catch {
    if (current) unavailable.value = true
  } finally {
    if (current) loading.value = false
  }
}, { immediate: true })
</script>

<template>
  <section id="event-artists" class="event-artists" aria-labelledby="event-artists-title" :aria-busy="loading">
    <div class="event-artists-heading">
      <div>
        <h2 id="event-artists-title">{{ t('峰会创作音乐人') }}</h2>
        <p class="event-artists-description">{{ t('在纽约，让自己的故事被听见。') }}</p>
      </div>
      <RouterLink v-if="!full && (result?.total ?? 0) > 8" class="event-section-link" to="/newyork/artists">
        {{ t('查看全部') }} <span aria-hidden="true">→</span>
      </RouterLink>
      <span v-if="full && result" class="event-artists-total">{{ t('共 {count} 位音乐人', { count: result.total }) }}</span>
    </div>
    <ul v-if="result?.artists.length" class="event-artist-grid">
      <li v-for="artist in result.artists" :key="artist.artistId" class="event-artist-card">
        <ArtistAvatar :name="artist.stageName" :src="artist.avatarKey ? publicAvatarUrl(artist.artistId, artist.avatarKey) : undefined" />
        <div class="event-artist-copy">
          <strong :title="artist.stageName">{{ artist.stageName }}</strong>
          <p>{{ t('{count} 首峰会作品', { count: artist.songs }) }}</p>
          <RouterLink class="event-artist-link" :to="{ name: 'artist-home', params: { id: artist.artistId } }" :aria-label="t('查看 {name} 的主页', { name: artist.stageName })">
            {{ t('查看主页') }}
          </RouterLink>
        </div>
      </li>
    </ul>
    <p v-else class="event-artist-note" role="status">
      {{ t(loading ? '正在加载音乐人…' : unavailable ? '暂时无法加载峰会音乐人。' : '发布第一首峰会歌曲，成为这里的创作音乐人。') }}
      <button v-if="unavailable && !loading" type="button" class="event-section-link" @click="retry++">{{ t('重试') }}</button>
    </p>
    <nav v-if="full && result && pages > 1" class="event-artists-pagination" :aria-label="t('音乐人分页')">
      <RouterLink v-if="page > 1" class="event-page-button" :to="{ path: '/newyork/artists', query: { page: page - 1 } }">{{ t('上一页') }}</RouterLink>
      <button v-else type="button" class="event-page-button" disabled>{{ t('上一页') }}</button>
      <span aria-live="polite">{{ t('第 {page} / {pages} 页', { page, pages }) }}</span>
      <RouterLink v-if="page < pages" class="event-page-button" :to="{ path: '/newyork/artists', query: { page: page + 1 } }">{{ t('下一页') }}</RouterLink>
      <button v-else type="button" class="event-page-button" disabled>{{ t('下一页') }}</button>
    </nav>
  </section>
</template>

<style scoped>
.event-artists { --event-ink:#171923; --event-muted:#5c5b65; --event-red:#c91f27; --event-pink:#fcf2f1; --event-line:#ece7e6; padding-top:22px; border-top:1px solid var(--event-line); scroll-margin-top:28px; }
.event-artists-heading { display:flex; align-items:flex-start; justify-content:space-between; gap:12px; margin-bottom:15px; }
.event-artists-heading h2 { margin:0; color:var(--event-ink); font-size:clamp(21px,2.2vw,28px); line-height:1.25; letter-spacing:-.025em; }
.event-artists-description { margin:7px 0 0; color:var(--event-muted); font-size:13px; line-height:1.5; }
.event-artists-total { flex-shrink:0; padding-top:7px; color:var(--event-muted); font-size:13px; }
.event-artist-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:0 12px; padding:0; margin:0; list-style:none; }
.event-artist-card { --artist-avatar-size:44px; display:flex; align-items:center; min-width:0; min-height:104px; gap:8px; padding:15px 0; border-bottom:1px solid var(--event-line); }
.event-artist-copy { min-width:0; }
.event-artist-copy strong { display:block; color:var(--event-ink); font-size:13px; line-height:1.3; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
.event-artist-copy p, .event-artist-note { margin:4px 0 0; color:var(--event-muted); font-size:12px; line-height:1.5; }
.event-artist-note { padding:16px 0; }
.event-artist-link { display:inline-flex; align-items:center; margin-top:6px; min-height:30px; padding:2px 10px; border:1px solid var(--event-red); border-radius:20px; color:var(--event-red); font-size:12px; font-weight:650; text-decoration:none; }
.event-artist-link:hover { background:var(--event-pink); }
.event-section-link { display:inline-flex; align-items:center; gap:5px; flex-shrink:0; min-height:38px; padding:0 4px; border:0; background:none; color:var(--event-red); font-size:13px; font-weight:700; text-decoration:none; }
.event-artists-pagination { display:flex; flex-wrap:wrap; align-items:center; justify-content:center; gap:16px; margin-top:28px; color:var(--event-muted); font-size:13px; }
.event-page-button { display:inline-flex; align-items:center; justify-content:center; min-height:40px; padding:7px 16px; border:1px solid var(--event-line); border-radius:22px; background:white; color:var(--event-ink); font:inherit; text-decoration:none; }
.event-page-button:disabled { opacity:.4; }
@media (min-width:650px) {
  .event-artist-grid { grid-template-columns:repeat(4,minmax(0,1fr)); gap:0 20px; }
  .event-artist-card { --artist-avatar-size:clamp(44px,5.5vw,64px); gap:12px; min-height:112px; }
  .event-artist-copy strong { font-size:15px; }
}
@media (pointer:coarse) { .event-artist-link, .event-section-link, .event-page-button { min-height:44px; } }
</style>
