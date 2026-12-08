<script setup lang="ts">
import { locale, t } from '../i18n'
defineProps<{ counts: { plays: number; likes: number }; hidePlays?: boolean }>()
const format = (value: number) => new Intl.NumberFormat(locale.value, { notation: 'compact' }).format(value)
</script>

<template>
  <span><template v-if="!hidePlays">{{ t('{count} 次播放', { count: format(counts.plays) }) }} · </template>{{ t('点赞') }} {{ format(counts.likes) }}</span>
</template>
