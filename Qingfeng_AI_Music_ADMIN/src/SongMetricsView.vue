<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, SongMetric, SongMetricChange, SongMetricSource } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const sources: Record<SongMetricSource, string> = { RELEASE: '广场公开作品', SHARE: '公开分享', SAMPLE: '站内曲库', UPLOAD: '运营上传' }
const filters = reactive({ source: 'RELEASE' as SongMetricSource, q: '', owner: '' })
let submitted = { ...filters }
const songs = ref<SongMetric[]>([])
const loading = ref(false)
const page = ref(0)
const hasMore = ref(false)
const error = ref('')
const notice = ref('')
const dialog = ref<HTMLDialogElement>()
const selected = ref<SongMetric>()
const plays = ref<number | ''>('')
const likes = ref<number | ''>('')
const reason = ref('')
const saving = ref(false)
const dialogError = ref('')
const history = ref<SongMetricChange[]>([])
const historyPage = ref(0)
const historyLoading = ref(false)
const number = new Intl.NumberFormat('zh-CN')
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
let searchTurn = 0
let historyTurn = 0

function failure(cause: unknown, fallback: string) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  return cause instanceof Error ? cause.message : fallback
}

async function search(next = 0, apply = true) {
  if (!props.client.songMetrics) return
  if (apply) submitted = { ...filters }
  const turn = ++searchTurn
  loading.value = true
  error.value = ''
  songs.value = []
  hasMore.value = false
  try {
    const result = await props.client.songMetrics(submitted.source, submitted.q.trim(), submitted.owner.trim(), next)
    if (turn !== searchTurn) return
    songs.value = result.songs
    hasMore.value = result.hasMore
    page.value = next
  } catch (cause) {
    if (turn === searchTurn) error.value = failure(cause, '无法读取歌曲')
  } finally {
    if (turn === searchTurn) loading.value = false
  }
}

function open(song: SongMetric) {
  selected.value = song
  plays.value = song.displayed.plays
  likes.value = song.displayed.likes
  reason.value = ''
  dialogError.value = ''
  history.value = []
  dialog.value?.showModal()
  void loadHistory(0)
}

function showOwner(owner: string) {
  filters.owner = owner
  filters.q = ''
  void search()
}

async function loadHistory(next: number) {
  const song = selected.value
  if (!song || !props.client.songMetricHistory) return
  const turn = ++historyTurn
  historyLoading.value = true
  try {
    const changes = await props.client.songMetricHistory(song.source, song.id, next)
    if (turn === historyTurn) {
      history.value = changes
      historyPage.value = next
    }
  } catch (cause) {
    if (turn === historyTurn) dialogError.value = failure(cause, '无法读取调整记录')
  } finally {
    if (turn === historyTurn) historyLoading.value = false
  }
}

async function save(reset = false) {
  const song = selected.value
  if (!song || !props.client.editSongMetric || saving.value) return
  dialogError.value = ''
  if (!reason.value.trim()) { dialogError.value = '请填写调整原因。'; return }
  const playValue = !reset && plays.value !== '' && plays.value !== song.displayed.plays ? plays.value : undefined
  const likeValue = !reset && likes.value !== '' && likes.value !== song.displayed.likes ? likes.value : undefined
  const valid = (n?: number) => n === undefined || (Number.isInteger(n) && n >= 0 && n <= 1_000_000_000_000)
  if (!valid(playValue) || !valid(likeValue)) { dialogError.value = '请输入有效的非负整数。'; return }
  if (!reset && playValue === undefined && likeValue === undefined) { dialogError.value = '请修改至少一项显示数。'; return }
  if (!window.confirm(reset ? '恢复这首歌的真实播放量和点赞数？' : '保存后将更新这首歌的公开显示数。确认保存？')) return
  saving.value = true
  try {
    const saved = await props.client.editSongMetric(song.source, song.id, { revision: song.revision, plays: playValue,
      likes: likeValue, reset, reason: reason.value.trim() })
    songs.value = songs.value.map(row => row.id === saved.id && row.source === saved.source ? saved : row)
    selected.value = saved
    plays.value = saved.displayed.plays
    likes.value = saved.displayed.likes
    reason.value = ''
    notice.value = reset ? '已恢复真实计数。' : '公开显示数已更新。'
    await loadHistory(0)
  } catch (cause) {
    dialogError.value = failure(cause, '保存失败，请重试。')
  } finally { saving.value = false }
}

onMounted(() => void search())
</script>

