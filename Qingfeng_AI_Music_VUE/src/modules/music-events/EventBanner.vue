<script setup lang="ts">
import { locale, t } from '../../shared/i18n'
import type { MusicEvent } from './event'

defineProps<{ event: MusicEvent; variant?: 'home' }>()
</script>

<template>
  <RouterLink class="music-event-banner" :class="{ 'music-event-banner--home': variant === 'home' }" :to="event.path">
    <img :src="event.artwork" :style="{ objectPosition: event.artworkPosition }" alt="" width="1500" height="1000" decoding="async">
    <span class="music-event-banner-copy">
      <template v-if="variant === 'home'">
        <span class="music-event-banner-kicker" lang="en">Special event</span>
        <strong lang="en">{{ event.heroTitle.join(' ') }}</strong>
        <span class="music-event-banner-tagline" lang="en">Everyone Can Be a Creator.</span>
        <span class="music-event-banner-note" lang="en">Your Story. Your Song. Made in New York.</span>
      </template>
      <template v-else>
        <span class="music-event-banner-date">{{ event.copy[locale].name }} <span aria-hidden="true">·</span> {{ event.copy[locale].date }}</span>
        <strong lang="en">{{ event.title }}</strong>
      </template>
      <span class="music-event-banner-action">{{ t(variant === 'home' ? '立即进入纽约专区' : '进入峰会专区') }} <span aria-hidden="true">→</span></span>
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

.music-event-banner--home {
  align-items:center;
  min-height:115px;
  padding:8px max(28%, 82px) 8px 16px;
  border:1px solid #efd3c7;
  color:#33241f;
  background:#fff0e9;
}
.music-event-banner--home::before { content:none; }
.music-event-banner--home img {
  inset-inline-start:auto;
  width:34%;
  filter:sepia(.62) saturate(1.1);
  -webkit-mask-image:linear-gradient(90deg,transparent, #000 44%);
  mask-image:linear-gradient(90deg,transparent, #000 44%);
}
.music-event-banner--home .music-event-banner-copy { gap:3px; }
.music-event-banner-kicker { color:#785045; font-size:10px; font-weight:700; line-height:1.2; letter-spacing:.045em; text-transform:uppercase; }
.music-event-banner--home strong { max-width:none; font-size:clamp(20px, 2vw, 25px); line-height:1.12; letter-spacing:-.04em; }
.music-event-banner-tagline { font-size:14px; line-height:1.25; font-weight:600; }
.music-event-banner-note { color:#655043; font-size:11px; line-height:1.25; }
.music-event-banner--home .music-event-banner-action { color:#ac3827; line-height:1.25; }
.music-event-banner--home:hover { border-color:#e7ad99; }
.music-event-banner--home:focus-visible { outline-color:var(--accent-text); }
</style>
