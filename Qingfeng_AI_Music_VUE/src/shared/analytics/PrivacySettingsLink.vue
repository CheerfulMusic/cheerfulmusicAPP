<script setup lang="ts">
import { locale } from '../i18n'
import { useAnalyticsConsent } from './useAnalyticsConsent'
const { manage, settingsOpen, privacyIssue } = useAnalyticsConsent()
</script>

<template>
  <span class="privacy-settings-entry">
    <button type="button" class="privacy-settings-link" aria-controls="privacy-consent-card" :aria-expanded="settingsOpen" @click="manage">
      {{ locale === 'en' ? 'Privacy settings' : '隐私设置' }}
    </button>
    <small v-if="privacyIssue" class="privacy-settings-status" role="status">{{ privacyIssue === 'diagnostics-unavailable'
      ? (locale === 'en' ? 'Diagnostics unavailable (off)' : '诊断暂不可用（未开启）')
      : (locale === 'en' ? 'Diagnostics off; cleanup unconfirmed' : '诊断已关闭，清理待确认') }}</small>
  </span>
</template>

<style scoped>
.privacy-settings-entry { display:inline-flex; flex-wrap:wrap; align-items:baseline; gap:4px 8px; }
.privacy-settings-status { color:#a72e20; font-size:11px; line-height:1.5; }
.privacy-settings-link { border:0; padding:0; background:transparent; color:inherit; font:inherit; text-align:left; cursor:pointer; text-decoration:underline; text-underline-offset:3px; }
.privacy-settings-link:focus-visible { outline:2px solid #bd3825; outline-offset:4px; border-radius:2px; }
</style>
