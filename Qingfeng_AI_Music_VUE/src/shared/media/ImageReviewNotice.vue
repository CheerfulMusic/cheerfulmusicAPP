<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { t } from '../i18n'
import { appealImageReview, imageReviewMessage, readImageReviews, retryImageReview, type ImageReview, type ImageReviewKind, type ImageReviewStatus } from '../http/image-reviews'

const props = defineProps<{ target?: string; kind: ImageReviewKind; coverId?: string; refreshKey?: number; fallbackStatus?: ImageReviewStatus }>()
const emit = defineEmits<{ changed: [review: ImageReview] }>()
const review = ref<ImageReview>(), error = ref(''), busy = ref(false), waiting = ref(false)
const message = computed(() => imageReviewMessage(review.value || props.fallbackStatus))
const state = computed(() => review.value?.status || props.fallbackStatus)
const title = computed(() => state.value === 'REJECTED' ? '封面未通过审核' : state.value === 'APPROVED' ? '封面审核通过'
  : state.value === 'PENDING' ? '等待人工复核' : '正在审核封面')
let timer: ReturnType<typeof setTimeout> | undefined, turn = 0, disposed = false, refreshQueued = false, until = Date.now() + 300000
function follow() {
  clearTimeout(timer)
  if (disposed || !['PENDING', 'PROCESSING'].includes(state.value || '')) return
  if (Date.now() >= until) { waiting.value = true; return }
  timer = setTimeout(() => { void load(false) }, error.value ? 15000 : 5000)
}
async function load(reset = true) {
  if (disposed) return
  if (busy.value) { refreshQueued ||= reset; return }
  if (reset) { until = Date.now() + 300000; waiting.value = false }
  const current = turn
  busy.value = true
  try {
    const rows = await readImageReviews(props.target, props.coverId)
    if (disposed || current !== turn) return
    const next = rows.find(item => item.kind === props.kind)
    error.value = ''
    if (next && JSON.stringify(next) !== JSON.stringify(review.value)) { review.value = next; emit('changed', next) }
    else if (!next) review.value = undefined
  } catch { if (current === turn && !disposed) error.value = '审核状态暂时读取失败，原封面仍保留，请刷新核对。' }
  finally { if (current === turn && !disposed) {
    busy.value = false
    if (refreshQueued) { refreshQueued = false; void load() } else follow()
  } }
}
async function act(action: 'retry' | 'appeal') {
  const id = review.value?.id, current = turn
  if (!id || busy.value) return
  busy.value = true; error.value = ''; clearTimeout(timer)
  try {
    const next = await (action === 'retry' ? retryImageReview(id) : appealImageReview(id))
    if (current !== turn || disposed) return
    review.value = next; emit('changed', next); until = Date.now() + 300000; waiting.value = false
  } catch (cause) { if (current === turn && !disposed) error.value = cause instanceof Error ? cause.message : '操作暂未完成，请刷新核对。' }
  finally { if (current === turn && !disposed) { busy.value = false; follow() } }
}
function visible() { if (document.visibilityState === 'visible') void load() }
watch(() => [props.target, props.kind, props.coverId], () => {
  turn++; clearTimeout(timer); busy.value = false; refreshQueued = false; review.value = undefined; error.value = ''; void load()
}, { immediate: true })
watch(() => props.refreshKey, () => { void load() })
onMounted(() => document.addEventListener('visibilitychange', visible))
onBeforeUnmount(() => { disposed = true; turn++; clearTimeout(timer); document.removeEventListener('visibilitychange', visible) })
</script>

<template>
  <section v-if="message || error" class="image-review-notice" :class="{ rejected: state === 'REJECTED', approved: state === 'APPROVED' }" :aria-label="t('封面审核状态')" :aria-busy="busy">
    <div v-if="message" role="status" aria-live="polite"><strong>{{ t(title) }}</strong><p>{{ t(message) }}</p></div>
    <p v-if="review?.reviewNote" class="image-review-note">{{ t('人工复核说明') }}：{{ review.reviewNote }}</p>
    <p v-if="state === 'REJECTED' && review && !review.canAppeal" class="image-review-help">{{ t('如需重新复核，请重新选择并上传图片。') }}</p>
    <p v-if="waiting" class="image-review-help">{{ t('审核耗时较长，可稍后刷新查看。') }}</p>
    <p v-if="error" role="alert">{{ t(error) }}</p>
    <div class="image-review-actions">
      <button v-if="review?.canRetry" type="button" :disabled="busy" @click="act('retry')">{{ t('重试审核') }}</button>
      <button v-if="review?.canAppeal" type="button" :disabled="busy" @click="act('appeal')">{{ t('申请人工复核') }}</button>
      <button v-if="state !== 'APPROVED' || error" type="button" :disabled="busy" @click="load()">{{ t(busy ? '正在核对…' : '刷新审核状态') }}</button>
    </div>
    <small v-if="review?.id">{{ t('审核编号') }}：{{ review.id }}</small>
  </section>
</template>

<style scoped>
.image-review-notice { margin: 16px 0; padding: 16px; border: 1px solid #e5d9c7; border-radius: 12px; background: #fffaf0; color: #614b27; overflow-wrap: anywhere; }
.image-review-notice.rejected { background: #fff4f1; border-color: #f0c9bf; color: #8c3526; }
.image-review-notice.approved { background: #f1f8f1; border-color: #cadfc9; color: #305c37; }
.image-review-notice strong { display: block; font-size: 16px; }
.image-review-notice p { margin: 8px 0; line-height: 1.65; }
.image-review-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
.image-review-actions button { min-height: 44px; padding: 9px 14px; border: 1px solid currentColor; border-radius: 8px; background: #fff; color: inherit; font: inherit; cursor: pointer; }
.image-review-actions button:disabled { cursor: wait; opacity: .6; }
.image-review-notice small { display: block; margin-top: 12px; color: #786f65; font-size: 11px; }
</style>
