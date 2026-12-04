<script setup lang="ts">
import PlaybackIcon from '../ui/PlaybackIcon.vue'
import PlaybackModeButton from './PlaybackModeButton.vue'
import { t, localizedCover } from '../i18n/index'
import { usePlayer } from './store'
import { usePlaybackLyrics } from './current-lyrics'
import { nextTick, ref, watch, onBeforeUnmount } from 'vue'
defineProps<{ showSubtitle?: boolean }>()
const player = usePlayer()
const { line, fullLyrics, transcribed, canRefresh, retryRead } = usePlaybackLyrics(() => player.current)
const lyricsOpen = ref(false)
const lyricsButton = ref<HTMLButtonElement>()
const lyricsBody = ref<HTMLElement>()
watch([() => player.current?.audio, fullLyrics], () => {
  if (!fullLyrics.value) lyricsOpen.value = false
  if (lyricsBody.value) lyricsBody.value.scrollTop = 0
}, { flush: 'post' })
function closeLyrics() {
  lyricsOpen.value = false
  lyricsButton.value?.focus()
}
async function toggleLyrics() {
  if (lyricsOpen.value) { closeLyrics(); return }
  lyricsOpen.value = true
  await nextTick()
  lyricsBody.value?.focus({ preventScroll: true })
}

const element=ref<HTMLElement>()
let observer:ResizeObserver|undefined
watch(element,value=>{
  observer?.disconnect()
  const resize=()=>document.documentElement.style.setProperty('--player-clearance',value?`${Math.ceil(value.getBoundingClientRect().height)+24}px`:'0px')
  resize()
  if(value&&typeof ResizeObserver!=='undefined'){observer=new ResizeObserver(resize);observer.observe(value)}
},{flush:'post'})
onBeforeUnmount(()=>{observer?.disconnect();document.documentElement.style.removeProperty('--player-clearance')})
const label = (value: number) => `${Math.floor((value || 0) / 60).toString().padStart(2, '0')}:${Math.floor((value || 0) % 60).toString().padStart(2, '0')}`
function status(){
  if(player.error)return t(player.error)
  if(player.continueFullSong)return t('点击继续听完整版')
  if(player.guestPreview)return t('试听前 30 秒，登录听完整版')
  if(player.starting)return t('正在连接音频，马上开始…')
  if(player.buffering)return t('正在缓冲…')
  return line.value.literal ? line.value.text : t(line.value.text)
}
</script>
<template>
  <aside ref="element" v-if="player.current" class="q-player" :aria-label="t('试听播放器')">
    <img :src="localizedCover(player.current.cover)" :alt="t('歌曲封面')">
    <div class="q-player-info"><strong>{{ player.current.titleKey ? t(player.current.titleKey) : player.current.title }}</strong><span v-if="showSubtitle && player.current.publication">{{ player.current.publication.stageName }}</span></div>
    <div v-if="fullLyrics" class="q-player-lyric q-player-lyric-summary">
      <span :title="status()">{{ status() }}</span>
      <button ref="lyricsButton" type="button" :aria-expanded="lyricsOpen"
        :aria-controls="lyricsOpen ? 'q-player-lyrics' : undefined" @click="toggleLyrics">
        {{ t(transcribed ? '自动识别歌词' : '歌词全文') }}
      </button>
      <button v-if="canRefresh" type="button" @click="retryRead">{{ t('刷新歌词') }}</button>
    </div>
    <div v-else-if="canRefresh && !player.error" class="q-player-lyric q-player-lyric-summary">
      <span>{{ status() }}</span><button type="button" @click="retryRead">{{ t('刷新歌词') }}</button>
    </div>
    <span v-else class="q-player-lyric" :title="status()">{{ status() }}</span>
    <section v-if="fullLyrics && lyricsOpen" id="q-player-lyrics" class="q-player-lyrics-sheet"
      aria-labelledby="q-player-lyrics-title" @keydown.esc.stop="closeLyrics">
      <header>
        <h2 id="q-player-lyrics-title">{{ player.current.titleKey ? t(player.current.titleKey) : player.current.title }}</h2>
        <button type="button" :aria-label="t('关闭')" @click="closeLyrics">×</button>
      </header>
      <div ref="lyricsBody" class="q-player-lyrics-body" tabindex="0">{{ fullLyrics }}</div>
    </section>
    <button class="q-player-toggle" :aria-label="(player.playing || player.starting) ? t('暂停') : t('播放')" @click="player.toggle(player.current)"><PlaybackIcon :playing="player.playing||player.starting"/></button>
    <div class="q-player-navigation">
      <button v-if="player.hasQueue" type="button" class="q-player-step" :aria-label="t('上一首')" @click="player.next(-1)">‹</button>
      <button v-if="player.hasQueue" type="button" class="q-player-step" :aria-label="t('下一首')" @click="player.next()">›</button>
      <PlaybackModeButton />
    </div>
    <button v-if="player.error" class="q-player-retry" @click="player.toggle(player.current)">{{ t('重试') }}</button>
    <span>{{ label(player.time) }}</span>
    <input class="q-player-progress" type="range" min="0" :max="player.guestPreview ? Math.min(30, player.duration || 30) : player.duration || 1" :disabled="!player.duration" step="0.1" :value="player.time" :aria-label="t('播放进度')" @input="player.seek(Number(($event.target as HTMLInputElement).value))">
    <span>{{ label(player.duration) }}</span>
    <div class="q-player-volume"><button type="button" class="q-player-mute" :aria-label="t(player.muted||player.volume===0?'取消静音':'静音')" :aria-pressed="player.muted||player.volume===0" @click="player.toggleMute"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M11 4 5 9H2v6h3l6 5V4Z"/><path v-if="!player.muted&&player.volume>0" d="M15 8a6 6 0 0 1 0 8m3-11a10 10 0 0 1 0 14"/><path v-else d="m16 9 6 6m0-6-6 6"/></svg></button><input type="range" min="0" max="1" step="0.01" :value="player.muted?0:player.volume" :aria-label="t('音量')" :aria-valuetext="`${Math.round((player.muted?0:player.volume)*100)}%`" @input="player.setVolume(Number(($event.target as HTMLInputElement).value))"></div>
    <button class="q-player-close" :aria-label="t('关闭播放器')" @click="player.close">×</button></aside>
</template>
