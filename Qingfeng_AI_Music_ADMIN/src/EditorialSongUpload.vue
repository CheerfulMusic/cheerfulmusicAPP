<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RequestError, UploadUnconfirmedError } from './client'
import type { OperationsClient, SongUploadProgress, Track } from './model'

const props = defineProps<{
  upload: NonNullable<OperationsClient['uploadSong']>
  submitLabel?: string
}>()
const emit = defineEmits<{ uploaded: [track: Track]; busy: [busy: boolean]; expired: [] }>()
const maxAudioMb = 80
const file = ref<File>()
const title = ref('')
const artist = ref('')
const lyrics = ref('')
const uploading = ref(false)
const error = ref('')
const progress = ref<SongUploadProgress>('sending')
const unconfirmed = ref(false)
const uploadStatus = computed(() => progress.value === 'confirming' ? '正在确认歌曲是否入库…'
  : progress.value === 'processing' ? '文件已发出，正在等待服务器处理…' : '正在传输歌曲文件…')
let requestId: string | undefined
let lyricsRead = 0

watch([file, title, artist, lyrics], () => {
  requestId = undefined
  if (unconfirmed.value) error.value = ''
  unconfirmed.value = false
})

function selectAudio(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  if (!title.value.trim() && file.value) title.value = file.value.name.replace(/\.[^.]+$/, '').slice(0, 120)
}

async function readLyrics(event: Event) {
  const input = event.target as HTMLInputElement
  const document = input.files?.[0]
  input.value = ''
  if (!document) return
  const read = ++lyricsRead
  error.value = ''
  try {
    if (document.size > 40_004) throw new Error()
    const text = new TextDecoder('utf-8', { fatal: true }).decode(await document.arrayBuffer())
    if (text.length > 10000 || text.includes('\0')) throw new Error()
    if (read === lyricsRead && !uploading.value) lyrics.value = text
  } catch {
    if (read === lyricsRead) error.value = '请选择 UTF-8 编码的 TXT 或 LRC 文件，最多 10000 字。'
  }
}

async function submit() {
  const audio = file.value
  if (!audio || uploading.value) return
  if (!/\.(mp3|mp4|wav)$/i.test(audio.name) || audio.size === 0 || audio.size > maxAudioMb * 1024 * 1024) {
    error.value = `请选择 ${maxAudioMb} MB 以内的 MP3、MP4 或 WAV 文件。`
    return
  }
  if (!title.value.trim() || !artist.value.trim()) {
    error.value = '请填写歌名和艺人名称。'
    return
  }
  uploading.value = true
  progress.value = unconfirmed.value ? 'confirming' : 'sending'
  emit('busy', true)
  error.value = ''
  requestId ??= crypto.randomUUID()
  try {
    emit('uploaded', await props.upload({ uploadId: requestId, file: audio, title: title.value.trim(),
      artist: artist.value.trim(), lyrics: lyrics.value }, state => { progress.value = state }, unconfirmed.value))
    unconfirmed.value = false
  } catch (cause) {
    if (cause instanceof UploadUnconfirmedError) unconfirmed.value = true
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '上传失败，请重试。'
  } finally {
    uploading.value = false
    emit('busy', false)
  }
}
</script>

<template>
  <form class="track-upload" @submit.prevent="submit">
    <div class="track-upload-meta">
      <label class="field">歌名<input v-model="title" maxlength="120" required :disabled="uploading"></label>
      <label class="field">艺人<input v-model="artist" maxlength="120" required :disabled="uploading"></label>
    </div>
    <label class="field">歌曲文件
      <input type="file" accept=".mp3,.mp4,.wav" required :disabled="uploading" @change="selectAudio">
      <small class="quiet">支持 MP3、MP4、WAV，最大 {{ maxAudioMb }} MB。MP4 会提取音轨。</small>
    </label>
    <label class="field">歌词（选填）
      <textarea v-model="lyrics" rows="5" maxlength="10000" :disabled="uploading"
        placeholder="粘贴纯文本或带时间戳的歌词" @input="lyricsRead++" />
    </label>
    <label class="field">导入歌词文件<input type="file" accept=".txt,.lrc" :disabled="uploading" @change="readLyrics"></label>
    <div v-if="uploading" class="field">
      <span role="status">{{ uploadStatus }}</span>
      <progress v-if="typeof progress === 'number'" :value="progress" max="100" aria-label="文件传输进度" />
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button type="submit" class="button primary" :disabled="uploading || !file">{{
      uploading ? '处理中…' : unconfirmed ? '确认并重试' : submitLabel ?? '上传并加入'
    }}</button>
  </form>
</template>
