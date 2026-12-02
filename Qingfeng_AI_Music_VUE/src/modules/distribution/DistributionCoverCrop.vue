<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch, useId } from 'vue'
import { copy as c } from './api'
import { decodeUploadImage } from '../../shared/media/image-upload'
import { releaseCoverCrop, type CoverCrop } from './cover-crop'

const props = defineProps<{ file: File }>()
const emit = defineEmits<{ close: []; apply: [file: File, crop: CoverCrop] }>()
const dialog = ref<HTMLDialogElement>()
const canvas = ref<HTMLCanvasElement>()
const image = shallowRef<Awaited<ReturnType<typeof decodeUploadImage>>>()
const error = ref('')
const zoom = ref(1), x = ref(0.5), y = ref(0.5)
const titleId = useId()
const controller = new AbortController()
const width = computed(() => image.value?.element.naturalWidth ?? 0)
const height = computed(() => image.value?.element.naturalHeight ?? 0)
const crop = computed(() => releaseCoverCrop(width.value, height.value, zoom.value, x.value, y.value))
const maxZoom = computed(() => Math.max(1, Math.min(width.value, height.value) / 3000))
const ready = computed(() => crop.value.size >= 3000)
watch([image, canvas, crop], () => {
  if (!image.value || !canvas.value) return
  const ctx = canvas.value.getContext('2d')
  if (!ctx) { error.value = c('浏览器无法预览图片，请换一个浏览器重试。', 'Your browser cannot preview this image.'); return }
  const bounds = crop.value
  ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, 400, 400)
  ctx.drawImage(image.value.element, bounds.x, bounds.y, bounds.size, bounds.size, 0, 0, 400, 400)
}, { flush: 'post' })
onMounted(async () => {
  dialog.value?.showModal()
  try {
    if (props.file.size > 20 * 1024 * 1024) throw new Error(c('发行封面最大 20 MB。', 'Release artwork must be 20 MB or smaller.'))
    const loaded = await decodeUploadImage(props.file, controller.signal, { allowWebp: false })
    if (controller.signal.aborted) { loaded.release(); return }
    if (loaded.element.naturalWidth > 10000 || loaded.element.naturalHeight > 10000
        || loaded.element.naturalWidth * loaded.element.naturalHeight > 40_000_000) {
      loaded.release()
      throw new Error(c('图片单边不能超过 10000 像素，总像素不能超过 4000 万。', 'Maximum side is 10000 pixels and maximum area is 40 megapixels.'))
    }
    image.value = loaded
  } catch (cause) { if (!controller.signal.aborted) error.value = cause instanceof Error ? cause.message : c('图片无法读取。', 'Cannot read image.') }
})
onBeforeUnmount(() => { controller.abort(); image.value?.release(); dialog.value?.close() })
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="release-cover-crop" :aria-labelledby="titleId" @cancel.prevent="emit('close')">
      <h2 :id="titleId">{{ c('确认发行封面', 'Confirm release artwork') }}</h2>
      <p>{{ c('调整方形取景，确认后上传原图，由服务器生成发行封面。', 'Adjust the square crop. The server will create your release artwork from the original.') }}</p>
      <canvas ref="canvas" width="400" height="400" :aria-label="c('发行封面裁剪预览', 'Release artwork crop preview')" />
      <template v-if="image">
        <p>{{ c('原图', 'Original') }} {{ width }} × {{ height }} · {{ c('裁剪区域', 'Crop') }} {{ crop.size }} × {{ crop.size }}</p>
        <p v-if="ready" role="status">{{ c('发行封面将生成为 3000 × 3000。', 'Release artwork will be 3000 × 3000.') }}</p>
        <p v-else role="status">{{ c('图片分辨率不足，可保存草稿；提交发行前请更换至少 3000 × 3000 的高清原图。', 'Resolution is too low. You can save a draft, but need a high-resolution original of at least 3000 × 3000 before submitting.') }}</p>
        <label>{{ c('水平位置', 'Horizontal position') }}<input v-model.number="x" type="range" min="0" max="1" step="0.001" :disabled="width === crop.size"></label>
        <label>{{ c('垂直位置', 'Vertical position') }}<input v-model.number="y" type="range" min="0" max="1" step="0.001" :disabled="height === crop.size"></label>
        <label>{{ c('放大取景', 'Crop zoom') }}<input v-model.number="zoom" type="range" min="1" :max="maxZoom" step="0.001" :disabled="maxZoom === 1"></label>
      </template>
      <p v-if="error" role="alert">{{ error }}</p>
      <div class="distribution-actions">
        <button type="button" class="distribution-button" @click="emit('close')">{{ c('取消', 'Cancel') }}</button>
        <button type="button" class="distribution-button primary" :disabled="!image || !!error" @click="emit('apply', file, crop)">
          {{ ready ? c('确认裁剪并上传', 'Confirm crop and upload') : c('保存草稿封面', 'Save draft artwork') }}
        </button>
      </div>
    </dialog>
  </Teleport>
</template>

<style scoped>
.release-cover-crop { --release-red: #c94430; --release-line: #e5ddd5; --release-ink: #242424; width: min(560px, calc(100vw - 32px)); max-height: calc(100dvh - 40px); overflow: auto; box-sizing: border-box; border: 1px solid #e8e0da; border-radius: 18px; padding: 24px; color: #242424; background: #fff; }
.release-cover-crop::backdrop { background: #0007; }
.release-cover-crop canvas { display: block; width: min(100%, 400px); height: auto; margin: 16px auto; background: #f4f0eb; }
.release-cover-crop label { display: grid; grid-template-columns: 100px 1fr; align-items: center; margin: 12px 0; }
.release-cover-crop input { width: 100%; }
.release-cover-crop p { line-height: 1.6; }
</style>
