<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, Ref, Track } from './model'

const MAX_COVER_MB = 15

const props = defineProps<{ client: OperationsClient; reference: Ref; track: Track }>()
const emit = defineEmits<{ apply: [edit: Pick<Ref, 'displayTitle' | 'coverImage'>]; close: []; expired: [] }>()
const dialog = ref<HTMLDialogElement>()
const title = ref(props.reference.displayTitle ?? props.track.title)
const coverImage = ref(props.reference.coverImage ?? null)
const file = ref<File>()
const preview = ref('')
const busy = ref(false)
const error = ref('')
const artwork = computed(() => preview.value
  || (coverImage.value && props.client.carouselImageUrl(coverImage.value)) || props.track.cover)

function setFile(next?: File) {
  if (preview.value) URL.revokeObjectURL(preview.value)
  file.value = next
  preview.value = next ? URL.createObjectURL(next) : ''
}

function chooseImage(event: Event) {
  const input = event.target as HTMLInputElement
  const next = input.files?.[0]
  input.value = ''
  if (!next) return
  if (next.size > MAX_COVER_MB * 1024 * 1024) {
    error.value = `封面最大支持 ${MAX_COVER_MB} MB。`
    return
  }
  error.value = ''
  setFile(next)
}

async function apply() {
  if (busy.value) return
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
onBeforeUnmount(() => setFile())
</script>

<template>
  <dialog ref="dialog" class="picker song-editor" aria-labelledby="song-editor-title"
    @close="emit('close')" @cancel="busy && $event.preventDefault()">
    <div class="panel-head">
      <h2 id="song-editor-title">编辑歌曲</h2>
      <button type="button" class="plain" :disabled="busy" @click="dialog?.close()">关闭</button>
    </div>
    <form class="song-form" @submit.prevent="apply">
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <label class="field">展示名称
        <input v-model="title" :placeholder="track.title" maxlength="200" :disabled="busy">
      </label>
      <div class="song-cover">
        <img v-if="artwork" :src="artwork" alt="封面预览" width="88" height="88">
        <div class="field">
          <label class="field">更换封面
            <input type="file" accept="image/jpeg,image/png" :disabled="busy" @change="chooseImage">
          </label>
          <small class="quiet">支持 JPG、PNG，最大 {{ MAX_COVER_MB }} MB。</small>
          <button v-if="coverImage || file" type="button" class="plain link" :disabled="busy"
            @click="coverImage = null; setFile()">使用原封面</button>
        </div>
      </div>
      <div class="actions">
        <button type="button" class="button" :disabled="busy" @click="dialog?.close()">取消</button>
        <button type="submit" class="button primary" :disabled="busy">{{ busy ? '正在上传…' : '应用到草稿' }}</button>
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