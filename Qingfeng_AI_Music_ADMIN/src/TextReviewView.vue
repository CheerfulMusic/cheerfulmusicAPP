<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, PendingTextReview } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const rows = ref<PendingTextReview[]>([])
const selected = ref<PendingTextReview>()
const note = ref('')
const busy = ref(false)
const error = ref('')
const names: Record<PendingTextReview['kind'], string> = {
  ARTIST_NAME: '艺名', ARTIST_BIO: '个人简介', SONG_TITLE: '歌曲名称', SONG_DESCRIPTION: '歌曲简介',
  ALBUM_TITLE: '专辑名称', ALBUM_DESCRIPTION: '专辑简介',
  SONG_STORY: '音乐故事',
}

function report(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '审核操作失败，请重试。'
}

function select(row?: PendingTextReview) {
  selected.value = row
  note.value = ''
}

async function load() {
  if (busy.value || !props.client.textReviews) return
  busy.value = true
  error.value = ''
  try {
    rows.value = await props.client.textReviews()
    if (selected.value && !rows.value.some(row => row.id === selected.value?.id)) select()
  } catch (cause) { report(cause) }
  finally { busy.value = false }
}

async function decide(approve: boolean) {
  if (busy.value || !selected.value || !props.client.decideTextReview || (!approve && !note.value.trim())) return
  busy.value = true
  error.value = ''
  try {
    await props.client.decideTextReview(selected.value.id, approve, note.value.trim())
    rows.value = rows.value.filter(row => row.id !== selected.value?.id)
    select()
  } catch (cause) { report(cause); return }
  finally { busy.value = false }
  await load()
}

onMounted(load)
</script>

<template>
  <header class="page-head">
    <h1>文字审核</h1>
    <button type="button" :disabled="busy" @click="load">刷新队列</button>
  </header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <section class="panel" :aria-busy="busy">
    <p v-if="!rows.length && !busy && !error">暂无待复审内容。</p>
    <ul v-else class="text-review-list">
      <li v-for="row in rows" :key="row.id">
        <div><strong>{{ names[row.kind] }}</strong><small>{{ new Date(row.createdAt).toLocaleString() }} · {{ row.labels || '疑似风险' }}</small></div>
        <button type="button" :disabled="busy" @click="select(row)">查看内容</button>
      </li>
    </ul>
  </section>
  <section v-if="selected" class="panel text-review-detail" aria-label="文字复审">
    <h2>{{ names[selected.kind] }}</h2>
    <p>用户 {{ selected.owner }}<template v-if="selected.version"> · 歌曲版本 {{ selected.version }}</template></p>
    <p class="text-review-candidate">{{ selected.text }}</p>
    <label>审核意见（拒绝时必填）<textarea v-model="note" maxlength="300" rows="2" :disabled="busy" /></label>
    <div class="text-review-actions">
      <button type="button" :disabled="busy" @click="select()">关闭</button>
      <button type="button" :disabled="busy || !note.trim()" @click="decide(false)">拒绝</button>
      <button type="button" class="primary" :disabled="busy" @click="decide(true)">通过</button>
    </div>
  </section>
</template>

<style scoped>
.text-review-list { margin: 0; padding: 0; list-style: none; }
.text-review-list li { display: flex; align-items: center; justify-content: space-between; gap: 1rem; padding: .75rem 0; }
.text-review-list li + li { border-top: 1px solid #e6dfdb; }
.text-review-list small { display: block; color: #665c57; overflow-wrap: anywhere; }
.text-review-detail { margin-top: 1rem; }
.text-review-candidate { white-space: pre-wrap; overflow-wrap: anywhere; padding: .75rem; background: #f9f5f2; }
.text-review-detail textarea { display: block; width: min(100%, 34rem); margin: .5rem 0 1rem; }
.text-review-actions { display: flex; flex-wrap: wrap; gap: .5rem; }
</style>
