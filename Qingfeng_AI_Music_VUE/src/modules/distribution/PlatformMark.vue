<script setup lang="ts">
import { computed } from 'vue'
import { platformInfo } from './platforms'

const props = defineProps<{ id: string }>()
const mark = computed(() => platformInfo[props.id] ?? { glyph: '♪', background: '#f3eeee', color: '#453a3c' })
</script>

<template>
  <span class="distribution-platform-mark" :data-platform="id" aria-hidden="true"
    :style="{ backgroundColor: mark.background, color: mark.color }">
    <img v-if="mark.logo" :src="mark.logo" alt="" width="48" height="48" decoding="async">
    <template v-else>{{ mark.glyph }}</template>
  </span>
</template>
