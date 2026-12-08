<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, PendingImageReview } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const rows = ref<PendingImageReview[]>([])
const selected = ref<PendingImageReview>()
const previewLoaded = ref(false)
const note = ref('')
const busy = ref(false)
const error = ref('')
const names: Record<PendingImageReview['kind'], string> = {
  PROFILE_AVATAR: '资料头像',
  PROFILE_COVER: '主页封面',
  SONG_COVER: '歌曲封面',
  DISTRIBUTION_COVER: '发行封面',
  ALBUM_COVER: '专辑封面',
}

function report(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '审核操作失败，请重试。'
}

async function load() {
  if (busy.value || !props.client.imageReviews) return
  busy.value = true
  error.value = ''
  try {
    rows.value = await props.client.imageReviews()
    if (selected.value && !rows.value.some(item => item.id === selected.value?.id)) open()
  } catch (cause) {
    report(cause)
  } finally {
    busy.value = false
  }
}

function open(row?: PendingImageReview) {
  if (selected.value?.id === row?.id) return
  previewLoaded.value = false
  selected.value = row
  note.value = ''
}

async function decide(approve: boolean) {
  if (busy.value || !selected.value || !props.client.decideImageReview) return
  const id = selected.value.id
  busy.value = true
  error.value = ''
  try {
    await props.client.decideImageReview(id, approve, note.value.trim())
    rows.value = rows.value.filter(row => row.id !== id)
    open()
  } catch (cause) {
    report(cause)
    return
  } finally {
    busy.value = false
  }
  await load()
}

onMounted(load)
</script>

<template>
  <header class="page-head">
    <h1>图片审核</h1>
    <button type="button" :disabled="busy" @click="load">刷新队列</button>
  </header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <section class="panel review-queue" :aria-busy="busy">
    <p v-if="!rows.length && !busy && !error">暂无待复审图片。</p>
    <ul v-else>
      <li v-for="row in rows" :key="row.id">
        <div>
          <strong>{{ names[row.kind] }}</strong>
          <small v-if="row.status === 'PROCESSING'">自动审核中，可直接人工复核</small>
          <small>{{ new Date(row.createdAt).toLocaleString() }}</small>
          <small>{{ row.labels || '疑似风险' }}</small>
        </div>
        <button type="button" :disabled="busy" @click="open(row)">查看图片</button>
      </li>
    </ul>
  </section>
  <section v-if="selected" class="panel review-decision" aria-label="图片复审">
    <h2>{{ names[selected.kind] }}</h2>
    <p>用户 {{ selected.owner }} · 记录 {{ selected.target }}</p>
    <img v-if="client.imageReviewPreview" :key="selected.id" :src="client.imageReviewPreview(selected.id)" alt="待审核图片" @load="previewLoaded = true">
    <label>给用户的复核说明（会显示给用户）<textarea v-model="note" maxlength="300" rows="2" :disabled="busy" placeholder="例如：图片含有不适宜的元素，请换一张清晰、适合公开展示的封面。"/></label>
    <div class="review-actions">
      <button type="button" :disabled="busy" @click="open()">关闭</button>
      <button type="button" :disabled="busy || !previewLoaded || !note.trim()" @click="decide(false)">拒绝</button>
      <button type="button" class="primary" :disabled="busy || !previewLoaded" @click="decide(true)">通过</button>
    </div>
  </section>
</template>

<style scoped>
.review-queue ul { margin: 0; padding: 0; list-style: none; }
.review-queue li { display: flex; align-items: center; justify-content: space-between; gap: 1rem; padding: .75rem 0; }
.review-queue li + li { border-top: 1px solid #e6dfdb; }
.review-queue small { display: block; color: #665c57; overflow-wrap: anywhere; }
.review-decision { margin-top: 1rem; }
.review-decision img { display: block; max-width: 100%; max-height: 400px; object-fit: contain; margin: 1rem 0; }
.review-decision textarea { display: block; width: min(100%, 34rem); margin: .5rem 0 1rem; }
.review-actions { display: flex; flex-wrap: wrap; gap: .5rem; }
</style>
