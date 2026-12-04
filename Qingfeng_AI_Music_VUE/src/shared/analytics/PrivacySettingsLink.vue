<script setup lang="ts">
import { locale } from '../i18n'
import { useAnalyticsConsent } from './useAnalyticsConsent'
const { manage, settingsOpen } = useAnalyticsConsent()
</script>

<template>
  <button type="button" class="privacy-settings-link" aria-controls="privacy-consent-card" :aria-expanded="settingsOpen" @click="manage">
    {{ locale === 'en' ? 'Privacy settings' : '隐私设置' }}
  </button>
</template>

<style scoped>
.privacy-settings-link { border:0; padding:0; background:transparent; color:inherit; font:inherit; text-align:left; cursor:pointer; text-decoration:underline; text-underline-offset:3px; }
.privacy-settings-link:focus-visible { outline:2px solid #bd3825; outline-offset:4px; border-radius:2px; }
</style>
