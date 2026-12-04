<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RequestError } from './client'
import type { Distribution, OperationsClient } from './model'

const props = defineProps<{ order: Distribution; client: OperationsClient; blocked: boolean }>()
const emit = defineEmits<{ confirmed: [order: Distribution]; expired: [] }>()

const source = ref<'SUBMITTED_CROP' | 'SUBMISSION' | 'WORK' | 'UPLOAD'>(props.order.cover ? 'SUBMITTED_CROP' : props.order.workArtwork ? 'WORK' : 'UPLOAD')
const file = ref<File>()
const fileUrl = ref('')
const rights = ref('')
const ai = ref(false)
const error = ref('')
const saving = ref(false)
const dimensions = ref({ width: 0, height: 0 })
const zoom = ref(1), x = ref(50), y = ref(50)
const imageUrl = computed(() => ({
  SUBMITTED_CROP: props.order.cover, SUBMISSION: props.order.originalArtwork,
  WORK: props.order.workArtwork, UPLOAD: fileUrl.value,
})[source.value])
const canConfirm = computed(() => props.order.review === 'APPROVED' && !props.blocked && !saving.value
  && !!props.client.confirmDistributionArtwork)
const crop = computed(() => {
  const { width, height } = dimensions.value
  const size = Math.max(1, Math.floor(Math.min(width, height) / zoom.value))
  return { size, x: Math.round((width - size) * x.value / 100), y: Math.round((height - size) * y.value / 100) }
})
const position = computed(() => {
  const { width, height } = dimensions.value
  const { size, x: left, y: top } = crop.value
  return { width: (width / size) * 100 + '%', height: (height / size) * 100 + '%',
    left: (-left / size) * 100 + '%', top: (-top / size) * 100 + '%' }
})

watch(imageUrl, () => {
  dimensions.value = { width: 0, height: 0 }
  zoom.value = 1; x.value = 50; y.value = 50
  error.value = ''
}, { flush: 'sync' })

function choose(event: Event) {
  const next = (event.target as HTMLInputElement).files?.[0]
  if (fileUrl.value) URL.revokeObjectURL(fileUrl.value)
  fileUrl.value = ''
  file.value = undefined
  if (!next) { error.value = ''; return }
  if (next.size > 20 * 1024 * 1024) { error.value = '封面最大 20 MB。'; return }
  file.value = next
  fileUrl.value = URL.createObjectURL(next)
}
function load(event: Event) {
  const image = event.target as HTMLImageElement
  if (image.naturalWidth > 10000 || image.naturalHeight > 10000 || image.naturalWidth * image.naturalHeight > 40_000_000) {
    error.value = '图片单边最长 10000 像素，总像素最多 4000 万。'
    return
  }
  dimensions.value = { width: image.naturalWidth, height: image.naturalHeight }
}
function cannotRead() {
  dimensions.value = { width: 0, height: 0 }
  error.value = '封面无法读取，请选择其他图片。'
}

async function confirm() {
  const submit = props.client.confirmDistributionArtwork
  if (!submit || !canConfirm.value || !dimensions.value.width || !rights.value || !props.order.submissionRevision) return
  const body = new FormData()
  body.append('revision', String(props.order.revision))
  body.append('submission', String(props.order.submissionRevision))
  body.append('source', source.value)
  body.append('rights', rights.value)
  body.append('ai', String(ai.value))
  if (source.value !== 'SUBMITTED_CROP') {
    body.append('cropX', String(crop.value.x))
    body.append('cropY', String(crop.value.y))
    body.append('cropSize', String(crop.value.size))
  }
  if (source.value === 'UPLOAD' && file.value) body.append('file', file.value)
  saving.value = true
  error.value = ''
  try { emit('confirmed', await submit(props.order.id, body)) }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '封面确认失败，请重试。'
  } finally { saving.value = false }
}

onBeforeUnmount(() => { if (fileUrl.value) URL.revokeObjectURL(fileUrl.value) })
</script>

<template>
  <section class="panel artwork-review">
    <h2>最终发行封面</h2>
    <template v-if="order.finalArtwork">
      <img class="final-artwork" :src="order.finalArtwork" alt="已确认的发行封面">
      <p>已确认 · {{ order.finalArtworkRights === 'licensed' ? '第三方授权' : '自有或无需单独授权' }}
        · {{ order.finalArtworkAi ? 'AI 参与封面制作' : '封面无 AI 参与' }}</p>
      <a class="link" :href="order.finalArtwork + '&download=true'" download>下载发行封面</a>
    </template>
    <template v-else>
      <p>待确认封面。资料审核通过后即可确认，确认后用于全部发行平台。</p>
      <p v-if="order.originalArtwork" class="actions">
        <a class="link" :href="order.originalArtwork" target="_blank" rel="noopener">查看用户原图</a>
        <a v-if="order.cover" class="link" :href="order.cover" target="_blank" rel="noopener">查看用户送审图</a>
      </p>
      <form @submit.prevent="confirm">
        <fieldset :disabled="blocked || saving">
          <legend>选择封面</legend>
          <label v-if="order.cover"><input v-model="source" type="radio" value="SUBMITTED_CROP">采用用户送审图</label>
          <label v-if="order.originalArtwork"><input v-model="source" type="radio" value="SUBMISSION">重新裁剪用户原图</label>
          <label v-if="order.workArtwork"><input v-model="source" type="radio" value="WORK">作品封面</label>
          <label><input v-model="source" type="radio" value="UPLOAD">上传新图</label>
          <label v-if="source === 'UPLOAD'" class="field">封面图片<input type="file" accept="image/jpeg,image/png" @change="choose"></label>
          <div v-if="imageUrl" class="artwork-crop">
            <img :key="imageUrl" :src="imageUrl" :style="position" alt="最终方形取景预览" @load="load" @error="cannotRead">
          </div>
          <template v-if="dimensions.width">
            <p class="quiet">{{ dimensions.width }} × {{ dimensions.height }} → 3000 × 3000</p>
            <p v-if="crop.size < 3000" class="quiet">放大后可能偏模糊，请核对预览。</p>
            <template v-if="source !== 'SUBMITTED_CROP'">
              <label v-if="dimensions.width > crop.size" class="field">水平位置<input v-model.number="x" type="range" min="0" max="100"></label>
              <label v-if="dimensions.height > crop.size" class="field">垂直位置<input v-model.number="y" type="range" min="0" max="100"></label>
              <label class="field">放大取景<input v-model.number="zoom" type="range" min="1" max="3" step="0.01"></label>
            </template>
          </template>
          <label class="field">封面权利来源
            <select v-model="rights" required>
              <option disabled value="">请选择</option>
              <option value="owned">自有或无需单独授权</option>
              <option value="licensed">已取得第三方授权</option>
            </select>
          </label>
          <label><input v-model="ai" type="checkbox">AI 参与封面制作</label>
        </fieldset>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <button type="submit" class="button primary" :disabled="!canConfirm || !dimensions.width || !rights">确认发行封面</button>
      </form>
    </template>
  </section>
</template>

<style scoped>
.artwork-review { padding: 16px; }
fieldset { display: grid; gap: 8px; border: 0; padding: 0; margin: 0 0 12px; }
.artwork-crop, .final-artwork { width: min(100%, 280px); aspect-ratio: 1; border-radius: 8px; }
.artwork-crop { position: relative; overflow: hidden; background: white; }
.artwork-crop img { position: absolute; max-width: none; display: block; }
.final-artwork { display: block; object-fit: contain; }
</style>