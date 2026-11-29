<script setup lang="ts">
import { t, locale } from '../../../shared/i18n'
import { homeSeo } from '../../../shared/i18n/home-seo'
import HomeBrandScene from './HomeBrandScene.vue'
import EventBanner from '../../music-events/EventBanner.vue'
import { newYorkSummit } from '../../music-events/event'
import { platform } from '../../../platform'
defineProps<{ brand: string }>()
</script>

<template>
  <section class="p-hero p-width home-creator-hero" aria-labelledby="home-hero-title">
    <div class="p-intro">
      <h1 id="home-hero-title" class="bilingual-headline" :class="{ 'chinese-creator-headline': locale !== 'en' }">
        <template v-if="locale !== 'en'">
          <span class="creator-main-title" lang="zh-CN"><img class="creator-title-art" src="/brand/headline-own-song-regular.svg" alt="" aria-hidden="true"><span class="creator-title-text">{{ homeSeo['zh-CN'].heading }}</span></span>
          <span class="creator-tagline" lang="en">{{ homeSeo.en.tagline }}</span>
        </template>
        <template v-else>
          <span class="creator-tagline english-creator-brand" lang="en">{{ homeSeo.en.searchName }}</span>
          <span lang="en">{{ homeSeo.en.tagline }}</span>
        </template>
      </h1>
      <p class="p-intro-description bilingual-description">
        <span v-if="locale !== 'en'" lang="zh-CN">用{{ brand }}把你的想法写成歌，无需音乐基础。</span>
        <span v-else lang="en">{{ homeSeo.en.searchDescription }}</span>
        <span v-if="locale !== 'en'" class="description-translation" lang="en"><span>Create your own song in just a few clicks.</span> <span>No music skills needed</span></span>
      </p>
      <div class="p-hero-actions">
        <RouterLink class="p-button" to="/create">{{ t('立即生成我的歌') }} <span aria-hidden="true">↗</span></RouterLink>
      </div>
      <p class="p-reassurance">{{ t('写下灵感 选择风格 创作出属于你的音乐') }}</p>
      <EventBanner v-if="platform.kind === 'web'" class="home-event-banner" :event="newYorkSummit" variant="home" />
    </div>
    <HomeBrandScene/>
    <ul class="hero-capabilities">
      <li><span class="capability-icon"><svg viewBox="0 0 32 32" aria-hidden="true"><path d="m15 2-11 14h8l-1 12 12-16h-8z"/></svg></span><span>{{ t('写下灵感') }}</span></li>
      <li><span class="capability-icon"><svg viewBox="0 0 32 32" aria-hidden="true"><path d="M10 23V6l16-4v17M10 10l16-4"/><ellipse cx="6" cy="23" rx="4" ry="3"/><ellipse cx="22" cy="19" rx="4" ry="3"/></svg></span><span>{{ t('选择风格') }}</span></li>
      <li><span class="capability-icon"><svg viewBox="0 0 32 32" aria-hidden="true"><path d="m5 23 2-7L21 2l7 7-14 14-9 2zM18 5l7 7M4 29h24"/></svg></span><span>{{ t('歌词可修改') }}</span></li>
      <li><span class="capability-icon"><svg viewBox="0 0 32 32" aria-hidden="true"><path d="M8 15v13h19V15M18 22V2m-6 6 6-6 6 6"/></svg></span><span>{{ t('保存分享') }}</span></li>
    </ul>
  </section>
</template>

<style scoped>
.home-event-banner { margin-top:18px; }
</style>
