<script setup lang="ts">
import { computed } from 'vue'
import { t } from '../i18n'
import { appealImageReview, imageReviewMessage, readImageReviews, retryImageReview, type ImageReview, type ImageReviewKind, type ImageReviewStatus } from '../http/image-reviews'
import { useReviewState } from './use-review-state'

const props = defineProps<{ target?: string; kind: ImageReviewKind; coverId?: string; refreshKey?: number; fallbackStatus?: ImageReviewStatus }>()
const emit = defineEmits<{ changed: [review: ImageReview] }>()
const { review, error, busy, waiting, load, act } = useReviewState<ImageReview>({
  read: async () => (await readImageReviews(props.target, props.coverId)).find(row => row.kind === props.kind),
  key: () => [props.target, props.kind, props.coverId], refresh: () => props.refreshKey,
  changed: value => emit('changed', value), fallback: () => props.fallbackStatus,
  failure: '审核状态暂时读取失败，原图片仍保留，请刷新核对。',
})
const message = computed(() => imageReviewMessage(review.value || props.fallbackStatus))
const state = computed(() => review.value?.status || props.fallbackStatus)
const label = computed(() => props.kind === 'PROFILE_AVATAR' ? '头像' : props.kind === 'PROFILE_COVER' ? '主页封面'
  : props.kind === 'DISTRIBUTION_COVER' ? '发行封面' : props.kind === 'ALBUM_COVER' ? '专辑封面' : '封面')
const title = computed(() => state.value === 'REJECTED' ? '{label}未通过审核' : state.value === 'APPROVED' ? '{label}审核通过'
  : state.value === 'PENDING' ? '{label}等待人工复核' : '正在审核{label}')
</script>

<template>
  <section v-if="message || error" class="image-review-notice" :class="{ rejected: state === 'REJECTED', approved: state === 'APPROVED' }" :aria-label="t('封面审核状态')" :aria-busy="busy">
    <div v-if="message" role="status" aria-live="polite"><strong>{{ t(title, { label: t(label) }) }}</strong><p>{{ t(message) }}</p></div>
    <p v-if="review?.reviewNote" class="image-review-note">{{ t('人工复核说明') }}：{{ review.reviewNote }}</p>
    <p v-if="state === 'REJECTED' && review && !review.canAppeal" class="image-review-help">{{ t('如需重新复核，请重新选择并上传图片。') }}</p>
    <p v-if="waiting" class="image-review-help">{{ t('审核耗时较长，可稍后刷新查看。') }}</p>
    <p v-if="error" role="alert">{{ t(error) }}</p>
    <div class="image-review-actions">
      <button v-if="review?.canRetry" type="button" :disabled="busy" @click="act(retryImageReview)">{{ t('重试审核') }}</button>
      <button v-if="review?.canAppeal" type="button" :disabled="busy" @click="act(appealImageReview)">{{ t('申请人工复核') }}</button>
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
