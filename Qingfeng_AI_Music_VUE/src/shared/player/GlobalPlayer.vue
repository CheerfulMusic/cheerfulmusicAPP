<script setup lang="ts">
import PlaybackIcon from '../ui/PlaybackIcon.vue'
import NavIcon from '../ui/NavIcon.vue'
import PlaybackModeButton from './PlaybackModeButton.vue'
import PlayerLyrics from './PlayerLyrics.vue'
import { t, localizedCover } from '../i18n/index'
import { usePlayer } from './store'
import { useSeekProgress } from './seek-progress'
import { usePlaybackLyrics } from './current-lyrics'
import { guestPreviewSeconds } from './listening-access'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
defineProps<{ showSubtitle?: boolean }>()
const player = usePlayer()
const { line, fullLyrics, timedLines, transcribed, canRefresh, retryRead } = usePlaybackLyrics(() => player.current)
const screen = window.matchMedia?.('(max-width: 700px)')
const mobile = ref(screen?.matches ?? false)
const mobileSheet = ref<HTMLDialogElement>()
const volumeOpen = ref(false)
const trackTitle = computed(() => player.current?.titleKey ? t(player.current.titleKey) : player.current?.title ?? '')
const seekLimit = computed(() => player.guestPreview
  ? Math.min(guestPreviewSeconds, player.duration || guestPreviewSeconds)
  : player.duration || 1)
const { draft: seekDraft, time: seekTime, commit: commitSeek, cancel: cancelSeek,
  blur: blurSeek, pointerDown: startSeek, pointerUp: endSeek } = useSeekProgress(() => player.time)
const progress = computed(() => player.duration ? Math.max(0, Math.min(100, seekTime.value / seekLimit.value * 100)) + '%' : '0%')
const lyricsOpen = ref(false)
const lyricsButton = ref<HTMLButtonElement>()
const lyricsBody = ref<InstanceType<typeof PlayerLyrics>>()
watch([() => player.current?.audio, fullLyrics], () => {
  if (!fullLyrics.value) lyricsOpen.value = false
}, { flush: 'post' })
function closeLyrics() {
  lyricsOpen.value = false
  lyricsButton.value?.focus()
}
async function toggleLyrics() {
  if (lyricsOpen.value) { closeLyrics(); return }
  lyricsOpen.value = true
  await nextTick()
  lyricsBody.value?.focus()
}

function resetMobileSheet() {
  cancelSeek()
  lyricsOpen.value = false
  volumeOpen.value = false
}
function closeMobileSheet() {
  if (mobileSheet.value?.open) mobileSheet.value.close()
  resetMobileSheet()
}
function resizeLayout(event: MediaQueryListEvent) {
  closeMobileSheet()
  mobile.value = event.matches
}
function dismissMobileBackdrop(event: MouseEvent) {
  const sheet = mobileSheet.value
  if (event.target !== sheet || !sheet) return
  const bounds = sheet.getBoundingClientRect()
  if (event.clientY < bounds.top || event.clientX < bounds.left || event.clientX > bounds.right) closeMobileSheet()
}
function closeMobilePlayer() {
  closeMobileSheet()
  player.close()
}
watch(() => player.previewPrompt, open => { if (open) closeMobileSheet() }, { flush: 'sync' })
watch(() => player.current, track => { if (!track) closeMobileSheet() }, { flush: 'sync' })
onMounted(() => screen?.addEventListener('change', resizeLayout))

