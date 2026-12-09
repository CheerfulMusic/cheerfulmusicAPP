<script setup lang="ts">
import { RouterLink } from 'vue-router'
import { t } from '../../shared/i18n'
import type { MusicEvent } from './event'

defineProps<{ event: MusicEvent; variant?: 'home'; href?: string | null }>()
</script>

<template>
  <component :is="href === undefined ? RouterLink : href === null ? 'div' : 'a'"
    class="music-event-banner" :class="{ 'music-event-banner--home': variant === 'home' }"
    v-bind="href === undefined ? { to: event.path } : href === null ? {} : { href }">
    <img :src="event.artwork" :style="{ objectPosition: event.artworkPosition }" alt="" width="1500" height="1000" decoding="async">
    <span class="music-event-banner-copy">
      <span class="music-event-banner-kicker" lang="en">Special event</span>
      <strong lang="en">{{ event.heroTitle.join(' ') }}</strong>
      <span v-if="variant !== 'home'" class="music-event-banner-tagline" lang="en">Everyone Can Be a Creator.</span>
      <span class="music-event-banner-note" lang="en">Your Story. Your Song. Made in New York.</span>
      <span v-if="href !== null" class="music-event-banner-action">{{ t('立即进入纽约专区') }} <span aria-hidden="true">→</span></span>
    </span>
  </component>
</template>

<style scoped>
.music-event-banner { position:relative; isolation:isolate; display:flex; align-items:flex-end; overflow:hidden; min-height:130px; padding:16px; border-radius:14px; color:#fff9ef; background:#131d35; text-decoration:none; text-align:left; }
.music-event-banner img, .music-event-banner::before { position:absolute; inset:0; width:100%; height:100%; }
.music-event-banner img { z-index:-2; object-fit:cover; }
.music-event-banner::before { z-index:-1; background:linear-gradient(90deg,#0d162eee,#0f193397 56%,#0f193324); content:''; }
.music-event-banner-copy { display:grid; gap:6px; }
.music-event-banner-kicker { color:#ffe0b1; font-size:11px; font-weight:700; line-height:1.2; letter-spacing:.045em; text-transform:uppercase; }
.music-event-banner strong { font-size:clamp(24px,4vw,48px); line-height:1.08; letter-spacing:-.04em; }
.music-event-banner-tagline { font-size:clamp(14px,1.6vw,20px); line-height:1.25; font-weight:600; }
.music-event-banner-note { font-size:clamp(11px,1.2vw,14px); line-height:1.25; }
.music-event-banner-action { font-size:12px; font-weight:700; line-height:1.25; }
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
.music-event-banner--home .music-event-banner-kicker { color:#785045; font-size:10px; }
.music-event-banner--home strong { font-size:clamp(20px, 2vw, 25px); line-height:1.12; }
.music-event-banner--home .music-event-banner-note { color:#655043; font-size:11px; }
.music-event-banner--home .music-event-banner-action {
  display:inline-flex;
  align-items:center;
  justify-self:start;
  gap:8px;
  min-height:44px;
  margin-top:6px;
  padding:8px 16px;
  border:1px solid #efcbbd;
  border-radius:999px;
  background:#fff;
  color:#a33424;
  font-size:clamp(14px, 1.25vw, 16px);
  box-shadow:0 2px 6px #66311c12;
}
.music-event-banner--home:hover .music-event-banner-action { border-color:#dc9a86; text-decoration:none; }
.music-event-banner--home:hover { border-color:#e7ad99; }
.music-event-banner--home:focus-visible { outline-color:var(--accent-text); }
</style>
