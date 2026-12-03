<template>
  <span class="summit-medal" role="img" :aria-label="t('纽约峰会创作勋章')">
    <span class="medal-grooves"><span class="medal-disc">
      <span class="medal-city" aria-hidden="true">NEW YORK</span>
      <img :src="'/brand/header-lockup.svg'" alt="">
      <span class="medal-year" aria-hidden="true">2026</span>
    </span></span>
  </span>
</template>
<script setup lang="ts">
import { t } from '../../shared/i18n'
</script>
<style scoped>
.summit-medal { display:grid; place-items:center; width:100%; aspect-ratio:1; border-radius:50%; background:conic-gradient(from 27deg,#777c83,#f9faf6 10%,#aaaeb0 20%,#eeeae1 29%,#757a80 40%,#f5f4ee 54%,#8c9198 67%,#f8f7ee 77%,#a1a4a8 87%,#7a7d85); box-shadow:0 2px 0 #353337,0 6px 13px #13122045; }
.medal-grooves { display:grid; place-items:center; width:92%; height:92%; border-radius:50%; background:repeating-radial-gradient(circle,transparent 0 2px,#191c2066 2px 3px,#ffffff73 3px 4px),conic-gradient(from 40deg,#9298a0,#f7f6eb,#81858d,#d1d3ce,#f9f6e9,#777b84,#9298a0); }
.medal-disc { width:73%; height:73%; display:flex; flex-direction:column; align-items:center; justify-content:center; gap:7%; border-radius:50%; background:linear-gradient(140deg,#fffdf3,#e6e3d8 53%,#fdfaf0); border:1px solid #40414799; }
.medal-disc img { width:78%; height:auto; }
.medal-city,.medal-year { font:650 10px/1 Arial,sans-serif; letter-spacing:.08em; color:#27272a; }
.medal-year { color:#9f2e22; }
@media(max-width:520px) { .medal-city,.medal-year { display:none; } }
</style>
