<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { decodeUploadImage, encodeUploadJpeg } from '../../Qingfeng_AI_Music_VUE/src/shared/media/image-upload'
import { RequestError } from './client'
import type { OperationsClient, Ref, Track } from './model'

const MAX_COVER_MB = 20
const MAX_UPLOAD_BYTES = 900 * 1024

const props = defineProps<{ client: OperationsClient; reference: Ref; track: Track; published?: Ref }>()
const emit = defineEmits<{ apply: [edit: Pick<Ref, 'displayTitle' | 'coverImage'>]; close: []; expired: [] }>()
const dialog = ref<HTMLDialogElement>()
const title = ref(props.reference.displayTitle ?? props.track.title)
const coverImage = ref(props.reference.coverImage ?? null)
const file = ref<File>()
const preview = ref('')
const busy = ref(false)
const compressing = ref(false)
let compression: AbortController | undefined
const error = ref('')
const artwork = computed(() => preview.value
  || (coverImage.value && props.client.carouselImageUrl(coverImage.value)) || props.track.cover)
const publishedArtwork = computed(() => props.published
  ? (props.published.coverImage && props.client.carouselImageUrl(props.published.coverImage)) || props.track.cover : '')

function setFile(next?: File) {
  if (preview.value) URL.revokeObjectURL(preview.value)
  file.value = next
  preview.value = next ? URL.createObjectURL(next) : ''
}

async function chooseImage(event: Event) {
  const input = event.target as HTMLInputElement
  const next = input.files?.[0]
  input.value = ''
  if (!next) return
  setFile()
  if (next.size > MAX_COVER_MB * 1024 * 1024) {
    error.value = `封面最大支持 ${MAX_COVER_MB} MB。`
    return
  }
  error.value = ''
  const request = new AbortController()
  compression = request
  compressing.value = true
  try {
    const { element, release } = await decodeUploadImage(next, request.signal, { allowWebp: false })
    try {
      const canvas = document.createElement('canvas')
      const context = canvas.getContext('2d', { alpha: false })
      if (!context) throw new Error('无法处理这张封面，请换一张重试。')
      const { naturalWidth: width, naturalHeight: height } = element
      const encode = (edge: number) => {
        const scale = Math.min(1, edge / Math.max(width, height))
        canvas.width = Math.max(1, Math.round(width * scale))
        canvas.height = Math.max(1, Math.round(height * scale))
        context.fillStyle = '#fff'
        context.fillRect(0, 0, canvas.width, canvas.height)
        context.drawImage(element, 0, 0, canvas.width, canvas.height)
        return encodeUploadJpeg(canvas, 'cover.jpg', MAX_UPLOAD_BYTES)
      }
      const cover = await encode(1920).catch(() => encode(1200))
      if (!request.signal.aborted) setFile(cover)
    } finally { release() }
  } catch (cause) {
    if (!request.signal.aborted) error.value = cause instanceof Error ? cause.message : '封面处理失败，请重试。'
  } finally {
    compression = undefined
    compressing.value = false
  }
}

async function apply() {
  if (busy.value || compressing.value) return
  busy.value = true
  error.value = ''
  try {
    const image = file.value ? await props.client.uploadCarouselImage(file.value, 'track-cover') : coverImage.value
    const name = title.value.trim()
    emit('apply', { displayTitle: name && name !== props.track.title ? name : null, coverImage: image })
  } catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '封面上传失败，请重试。'
  } finally { busy.value = false }
}

onMounted(() => dialog.value?.showModal())
onBeforeUnmount(() => { compression?.abort(); setFile() })
</script>

<template>
  <dialog ref="dialog" class="picker song-editor" aria-labelledby="song-editor-title"
    @close="emit('close')" @cancel="busy && $event.preventDefault()">
    <div class="panel-head">
      <h2 id="song-editor-title">编辑歌曲</h2>
      <button type="button" class="plain" :disabled="busy" @click="dialog?.close()">关闭</button>
    </div>
    <form class="song-form" @submit.prevent="apply">
      <p class="quiet">仅修改本栏目的展示名称和封面，不改变歌曲原始资料、搜索或详情页。保存草稿并正式发布后，前台本栏目才会更新。</p>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div v-if="publishedArtwork" class="song-cover"><img :src="publishedArtwork" alt="当前线上封面" width="88" height="88"><small class="quiet">当前线上封面</small></div>
      <label class="field">展示名称
        <input v-model="title" :placeholder="track.title" maxlength="200" :disabled="busy">
      </label>
      <div class="song-cover">
        <img v-if="artwork" :src="artwork" alt="封面预览" width="88" height="88">
        <div class="field">
          <small class="quiet">草稿封面</small>
          <label class="field">更换封面
            <input type="file" accept="image/jpeg,image/png" :disabled="busy || compressing" @change="chooseImage">
          </label>
          <small class="quiet">支持 JPG、PNG，原图最大 {{ MAX_COVER_MB }} MB，上传前自动压缩。</small>
          <button v-if="coverImage || file" type="button" class="plain link" :disabled="busy || compressing"
            @click="coverImage = null; setFile()">使用原封面</button>
        </div>
      </div>
      <div class="actions">
        <button type="button" class="button" :disabled="busy" @click="dialog?.close()">取消</button>
        <button type="submit" class="button primary" :disabled="busy || compressing">{{ compressing ? '正在压缩…' : busy ? '正在上传…' : '应用到草稿' }}</button>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.song-editor { width: min(510px, calc(100vw - 24px)); }
.song-form { display: grid; gap: 16px; padding: 16px 18px 20px; }
.song-cover { display: flex; align-items: center; gap: 14px; }
.song-cover > img { flex: none; border-radius: 7px; object-fit: cover; background: #f2efe9; }
.song-cover > .field { flex: 1; min-width: 0; }
.song-cover button { justify-self: start; }
.song-form > .actions { justify-content: flex-end; }
</style>
