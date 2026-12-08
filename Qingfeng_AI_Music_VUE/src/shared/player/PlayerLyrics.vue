<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { LyricLine } from '../../modules/works/api/detail'
import { t } from '../i18n'
import { usePlayer } from './store'
import { lyricPosition } from './lyric-timeline'
import { useLyricFollow } from './lyric-follow'

const props = defineProps<{ lines: readonly LyricLine[]; text: string }>()
const player = usePlayer(), viewport = ref<HTMLElement>()
const position = computed(() => lyricPosition(props.lines, player.time))
const { following, center, resume, manualScroll } = useLyricFollow(viewport, () => position.value.anchor, () => !!props.lines.length)
watch(() => player.seekVersion, () => resume(false))
watch(() => player.playing, playing => { if (playing) resume(false) })
function jump(time: number) { player.seek(time); resume(false) }
defineExpose({ focus() { viewport.value?.focus({ preventScroll: true }); void center(false) } })
</script>

<template>
  <div class="q-player-lyrics-view">
    <div ref="viewport" class="q-player-lyrics-body" tabindex="0" :aria-label="t('滚动查看歌词')"
      @wheel.passive="manualScroll" @touchstart.passive="manualScroll" @pointerdown="manualScroll"
      @keydown.page-down="manualScroll" @keydown.page-up="manualScroll" @keydown.down="manualScroll" @keydown.up="manualScroll">
      <ol v-if="lines.length" class="q-player-lyric-lines">
        <li v-for="(row, index) in lines" :key="index" :data-line="index" :class="{ active: position.active === index, past: index < position.anchor }">
          <button type="button" :aria-current="position.active === index ? 'true' : undefined"
            :aria-label="t('从这句开始播放：{line}', { line: row.text })" @click="jump(row.start)">{{ row.text }}</button>
        </li>
      </ol>
      <template v-else>{{ text }}</template>
    </div>
    <div v-if="lines.length" class="q-player-lyric-controls">
      <button v-if="!following" type="button" @click="resume()">{{ t('回到正在唱的歌词') }}</button>
      <span v-else>{{ t('点一句歌词，从这里开始听') }}</span>
    </div>
  </div>
</template>

<style scoped>
.q-player-lyrics-view { min-width: 0; }
.q-player-lyric-lines { display: grid; gap: 8px; list-style: none; margin: 0; padding: min(18dvh, 140px) 0; white-space: normal; }
.q-player-lyric-lines li { color: var(--muted, #616a63); transition: color .2s; }
.q-player-lyric-lines li.active { color: var(--accent-text, #c63b2a); }
.q-player-lyric-lines li > button { display: block; width: 100%; height: auto; min-height: 44px; padding: 8px 6px; border: 0; border-radius: 6px; background: transparent; color: inherit; text-align: center; font: inherit; font-size: 16px; line-height: 1.8; overflow-wrap: anywhere; }
.q-player-lyric-lines li.active > button { font-weight: 700; }
.q-player-lyric-lines li > button:hover { background: var(--accent-soft, #fff0e9); }
.q-player-lyric-controls { display: flex; justify-content: center; align-items: center; min-height: 40px; border-top: 1px solid var(--line, #e9ece8); font-size: 11px; color: var(--muted, #616a63); }
.q-player-lyric-controls > button { width: auto; height: auto; min-height: 40px; padding: 6px 12px; font-size: 12px; color: var(--accent-text, #c63b2a); }
@media (prefers-reduced-motion: reduce) { .q-player-lyric-lines li { transition: none; } }
</style>
