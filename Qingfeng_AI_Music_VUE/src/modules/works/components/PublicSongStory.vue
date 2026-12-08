<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { t } from '../../../shared/i18n'
import { getPublicStory, savePublicStory } from '../api/detail'
import TextReviewNotice from '../../../shared/media/TextReviewNotice.vue'
import type { TextReview } from '../../../shared/http/text-reviews'
const props = defineProps<{songId: string}>()
const text = ref(''), saved = ref(''), notice = ref(''), busy = ref(false), loaded = ref(false)
const reviewTarget = ref<string>(), reviewRefresh = ref(0)
const initialReview = ref<TextReview | null>()
let active = true, turn = 0
onBeforeUnmount(() => { active = false; turn++ })
async function load() {
  if (loaded.value || busy.value) return
  busy.value = true
  try { const result = await getPublicStory(props.songId); saved.value = text.value = result.text; reviewTarget.value = result.reviewTarget; initialReview.value = result.review; loaded.value = true; notice.value = '' }
  catch { notice.value = '音乐故事暂时无法读取。' }
  finally { busy.value = false }
}
async function publish() {
  if (busy.value || !loaded.value || text.value.trim() === saved.value) return
  busy.value = true
  try {
    const result = await savePublicStory(props.songId, text.value)
    saved.value = text.value = result.text; reviewTarget.value = result.reviewTarget; initialReview.value = result.review; reviewRefresh.value++
    notice.value = result.review && result.review.status !== 'APPROVED' ? '内容已保存，请查看审核状态。'
      : text.value ? '音乐故事已公开。' : '已移除公开故事。'
  } catch { notice.value = '保存失败，请重试。' }
  finally { busy.value = false }
}
async function reviewChanged(review: TextReview) {
  if (review.status !== 'APPROVED' || busy.value) return
  const before = text.value, original = saved.value, current = ++turn, song = props.songId
  try {
    const result = await getPublicStory(song)
    if (!active || song !== props.songId || current !== turn || busy.value) return
    saved.value = result.text
    if (before === original && text.value === before) text.value = result.text
  } catch { if (active && song === props.songId && current === turn) notice.value = '审核结果已更新，简介暂时读取失败，请刷新核对。' }
}
</script>
<template>
  <details class="public-story-editor" @toggle="($event.target as HTMLDetailsElement).open && load()">
    <summary>{{ t('音乐故事') }}</summary>
    <label v-if="loaded">{{ t('展示在这首歌公开试听页的故事（选填）') }}
      <textarea v-model="text" :disabled="busy" maxlength="1500" rows="3" />
    </label>
    <button v-if="loaded" type="button" class="button secondary" :disabled="busy || text.trim() === saved" @click="publish">{{ t(text.trim() ? '发布音乐故事' : '移除公开故事') }}</button>
    <button v-else-if="notice" type="button" class="text-button" @click="load">{{ t('重试') }}</button>
    <p role="status">{{ t(notice) }}</p>
    <TextReviewNotice v-if="reviewTarget && loaded" kind="SONG_STORY" :target="reviewTarget" :initial-review="initialReview" :refresh-key="reviewRefresh" @changed="reviewChanged" />
  </details>
</template>
<style scoped>
.public-story-editor { margin-block: .9rem; }
summary { cursor: pointer; font-weight: 650; }
label,textarea { display: block; width: 100%; margin-block: .55rem; }
textarea { padding: .55rem; font: inherit; }
</style>