const element=ref<HTMLElement>()
let observer:ResizeObserver|undefined
watch(element,value=>{
  observer?.disconnect()
  const resize=()=>document.documentElement.style.setProperty('--player-clearance',
    value ? `${Math.ceil(value.getBoundingClientRect().height) + (mobile.value ? 0 : 24)}px` : '0px')
  resize()
  if(value&&typeof ResizeObserver!=='undefined'){observer=new ResizeObserver(resize);observer.observe(value)}
},{flush:'post'})
onBeforeUnmount(()=>{
  screen?.removeEventListener('change', resizeLayout)
  closeMobileSheet()
  observer?.disconnect()
  document.documentElement.style.removeProperty('--player-clearance')
})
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
  <aside ref="element" v-if="player.current && !mobile" class="q-player" :aria-label="t('试听播放器')">
    <img :src="localizedCover(player.current.cover)" :alt="t('歌曲封面')">
    <div class="q-player-info"><strong>{{ trackTitle }}</strong><span v-if="showSubtitle && player.current.publication">{{ player.current.publication.stageName }}</span></div>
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
        <h2 id="q-player-lyrics-title">{{ trackTitle }}</h2>
        <button type="button" :aria-label="t('关闭')" @click="closeLyrics">×</button>
      </header>
      <PlayerLyrics ref="lyricsBody" :key="player.current.audio" :lines="timedLines" :text="fullLyrics"/>
    </section>
    <button class="q-player-toggle" :aria-label="(player.playing || player.starting) ? t('暂停') : t('播放')" @click="player.toggle(player.current)"><PlaybackIcon :playing="player.playing||player.starting"/></button>
    <div class="q-player-navigation">
      <button v-if="player.hasQueue" type="button" class="q-player-step" :aria-label="t('上一首')" @click="player.next(-1)">‹</button>
      <button v-if="player.hasQueue" type="button" class="q-player-step" :aria-label="t('下一首')" @click="player.next()">›</button>
      <PlaybackModeButton />
    </div>
    <button v-if="player.error" class="q-player-retry" @click="player.toggle(player.current)">{{ t('重试') }}</button>
    <span>{{ label(seekTime) }}</span>
    <input class="q-player-progress" type="range" min="0" :max="seekLimit" :disabled="!player.duration" step="0.1" :value="seekTime" :aria-label="t('播放进度')" @input="seekDraft = Number(($event.target as HTMLInputElement).value)"
      @change="commitSeek" @pointerdown="startSeek" @pointerup="endSeek" @pointercancel="cancelSeek" @blur="blurSeek">
    <span>{{ label(player.duration) }}</span>
    <div class="q-player-volume"><button type="button" class="q-player-mute" :aria-label="t(player.muted||player.volume===0?'取消静音':'静音')" :aria-pressed="player.muted||player.volume===0" @click="player.toggleMute"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M11 4 5 9H2v6h3l6 5V4Z"/><path v-if="!player.muted&&player.volume>0" d="M15 8a6 6 0 0 1 0 8m3-11a10 10 0 0 1 0 14"/><path v-else d="m16 9 6 6m0-6-6 6"/></svg></button><input type="range" min="0" max="1" step="0.01" :value="player.muted?0:player.volume" :aria-label="t('音量')" :aria-valuetext="`${Math.round((player.muted?0:player.volume)*100)}%`" @input="player.setVolume(Number(($event.target as HTMLInputElement).value))"></div>
    <button class="q-player-close" :aria-label="t('关闭播放器')" @click="player.close">×</button></aside>
  <aside v-else-if="player.current" ref="element" class="q-mobile-player" :aria-label="t('试听播放器')" :style="{ '--q-progress': progress }">
    <button class="q-mobile-entry" type="button" aria-haspopup="dialog" :aria-label="t('展开播放器：{title}', { title: trackTitle })"
      @click="mobileSheet?.showModal()">
      <img :src="localizedCover(player.current.cover)" alt="">
      <span class="q-mobile-description">
        <strong>{{ trackTitle }}</strong>
        <span v-if="player.error || player.continueFullSong" class="q-mobile-status">{{ status() }}</span>
        <span v-else-if="player.current.publication?.stageName">{{ player.current.publication.stageName }}</span>
      </span>
      <NavIcon class="q-mobile-expand" name="chevron-right"/>
    </button>
    <button type="button" class="q-mobile-control q-mobile-toggle" :aria-label="t(player.playing || player.starting ? '暂停' : '播放')" @click="player.toggle(player.current)">
      <span><PlaybackIcon :playing="player.playing || player.starting"/></span>
    </button>
    <button v-if="player.hasQueue" type="button" class="q-mobile-control" :aria-label="t('下一首')" @click="player.next()"><NavIcon name="next"/></button>

    <dialog ref="mobileSheet" class="q-mobile-sheet" :class="{ 'q-mobile-lyrics-open': lyricsOpen }" aria-labelledby="q-mobile-sheet-title"
      @cancel.prevent="closeMobileSheet" @close="resetMobileSheet" @click="dismissMobileBackdrop">
      <header class="q-mobile-sheet-header">
        <h2 id="q-mobile-sheet-title">{{ t('正在播放') }}</h2>
        <button type="button" class="q-mobile-control q-mobile-collapse" :aria-label="t('收起播放器')" @click="closeMobileSheet"><NavIcon name="chevron-right"/></button>
      </header>
      <div class="q-mobile-release">
        <img :src="localizedCover(player.current.cover)" alt="">
        <h3>{{ trackTitle }}</h3>
        <p v-if="player.current.publication?.stageName">{{ player.current.publication.stageName }}</p>
      </div>
      <div class="q-mobile-seek">
        <input class="q-mobile-range q-mobile-progress" type="range" min="0" :max="seekLimit" step="0.1" :value="seekTime"
          :disabled="!player.duration" :aria-label="t('播放进度')" :aria-valuetext="`${label(seekTime)} / ${label(player.duration || seekLimit)}`"
          @input="seekDraft = Number(($event.target as HTMLInputElement).value)"
          @change="commitSeek" @pointerdown="startSeek" @pointerup="endSeek" @pointercancel="cancelSeek" @blur="blurSeek">
        <div class="q-mobile-times"><span>{{ label(seekTime) }}</span><span>{{ label(player.duration || (player.guestPreview ? seekLimit : 0)) }}</span></div>
      </div>
      <div class="q-mobile-transport">
        <button v-if="player.hasQueue" type="button" class="q-mobile-control" :aria-label="t('上一首')" @click="player.next(-1)"><NavIcon name="previous"/></button>
        <button type="button" class="q-mobile-control q-mobile-main-play" :aria-label="t(player.playing || player.starting ? '暂停' : '播放')"
          @click="player.toggle(player.current)"><PlaybackIcon :playing="player.playing || player.starting"/></button>
        <button v-if="player.hasQueue" type="button" class="q-mobile-control" :aria-label="t('下一首')" @click="player.next()"><NavIcon name="next"/></button>
      </div>
      <div v-if="status() || canRefresh" class="q-mobile-lyric-summary">
        <p v-if="status()" :role="player.error || player.guestPreview || player.starting || player.buffering ? 'status' : undefined">{{ status() }}</p>
        <button v-if="player.error" type="button" @click="player.toggle(player.current)">{{ t('重试') }}</button>
        <button v-else-if="canRefresh" type="button" @click="retryRead">{{ t('刷新歌词') }}</button>
      </div>
      <div class="q-mobile-options">
        <PlaybackModeButton show-label/>
        <button ref="lyricsButton" type="button" :disabled="!fullLyrics" :aria-expanded="lyricsOpen"
          :aria-controls="lyricsOpen ? 'q-mobile-lyrics' : undefined" :title="transcribed ? t('自动识别歌词') : t('歌词全文')" @click="toggleLyrics"><NavIcon name="guide"/>{{ t('歌词') }}</button>
        <button type="button" :aria-expanded="volumeOpen" aria-controls="q-mobile-volume" @click="volumeOpen = !volumeOpen">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M11 4 5 9H2v6h3l6 5V4Zm4 4a6 6 0 0 1 0 8m3-11a10 10 0 0 1 0 14"/></svg>{{ t('音量') }}
        </button>
        <button type="button" @click="closeMobilePlayer"><NavIcon name="close"/>{{ t('关闭播放器') }}</button>
      </div>
      <section v-if="lyricsOpen && fullLyrics" id="q-mobile-lyrics" :aria-label="t('歌词')">
        <PlayerLyrics ref="lyricsBody" :key="player.current.audio" :lines="timedLines" :text="fullLyrics"/>
      </section>
      <div v-show="volumeOpen" id="q-mobile-volume" class="q-mobile-volume">
        <button type="button" :aria-pressed="player.muted || player.volume === 0" @click="player.toggleMute">{{ t(player.muted || player.volume === 0 ? '取消静音' : '静音') }}</button>
        <input class="q-mobile-range" type="range" min="0" max="1" step="0.01" :value="player.muted ? 0 : player.volume" :aria-label="t('音量')"
          :aria-valuetext="`${Math.round((player.muted ? 0 : player.volume) * 100)}%`" @input="player.setVolume(Number(($event.target as HTMLInputElement).value))">
      </div>
    </dialog>
  </aside>
</template>

<style scoped src="./mobile-player.css"></style>
