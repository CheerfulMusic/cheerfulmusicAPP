<script setup lang="ts">
import { computed } from 'vue'
import { t } from '../i18n'
import { appealTextReview, readTextReviews, retryTextReview, textReviewMessage, type TextReview, type TextReviewKind } from '../http/text-reviews'
import { useReviewState } from './use-review-state'

const props = defineProps<{ target?: string; version?: number; kind: TextReviewKind; refreshKey?: number; initialReview?: TextReview | null }>()
const emit = defineEmits<{ changed: [review: TextReview] }>()
const { review, error, busy, waiting, load, act } = useReviewState<TextReview>({
  read: async () => (await readTextReviews(props.target, props.version)).find(row => row.kind === props.kind),
  key: () => [props.target, props.version, props.kind], refresh: () => props.refreshKey,
  seed: () => props.initialReview || undefined,
  changed: value => emit('changed', value), failure: '审核状态暂时读取失败，原内容仍保留，请刷新核对。',
})
const labels: Record<TextReviewKind, string> = { ARTIST_NAME: '艺名', ARTIST_BIO: '个人简介', SONG_TITLE: '歌曲名称', SONG_DESCRIPTION: '歌曲简介', ALBUM_TITLE: '专辑名称', ALBUM_DESCRIPTION: '专辑简介', SONG_STORY: '音乐故事' }
const label = computed(() => labels[props.kind])
</script>

<template>
  <section v-if="review || error" class="text-review-notice" :class="{ rejected: review?.status === 'REJECTED', approved: review?.status === 'APPROVED' }" :aria-label="t('文字审核状态')" :aria-busy="busy">
    <div v-if="review" role="status" aria-live="polite"><strong>{{ t(label) }} · {{ t('审核状态') }}</strong><p>{{ t(textReviewMessage(review)) }}</p></div>
    <p v-if="review?.note && review.note !== textReviewMessage(review)">{{ t('审核说明') }}：{{ review.note }}</p>
    <p v-if="waiting">{{ t('审核耗时较长，可稍后刷新查看。') }}</p>
    <p v-if="error" role="alert">{{ t(error) }}</p>
    <div class="text-review-actions">
      <button v-if="review?.canRetry" type="button" :disabled="busy" @click="act(retryTextReview)">{{ t('重试审核') }}</button>
      <button v-if="review?.canAppeal" type="button" :disabled="busy" @click="act(appealTextReview)">{{ t('申请人工复核') }}</button>
      <button v-if="review?.status !== 'APPROVED' || error" type="button" :disabled="busy" @click="load()">{{ t(busy ? '正在核对…' : '刷新审核状态') }}</button>
    </div>
    <small v-if="review?.id">{{ t('审核编号') }}：{{ review.id }}</small>
  </section>
</template>

<style scoped>
.text-review-notice { margin: 12px 0; padding: 14px; border: 1px solid #e5d9c7; border-radius: 12px; background: #fffaf0; color: #614b27; overflow-wrap: anywhere; }
.text-review-notice.rejected { background: #fff4f1; border-color: #f0c9bf; color: #8c3526; }
.text-review-notice.approved { background: #f1f8f1; border-color: #cadfc9; color: #305c37; }
.text-review-notice p { margin: 8px 0; line-height: 1.65; }
.text-review-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.text-review-actions button { min-height: 44px; border: 1px solid currentColor; border-radius: 8px; padding: 8px 12px; background: white; color: inherit; font: inherit; cursor: pointer; }
.text-review-actions button:disabled { opacity: .6; cursor: wait; }
.text-review-notice small { display: block; margin-top: 10px; font-size: 11px; color: #786f65; }
</style>
