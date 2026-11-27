<script setup lang="ts">
import { locale, t } from '../../shared/i18n'
import type { MusicEvent } from './event'

defineProps<{ event: MusicEvent }>()
</script>

<template>
  <RouterLink class="music-event-banner" :to="event.path">
    <img :src="event.artwork" :style="{ objectPosition: event.artworkPosition }" alt="" width="1500" height="1000" decoding="async">
    <span class="music-event-banner-copy">
      <span class="music-event-banner-date">{{ event.copy[locale].name }} <span aria-hidden="true">·</span> {{ event.copy[locale].date }}</span>
      <strong lang="en">{{ event.title }}</strong>
      <span class="music-event-banner-action">{{ t('进入峰会专区') }} <span aria-hidden="true">→</span></span>
    </span>
  </RouterLink>
</template>

<style scoped>
.music-event-banner { position:relative; isolation:isolate; display:flex; align-items:flex-end; overflow:hidden; min-height:130px; padding:16px; border-radius:14px; color:#fff9ef; background:#131d35; text-decoration:none; text-align:left; }
.music-event-banner img, .music-event-banner::before { position:absolute; inset:0; width:100%; height:100%; }
.music-event-banner img { z-index:-2; object-fit:cover; }
.music-event-banner::before { z-index:-1; background:linear-gradient(90deg,#0d162eee,#0f193397 56%,#0f193324); content:''; }
.music-event-banner-copy { display:grid; gap:6px; }
.music-event-banner-date { color:#ffe0b1; font-size:11px; line-height:1.35; font-weight:650; }
.music-event-banner-date span { padding-inline:2px; }
.music-event-banner strong { max-width:16ch; font-size:clamp(23px,5vw,34px); line-height:1; letter-spacing:-.05em; }
.music-event-banner-action { font-size:12px; font-weight:700; }
.music-event-banner:hover .music-event-banner-action { text-decoration:underline; text-underline-offset:3px; }
.music-event-banner:focus-visible { outline:2px solid #ffd6a4; outline-offset:-5px; }
</style>
