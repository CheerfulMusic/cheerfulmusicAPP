<script setup lang="ts">
import { computed, ref } from 'vue'
import { appealImageReview, imageReviewMessage, readImageReviews, retryImageReview, type ImageReview, type ImageReviewKind, type ImageReviewStatus } from '../http/image-reviews'
import { useReviewState } from './use-review-state'
import ReviewNotice from './ReviewNotice.vue'
import { reviewPresentation } from './review-feedback'

const props = defineProps<{ target?: string; kind: ImageReviewKind; coverId?: string; refreshKey?: number; fallbackStatus?: ImageReviewStatus; headless?: boolean; editable?: boolean }>()
const emit = defineEmits<{ changed: [review: ImageReview]; edit: [] }>()
const notice = ref<InstanceType<typeof ReviewNotice>>()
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
const presentation = computed(() => reviewPresentation(label.value, state.value, error.value, true))
const help = computed(() => state.value === 'REJECTED' && review.value && !review.value.canAppeal ? '如需重新复核，请重新选择并上传图片。' : undefined)
defineExpose({ open: () => notice.value?.open(), presentation })
</script>

<template>
  <ReviewNotice ref="notice" :label="label" :scope="JSON.stringify([target, kind, coverId])" :status="state" :id="review?.id"
    :message="message" :note="review?.reviewNote" :error="error" :busy="busy" :waiting="waiting" :presentation="presentation"
    :can-retry="review?.canRetry" :can-appeal="review?.canAppeal" :headless="headless" :editable="editable" :help="help" change-label="更换图片"
    @refresh="load()" @retry="act(retryImageReview)" @appeal="act(appealImageReview)" @edit="emit('edit')" />
</template>
