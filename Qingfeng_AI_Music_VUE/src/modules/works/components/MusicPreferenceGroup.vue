<script setup lang="ts">
import { computed, ref } from 'vue'
import { visibleGenreOptions } from '../model/music-preferences'
import { locale, t } from '../../../shared/i18n'
import type { MusicGroup } from '../api/music-settings'

const props = defineProps<{ group: MusicGroup; selected?: string[]; disabled: boolean; showAuto?: boolean }>()
const moreGenres = ref(false)
const options = computed(() => props.group.id === 'genre' && props.showAuto && !moreGenres.value
  ? visibleGenreOptions(props.group.options, props.selected)
  : props.group.options)
const emit = defineEmits<{ choose: [group: string, option: string]; reset: [group: string] }>()
const label = (value: { zh: string; en: string }) => locale.value === 'en' ? value.en : value.zh
</script>

<template>
  <fieldset :disabled="disabled">
    <legend>{{ label(group) }} <small v-if="group.max > 1">{{ t('最多 {count} 项', { count: group.max }) }}</small></legend>
    <div class="music-tag-options">
      <button v-if="showAuto" type="button" :aria-pressed="!selected?.length" @click="emit('reset', group.id)">{{ t('自动') }}</button>
      <button v-for="option in options" :key="option.id" type="button"
        :aria-pressed="selected?.includes(option.id) ?? false" @click="emit('choose', group.id, option.id)">
        {{ label(option) }}<span v-if="(group.id === 'instruments' || group.id === 'genre') && selected?.[0] === option.id" class="music-lead">{{ t('主') }}</span>
      </button>
      <button v-if="showAuto && group.id === 'genre'" type="button" :aria-expanded="moreGenres" @click="moreGenres = !moreGenres">{{ t(moreGenres ? '收起' : '更多曲风') }}</button>
    </div>
  </fieldset>
</template>
