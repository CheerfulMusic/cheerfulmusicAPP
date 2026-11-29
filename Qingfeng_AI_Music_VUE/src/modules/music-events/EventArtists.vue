<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { locale, t, type Locale } from '../../shared/i18n'
import { getPublicArtist, publicAvatarUrl } from '../artist/api/artist'
import ArtistAvatar from '../artist/components/ArtistAvatar.vue'
import type { EventArtist } from './event'

interface ArtistCard {
  id?: string
  name: string
  avatar?: string
  description: Record<Locale, string>
}

const props = defineProps<{ artists: readonly EventArtist[]; preview: boolean }>()
const samples: ArtistCard[] = [
  { name: 'Lena Moore', avatar: '/brand/events/new-york-2026/artist-lena.webp', description: { en: 'Singer-songwriter · NYC', 'zh-CN': '唱作人 · 纽约' } },
  { name: 'The Metro Line', avatar: '/brand/events/new-york-2026/artist-metro.webp', description: { en: 'Indie band · Brooklyn', 'zh-CN': '独立乐队 · 布鲁克林' } },
  { name: 'Kai Rivera', avatar: '/brand/events/new-york-2026/artist-kai.webp', description: { en: 'Electronic · NYC', 'zh-CN': '电子音乐 · 纽约' } },
  { name: 'Elise Park', avatar: '/brand/events/new-york-2026/artist-elise.webp', description: { en: 'Pop · Manhattan', 'zh-CN': '流行 · 曼哈顿' } },
]
const cards = ref<ArtistCard[]>(props.preview ? samples : [])
const loading = ref(false)
const unavailable = ref(false)
const expanded = ref(false)
const visibleArtists = computed(() => expanded.value ? cards.value : cards.value.slice(0, 4))

async function loadArtists() {
  if (!props.artists.length) return
  loading.value = true
  try {
    const results = await Promise.allSettled(props.artists.map(async ({ id, description }): Promise<ArtistCard> => {
      const artist = await getPublicArtist(id)
      return { id, name: artist.stageName, description, avatar: artist.avatarKey ? publicAvatarUrl(id, artist.avatarKey) : undefined }
    }))
    cards.value = results.flatMap(result => result.status === 'fulfilled' ? [result.value] : [])
    unavailable.value = results.some(result => result.status === 'rejected')
  } finally { loading.value = false }
}
onMounted(() => { void loadArtists() })
</script>

<template>
  <section class="event-artists" aria-labelledby="event-artists-title">
    <div class="event-artists-heading">
      <h2 id="event-artists-title">{{ t('纽约本地音乐人') }}</h2>
      <button v-if="cards.length > 4" type="button" class="event-section-link" :aria-expanded="expanded" @click="expanded = !expanded">
        {{ t(expanded ? '收起' : '查看全部') }} <span aria-hidden="true">→</span>
      </button>
    </div>
    <ul v-if="cards.length" class="event-artist-grid">
      <li v-for="artist in visibleArtists" :key="artist.id ?? artist.name" class="event-artist-card">
        <ArtistAvatar :name="artist.name" :src="artist.avatar" />
        <div class="event-artist-copy">
          <strong>{{ artist.name }}</strong>
          <p>{{ artist.description[locale] }}</p>
          <RouterLink v-if="artist.id" class="event-artist-link" :to="{ name: 'artist-home', params: { id: artist.id } }" :aria-label="t('查看 {name} 的主页', { name: artist.name })">
            {{ t('查看主页') }}
          </RouterLink>
        </div>
      </li>
    </ul>
    <p v-else-if="!unavailable" class="event-artist-note" role="status">{{ t(loading ? '正在加载音乐人…' : '音乐人名单即将公布。') }}</p>
    <div v-if="unavailable" class="event-artist-note" role="status">
      {{ t('部分音乐人资料暂时无法加载。') }}
      <button type="button" class="event-section-link" :disabled="loading" @click="loadArtists">{{ t('重试') }}</button>
    </div>
  </section>
</template>

<style scoped>
.event-artists { padding-top:22px; border-top:1px solid var(--event-line); }
.event-artists-heading { display:flex; align-items:center; justify-content:space-between; gap:8px; margin-bottom:15px; }
.event-artists-heading h2 { margin:0; color:var(--event-ink); font-size:clamp(21px,2.2vw,28px); line-height:1.18; letter-spacing:-.025em; }
.event-artist-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:0 12px; padding:0; margin:0; list-style:none; }
.event-artist-card { --artist-avatar-size:42px; display:flex; align-items:center; min-width:0; min-height:71px; gap:8px; padding:9px 0; border-bottom:1px solid var(--event-line); }
.event-artist-copy { min-width:0; }
.event-artist-copy strong { display:block; font-size:13px; line-height:1.18; overflow-wrap:anywhere; }
.event-artist-copy p, .event-artist-note { margin:4px 0 0; color:var(--event-muted); font-size:12px; line-height:1.35; }
.event-artist-link { display:inline-flex; align-items:center; margin-top:6px; min-height:30px; padding:2px 10px; border:1px solid var(--event-red); border-radius:20px; color:var(--event-red); font-size:12px; font-weight:650; }
.event-artist-link:hover { background:var(--event-pink); text-decoration:none; }
.event-section-link { min-height:38px; padding:0 4px; border:0; background:none; color:var(--event-red); font-size:13px; font-weight:700; }
@media (min-width:650px) {
  .event-artist-grid { grid-template-columns:repeat(4,minmax(0,1fr)); gap:16px; }
  .event-artist-card { --artist-avatar-size:clamp(40px,5.5vw,76px); min-height:84px; gap:12px; padding:8px 10px 8px 0; border-bottom:0; }
  .event-artist-card:not(:nth-child(4n)) { border-inline-end:1px solid var(--event-line); }
}
@media (min-width:980px) { .event-artist-copy strong { font-size:15px; } }
</style>
