<script setup lang="ts">
import { t } from '../../shared/i18n'
import LanguageSwitcher from '../../shared/i18n/LanguageSwitcher.vue'
import BrandLogo from '../../shared/ui/BrandLogo.vue'
import EventArtists from './EventArtists.vue'
</script>

<template>
  <div class="summit-artists-page">
    <header class="summit-artists-header">
      <RouterLink to="/newyork" :aria-label="t('纽约 AI 峰会')"><BrandLogo compact /></RouterLink>
      <LanguageSwitcher />
    </header>
    <main class="summit-artists-main">
      <RouterLink class="summit-artists-back" to="/newyork#event-artists">← {{ t('返回峰会广场') }}</RouterLink>
      <EventArtists full />
    </main>
  </div>
</template>

<style scoped>
.summit-artists-page { max-width:1280px; margin-inline:auto; padding-bottom:48px; color:#171923; }
.summit-artists-header { display:flex; align-items:center; justify-content:space-between; gap:16px; min-height:72px; padding:12px 20px; border-bottom:1px solid #ece7e6; }
.summit-artists-main { padding:26px 20px; }
.summit-artists-back { display:inline-flex; align-items:center; min-height:44px; margin-bottom:14px; color:#c91f27; font-size:14px; text-decoration:none; }
@media (min-width:980px) { .summit-artists-header { padding-inline:50px; } .summit-artists-main { padding-inline:50px; } }
</style>