<template>
  <header class="page-head"><h1>歌曲数据</h1></header>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <section class="panel">
    <form class="tools" @submit.prevent="search()">
      <select v-model="filters.source" aria-label="歌曲来源" @change="search()">
        <option v-for="(name, value) in sources" :key="value" :value="value">{{ name }}</option>
      </select>
      <input v-model="filters.q" aria-label="歌名或歌曲编号" placeholder="歌名或歌曲编号" maxlength="100">
      <input v-model="filters.owner" aria-label="用户编号或艺人名" placeholder="用户编号或艺人名" maxlength="100">
      <button class="button primary" :disabled="loading">查询</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="table-wrap">
      <table>
        <thead><tr><th>歌曲</th><th>用户 / 艺人</th><th>真实播放 / 点赞</th><th>公开显示播放 / 点赞</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="song in songs" :key="song.source + ':' + song.id">
            <td><strong>{{ song.title }}</strong><small class="metric-detail identifier">{{ song.id }}</small></td>
            <td>{{ song.artist }}<button v-if="song.ownerId" type="button" class="plain link metric-detail identifier"
              title="查看该用户的歌曲" @click="showOwner(song.ownerId)">{{ song.ownerId }}</button></td>
            <td>{{ number.format(song.real.plays) }} / {{ number.format(song.real.likes) }}</td>
            <td>{{ number.format(song.displayed.plays) }} / {{ number.format(song.displayed.likes) }}
              <small v-if="song.adjusted" class="metric-detail">已调整</small></td>
            <td><button type="button" class="plain link" @click="open(song)">调整</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!error && !songs.length" class="empty">{{ loading ? '正在查询…' : '没有符合条件的歌曲。' }}</p>
    <div class="tools">
      <button type="button" class="button" :disabled="loading || page === 0" @click="search(page - 1, false)">上一页</button>
      <span>第 {{ page + 1 }} 页</span>
      <button type="button" class="button" :disabled="loading || !hasMore" @click="search(page + 1, false)">下一页</button>
    </div>
  </section>
  <dialog ref="dialog" class="picker" @cancel="saving && $event.preventDefault()">
    <template v-if="selected">
      <div class="panel-head"><h2>{{ selected.title }}</h2><button class="plain" :disabled="saving" @click="dialog?.close()">关闭</button></div>
      <form class="metric-editor" @submit.prevent="save()">
        <div class="track-upload-meta">
          <label class="field">公开播放量<input v-model.number="plays" type="number" min="0" max="1000000000000" :disabled="saving">
            <small class="quiet">真实播放 {{ number.format(selected.real.plays) }}</small></label>
          <label class="field">公开点赞数<input v-model.number="likes" type="number" min="0" max="1000000000000" :disabled="saving">
            <small class="quiet">真实点赞 {{ number.format(selected.real.likes) }}</small></label>
        </div>
        <label class="field">调整原因<textarea v-model="reason" rows="2" maxlength="240" required :disabled="saving" /></label>
        <p v-if="dialogError" class="error" role="alert">{{ dialogError }}</p>
        <div class="actions">
          <button type="button" class="button" :disabled="saving || !selected.adjusted" @click="save(true)">恢复真实计数</button>
          <button class="button primary" :disabled="saving">{{ saving ? '正在保存…' : '保存调整' }}</button>
        </div>
        <section aria-label="调整记录">
          <h3>调整记录</h3>
          <p v-if="!history.length && !historyLoading" class="quiet">暂无调整记录。</p>
          <ul v-else class="metric-history">
            <li v-for="change in history" :key="change.revision">
              <strong>{{ change.actor }}</strong> <time>{{ time.format(new Date(change.at)) }}</time>
              <p>{{ change.reason }}</p>
              <small>播放 {{ number.format(change.before.plays) }} → {{ number.format(change.after.plays) }} · 点赞 {{ number.format(change.before.likes) }} → {{ number.format(change.after.likes) }}</small>
            </li>
          </ul>
          <div v-if="historyPage || history.length === 20" class="actions">
            <button type="button" class="button" :disabled="historyLoading || historyPage === 0" @click="loadHistory(historyPage - 1)">上一页</button>
            <button type="button" class="button" :disabled="historyLoading || history.length < 20" @click="loadHistory(historyPage + 1)">下一页</button>
          </div>
        </section>
      </form>
    </template>
  </dialog>
</template>

<style scoped>
.metric-detail { display: block; margin-top: 4px; color: var(--quiet); }
.metric-editor { display: grid; gap: 16px; max-height: 68vh; overflow: auto; padding: 16px; }
.metric-history { display: grid; gap: 10px; padding: 0; list-style: none; }
.metric-history li { border-top: 1px solid var(--line); padding-top: 10px; }
.metric-history time, .metric-history small { color: var(--quiet); }
.metric-history p { margin: 4px 0; overflow-wrap: anywhere; }
</style>
