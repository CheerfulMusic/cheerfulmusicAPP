<script setup lang="ts">
import { computed, ref } from 'vue'
import { appealTextReview, readTextReviews, retryTextReview, textReviewMessage, type TextReview, type TextReviewKind } from '../http/text-reviews'
import { useReviewState } from './use-review-state'
import ReviewNotice from './ReviewNotice.vue'
import { reviewPresentation } from './review-feedback'

const props = defineProps<{ target?: string; version?: number; kind: TextReviewKind; refreshKey?: number; initialReview?: TextReview | null; headless?: boolean; editable?: boolean }>()
const emit = defineEmits<{ changed: [review: TextReview]; edit: [] }>()
const notice = ref<InstanceType<typeof ReviewNotice>>()
const { review, error, busy, waiting, load, act } = useReviewState<TextReview>({
  read: async () => (await readTextReviews(props.target, props.version)).find(row => row.kind === props.kind),
  key: () => [props.target, props.version, props.kind], refresh: () => props.refreshKey,
  seed: () => props.initialReview || undefined,
  changed: value => emit('changed', value), failure: '审核状态暂时读取失败，原内容仍保留，请刷新核对。',
})
const labels: Record<TextReviewKind, string> = { ARTIST_NAME: '艺名', ARTIST_BIO: '个人简介', SONG_TITLE: '歌曲名称', SONG_DESCRIPTION: '歌曲简介', ALBUM_TITLE: '专辑名称', ALBUM_DESCRIPTION: '专辑简介', SONG_STORY: '音乐故事' }
const label = computed(() => labels[props.kind])
const presentation = computed(() => reviewPresentation(label.value, review.value?.status, error.value))
defineExpose({ open: () => notice.value?.open(), presentation })
</script>

<template>
  <ReviewNotice ref="notice" :label="label" :scope="JSON.stringify([target, version, kind])" :status="review?.status" :id="review?.id"
    :message="textReviewMessage(review)" :note="review?.note" :error="error" :busy="busy" :waiting="waiting" :presentation="presentation"
    :can-retry="review?.canRetry" :can-appeal="review?.canAppeal" :headless="headless" :editable="editable" change-label="修改内容"
    @refresh="load()" @retry="act(retryTextReview)" @appeal="act(appealTextReview)" @edit="emit('edit')" />
</template>
