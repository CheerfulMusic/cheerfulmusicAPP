<script setup lang="ts">
import { computed } from 'vue'
import { platformMark } from './api'

const props = defineProps<{ id: string }>()
const mark = computed(() => platformMark(props.id))
</script>

<template>
  <span class="distribution-platform-mark" aria-hidden="true" :style="{ backgroundColor: mark.background, color: mark.color }">{{ mark.glyph }}</span>
</template>
