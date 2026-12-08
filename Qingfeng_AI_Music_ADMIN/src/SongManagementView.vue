<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RequestError } from './client'
import { slotLabel } from './model'
import { currentTask, downloadManagedSong, managedRecordingPath, managedSongPath, songDownloadPath, songSourceLabels, songStateLabels, songTaskLabels, songTaskErrors } from './song-management'
import type { ManagedSong, ManagedSongDetail, ManagedSongFilters, ManagedSongLyrics, SongCapabilities, SongManagementClient, SongTask, SongTaskKind } from './song-management'
const props = defineProps<{ api: SongManagementClient }>()
const emit = defineEmits<{ expired: [] }>()
const filters = ref<ManagedSongFilters>({ q: '', source: '', status: '' })
const startDate = ref(''), endDate = ref('')
const applied = ref<ManagedSongFilters>({ ...filters.value })
const list = ref<{ items: ManagedSong[]; hasMore: boolean }>({ items: [], hasMore: false })
const page = ref(0), loading = ref(false), opening = ref(false), busy = ref(false)
const detail = ref<ManagedSongDetail>(), recordingId = ref(''), tasks = ref<SongTask[]>([]), lyrics = ref<ManagedSongLyrics>()
const capabilities = ref<SongCapabilities>(), error = ref(''), notice = ref('')
const section = ref<'lyrics' | 'tasks' | 'usage' | 'storage' | 'audit'>('lyrics')
const lyricMode = ref<'plain' | 'timed'>('plain'), currentTime = ref(0), player = ref<HTMLAudioElement>()
const storage = ref<{ audio: string; ossConfigured: boolean; checkedAt: string }>(), audit = ref<Awaited<ReturnType<SongManagementClient['audit']>>>([])
const confirmTiming = ref(false), previewJob = ref<string>()
const sourceOptions = Object.entries(songSourceLabels).map(([value, text]) => ({ value, text }))
const recording = computed(() => detail.value?.recordings.find(row => row.id === recordingId.value))
const selectedTasks = computed(() => tasks.value.filter(task => task.recording === recording.value?.id && task.fingerprint === recording.value?.fingerprint))
const timing = computed(() => currentTask(tasks.value, recording.value, 'TIMELINE'))
const timerActive = computed(() => selectedTasks.value.some(task => ['QUEUED', 'RUNNING', 'WAITING'].includes(task.state)))
const timestamp = (seconds: number) => `${Math.floor(seconds / 60).toString().padStart(2, '0')}:${Math.floor(seconds % 60).toString().padStart(2, '0')}`
const date = (raw: string | null) => raw ? new Date(raw).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false }) : '—'
const size = (bytes: number) => bytes > 0 ? (bytes / 1024 / 1024).toFixed(1) + ' MB' : '—'
const activeLine = computed(() => lyrics.value?.lines.findIndex(line => currentTime.value >= line.start && currentTime.value < line.end) ?? -1)
const canDownload = computed(() => !!capabilities.value?.ready && !!capabilities.value.canDownload)
let listTurn = 0, detailTurn = 0, lyricTurn = 0, poll: ReturnType<typeof setTimeout> | undefined
function fail(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401 || (cause as { status?: number })?.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '操作失败，请重试'
}
async function load(target = 0) {
  const turn = ++listTurn; loading.value = true; error.value = ''
  try { const result = await props.api.list(applied.value, target); if (turn === listTurn) { list.value = result; page.value = target } }
  catch (cause) { if (turn === listTurn) fail(cause) }
  finally { if (turn === listTurn) loading.value = false }
}
function search() {
  applied.value = { ...filters.value,
    ...(startDate.value ? { after: new Date(startDate.value + 'T00:00:00+08:00').toISOString() } : {}),
    ...(endDate.value ? { before: new Date(Date.parse(endDate.value + 'T00:00:00+08:00') + 86400000).toISOString() } : {}) }
  void load()
}
function filterByUser(ownerId: string) {
  filters.value = { q: '', user: ownerId, source: 'WORK', status: '' }
  startDate.value = ''; endDate.value = ''
  search()
}
async function open(song: ManagedSong) {
  const turn = ++detailTurn; opening.value = true; error.value = ''; detail.value = undefined
  tasks.value = []; lyrics.value = undefined; recordingId.value = ''; clearTimeout(poll)
  try {
    const result = await props.api.detail(song)
    if (turn !== detailTurn) return
    detail.value = result; recordingId.value = result.recordings.find(row => row.id === result.song.selectedRecordingId)?.id ?? result.recordings[0]?.id ?? ''; section.value = 'lyrics'
    await refreshTasks(turn)
  } catch (cause) { if (turn === detailTurn) fail(cause) }
  finally { if (turn === detailTurn) opening.value = false }
}
async function refreshTasks(turn = detailTurn) {
  clearTimeout(poll)
  if (!detail.value) return
  const song = detail.value.song
  try {
    const result = await props.api.tasks(song)
    if (turn !== detailTurn) return
    tasks.value = result
    if (timerActive.value) poll = setTimeout(() => void refreshTasks(turn), 3000)
  } catch (cause) { if (turn === detailTurn) fail(cause) }
}
async function loadLyrics(job?: string) {
  const song = detail.value?.song, audio = recording.value, turn = ++lyricTurn
  if (!song || !audio) return
  try {
    const result = await props.api.lyrics(song, audio, job)
    if (turn !== lyricTurn) return
    lyrics.value = result; previewJob.value = job; confirmTiming.value = false
  } catch (cause) { if (turn === lyricTurn) fail(cause) }
}
watch(recordingId, () => { player.value?.pause(); currentTime.value = 0; storage.value = undefined; lyrics.value = undefined; previewJob.value = undefined; confirmTiming.value = false; ++lyricTurn; void loadLyrics(); void refreshTasks() })
async function prepare(kind: SongTaskKind) {
  const song = detail.value?.song, audio = recording.value, turn = detailTurn
  if (!song || !audio || busy.value) return
  if (['SEPARATE', 'TIMELINE'].includes(kind) && !window.confirm(kind === 'SEPARATE'
    ? '为当前录音生成伴奏和人声文件。处理成本由平台承担，不扣创作用户积分。继续处理？'
    : '为当前录音识别歌词时间轴，可能产生平台处理成本。完成后需要试听核对。继续处理？')) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await props.api.prepare(song, audio, kind)
    if (turn !== detailTurn) return
    notice.value = '任务已登记，可离开页面后再查看进度。'; section.value = 'tasks'; await refreshTasks(turn)
  } catch (cause) { if (turn === detailTurn) fail(cause) }
  finally { busy.value = false }
}
async function download(kind: 'MP3' | 'WAV' | 'TIMELINE' | 'COVER', task?: SongTask, vocal = false) {
  const song = detail.value?.song, audio = recording.value
  if (!song || !audio || busy.value) return
  busy.value = true; error.value = ''
  try { await downloadManagedSong(songDownloadPath(song, audio, kind, task, vocal), (kind === 'COVER' ? song.title : audio.title) + (kind === 'TIMELINE' ? '-时间轴歌词.txt' : kind === 'COVER' ? '-封面.jpg' : '.' + kind.toLowerCase())) }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
function native(kind: 'MP3' | 'WAV') { return kind === 'WAV' ? recording.value?.nativeWav : /audio\/(mpeg|mp3)$/.test(recording.value?.contentType ?? '') }
function downloadable(kind: 'MP3' | 'WAV') { return native(kind) || currentTask(tasks.value, recording.value, kind)?.state === 'READY' }
async function formatAction(kind: 'MP3' | 'WAV') {
  if (downloadable(kind)) await download(kind, native(kind) ? undefined : currentTask(tasks.value, recording.value, kind))
  else await prepare(kind)
}
async function inspect() {
  if (!detail.value || !recording.value || busy.value) return
  const turn = detailTurn; busy.value = true; error.value = ''
  try { const result = await props.api.storage(detail.value.song, recording.value); if (turn === detailTurn) storage.value = result }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function retry(task: SongTask) {
  if (!detail.value || !recording.value || busy.value) return
  busy.value = true; error.value = ''
  try { await props.api.retry(detail.value.song, recording.value, task.id); await refreshTasks() }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function reconcile(task: SongTask) {
  if (!detail.value || !recording.value || busy.value) return
  busy.value = true; error.value = ''
  try { await props.api.reconcile(detail.value.song, recording.value, task.id); await refreshTasks() }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function approve() {
  if (!detail.value || !recording.value || !previewJob.value || !confirmTiming.value || busy.value) return
  busy.value = true; error.value = ''
  try { await props.api.approve(detail.value.song, recording.value, previewJob.value); await refreshTasks(); notice.value = '时间轴已核对，可以下载。' }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function showAudit() {
  section.value = 'audit'; if (!detail.value) return
  const turn = detailTurn
  try { const result = await props.api.audit(detail.value.song); if (turn === detailTurn) audit.value = result }
  catch (cause) { fail(cause) }
}
function seek(seconds: number) { if (player.value) player.value.currentTime = seconds }
function closeDetail() { detail.value = undefined; ++detailTurn; ++lyricTurn; clearTimeout(poll); player.value?.pause() }
onMounted(async () => { try { capabilities.value = await props.api.capabilities(); await load() } catch (cause) { fail(cause) } })
onBeforeUnmount(() => { ++listTurn; ++detailTurn; ++lyricTurn; clearTimeout(poll); player.value?.pause() })
</script>

<template>
  <header class="page-head"><div><h1>歌曲管理</h1><p class="quiet">平台歌曲、录音版本与处理文件，集中查看。</p></div><button class="button" :disabled="loading" @click="load(page)">刷新列表</button></header>
  <p v-if="error" class="error" role="alert">{{ error }}</p><p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <p v-if="capabilities && !capabilities.ready" class="error">当前环境尚未完成歌曲管理数据库准备，下载与处理暂不可用。</p>
  <form class="panel sm-filters" @submit.prevent="search">
    <label class="sm-query">搜索歌曲<input v-model="filters.q" type="search" maxlength="320" placeholder="当前或历史歌名、作品／歌曲／录音编号"></label>
    <label class="sm-query">按用户查歌<input v-model="filters.user" type="search" maxlength="320" placeholder="用户编号、艺名、昵称或登录邮箱"></label>
    <label>来源<select v-model="filters.source"><option value="">全部来源</option><option v-for="choice in sourceOptions" :key="choice.value" :value="choice.value">{{ choice.text }}</option></select></label>
    <label>状态<select v-model="filters.status"><option value="">全部有效歌曲</option><option value="PUBLIC">已公开</option><option value="PRIVATE">未公开</option><option value="DELETED">已删除记录</option></select></label>
    <label>起始日期<input v-model="startDate" type="date"></label><label>结束日期<input v-model="endDate" type="date" :min="startDate || undefined"></label>
    <button class="button primary" :disabled="loading">查询</button>
  </form>
  <div class="sm-layout" :class="{ 'sm-has-detail': detail || opening }">
    <section class="panel sm-list" :aria-busy="loading">
      <div class="table-wrap"><table><thead><tr><th>歌曲</th><th>创作用户</th><th>录音 / 时长</th><th>操作</th></tr></thead><tbody>
        <tr v-for="song in list.items" :key="song.source + song.id" :class="{ 'sm-selected': detail?.song.id === song.id && detail.song.source === song.source }">
          <td><div class="sm-song"><img :src="song.cover" alt="" loading="lazy"><div><strong>{{ song.title }}</strong><small>{{ songSourceLabels[song.source] }}<span class="sm-status">{{ song.status === 'PUBLIC' ? '已公开' : song.status === 'DELETED' ? '已删除' : '未公开' }}</span><span v-if="song.awaitingTitle" class="sm-status">待确认歌名</span></small><small class="sm-id">{{ song.id }}</small><small v-if="song.createdAt">创建 {{ date(song.createdAt) }}</small></div></div></td>
          <td>{{ song.artist || '—' }}<small v-if="song.ownerEmail" class="sm-id">{{ song.ownerEmail }}</small><small v-if="song.ownerId" class="sm-id">{{ song.ownerId }}</small><button v-if="song.ownerId" class="plain link" @click="filterByUser(song.ownerId)">只看该用户</button></td>
          <td>{{ song.recordings }}<small class="sm-id">{{ song.duration ? '最长 ' + timestamp(song.duration) : '时长 —' }}</small></td><td><button class="plain link" @click="open(song)">查看</button></td>
        </tr>
        <tr v-if="!list.items.length"><td colspan="4" class="sm-empty">{{ loading ? '正在读取歌曲…' : '没有匹配歌曲，可调整来源、状态或搜索词。' }}</td></tr>
      </tbody></table></div>
      <footer class="sm-pagination"><button class="button" :disabled="page === 0 || loading" @click="load(page - 1)">上一页</button><span>第 {{ page + 1 }} 页</span><button class="button" :disabled="!list.hasMore || loading" @click="load(page + 1)">下一页</button></footer>
    </section>
    <section v-if="opening" class="panel sm-empty" role="status">正在读取歌曲与录音版本…</section>
    <article v-else-if="detail" class="panel sm-detail">
      <header class="sm-detail-head"><img :src="detail.song.cover" alt=""><div><p class="quiet">{{ songSourceLabels[detail.song.source] }}</p><h2>{{ recording?.title || detail.song.title }}</h2><p v-if="detail.song.artist">{{ detail.song.artist }}</p><small class="sm-id">歌曲编号 {{ detail.song.id }}</small><small v-if="detail.song.ownerId" class="sm-id">用户编号 {{ detail.song.ownerId }}</small></div><button class="plain" aria-label="关闭歌曲详情" @click="closeDetail">关闭</button></header>
      <p class="quiet sm-created">创建于 {{ date(detail.song.createdAt) }}</p>
      <label v-if="detail.recordings.length" class="sm-recording">录音版本<select v-model="recordingId"><option v-for="audio in detail.recordings" :key="audio.id" :value="audio.id">{{ audio.version ? 'v' + audio.version + ' · ' : '' }}{{ audio.title }} · {{ date(audio.createdAt) }} · {{ audio.id.slice(0, 8) }}</option></select></label>
      <p v-else class="sm-empty">{{ detail.song.status === 'DELETED' ? '歌曲已删除，管理记录保留。' : '这首歌暂无可用录音。' }}</p>
      <template v-if="recording">
        <div class="sm-audio-meta"><span>{{ recording.nativeWav ? '原生 WAV' : recording.contentType === 'audio/mpeg' ? 'MP3' : recording.contentType }}</span><span>{{ size(recording.bytes) }}</span><span v-if="recording.duration">{{ timestamp(recording.duration) }}</span><small class="sm-id">录音 {{ recording.id }}</small></div>
        <audio ref="player" :key="recording.id" :src="recording.audio" controls preload="none" @timeupdate="currentTime = ($event.target as HTMLAudioElement).currentTime" @error="error = '录音暂时无法播放，可在资源检查中核对音频状态。'" />
        <div class="sm-actions">
          <button v-for="kind in (['MP3', 'WAV'] as const)" :key="kind" class="button" :disabled="busy || !(downloadable(kind) ? canDownload : capabilities?.canProcess && capabilities.conversion) || currentTask(tasks, recording, kind)?.state === 'RUNNING' || currentTask(tasks, recording, kind)?.state === 'QUEUED'" @click="formatAction(kind)">{{ downloadable(kind) ? '下载 ' + kind : currentTask(tasks, recording, kind) && ['RUNNING', 'QUEUED'].includes(currentTask(tasks, recording, kind)!.state) ? kind + ' 准备中' : '准备 ' + kind }}</button>
          <button class="button" :disabled="busy || !canDownload || !(lyrics?.status === 'READY' && lyrics.lines.length && !previewJob || timing?.state === 'READY')" @click="download('TIMELINE', timing?.state === 'READY' ? timing : undefined)">下载时间轴 TXT</button>
          <button class="button" :disabled="busy || !capabilities?.canProcess || !capabilities.separation || !!currentTask(tasks, recording, 'SEPARATE')" @click="prepare('SEPARATE')">分离伴奏 / 人声</button>
        </div>
        <p v-if="!recording.nativeWav" class="quiet sm-format-note">WAV 将由当前录音转换，转换不会提升原音质。</p>
        <nav class="sm-tabs" aria-label="歌曲详情"><button :class="{ active: section === 'lyrics' }" @click="section = 'lyrics'">歌词</button><button :class="{ active: section === 'tasks' }" @click="section = 'tasks'; refreshTasks()">处理任务<span v-if="selectedTasks.length"> {{ selectedTasks.length }}</span></button><button :class="{ active: section === 'usage' }" @click="section = 'usage'">使用位置</button><button :class="{ active: section === 'storage' }" @click="section = 'storage'">资源检查</button><button :class="{ active: section === 'audit' }" @click="showAudit">操作记录</button></nav>
        <section v-if="section === 'lyrics'" class="sm-tab-content">
          <div class="sm-subtools"><div class="segmented"><button :class="{ active: lyricMode === 'plain' }" @click="lyricMode = 'plain'">纯文本</button><button :class="{ active: lyricMode === 'timed' }" @click="lyricMode = 'timed'">时间轴</button></div><button v-if="capabilities?.canProcess && capabilities.timing" class="plain link" :disabled="busy || !!timing" @click="prepare('TIMELINE')">准备时间轴</button></div>
          <p class="quiet">{{ lyrics?.textSource }}</p>
          <pre v-if="lyricMode === 'plain'" class="sm-lyrics">{{ lyrics?.text || '暂无纯文本歌词。' }}</pre>
          <ol v-else-if="lyrics?.lines.length" class="sm-timeline"><li v-for="(line, index) in lyrics.lines" :key="index" :class="{ active: index === activeLine }"><button @click="seek(line.start)"><time>{{ timestamp(line.start) }}</time><span>{{ line.text }}</span></button></li></ol>
          <p v-else class="sm-empty">当前录音暂无时间轴，可准备后核对；纯音乐可保留无歌词状态。</p>
          <template v-if="previewJob && tasks.find(task => task.id === previewJob)?.state === 'REVIEW'"><label class="sm-approval"><input v-model="confirmTiming" type="checkbox">已试听并核对当前录音的歌词与时间轴</label><button class="button primary" :disabled="busy || !confirmTiming || !capabilities?.canProcess" @click="approve">确认时间轴可下载</button></template>
        </section>
        <section v-else-if="section === 'tasks'" class="sm-tab-content"><div class="sm-subtools"><p class="quiet">任务完成后可下载，关闭页面不影响处理。</p><button class="plain link" @click="refreshTasks()">刷新状态</button></div><p v-if="!selectedTasks.length" class="sm-empty">当前录音暂无处理任务。</p>
          <div v-for="task in selectedTasks" :key="task.id" class="sm-task"><div><strong>{{ songTaskLabels[task.kind] }}</strong><span :class="['sm-state', task.state.toLowerCase()]">{{ songStateLabels[task.state] }}</span></div><small class="quiet">{{ task.actorName }} · {{ date(task.createdAt) }}</small><p v-if="task.error" class="sm-task-error">{{ task.state === 'UNKNOWN' ? '处理结果尚未确认，请联系管理员核对；系统不会自动重新提交。' : songTaskErrors[task.error] || '处理未完成，可核对服务和资源后重试。' }}</p>
            <div v-if="task.state === 'READY' && task.kind === 'SEPARATE'" class="sm-stem-previews"><label>伴奏试听<audio controls preload="none" :src="'/api/admin' + managedRecordingPath(detail.song, recording) + '/tasks/' + task.id + '/download?preview=true'" /></label><label>人声试听<audio controls preload="none" :src="'/api/admin' + managedRecordingPath(detail.song, recording) + '/tasks/' + task.id + '/download?preview=true&vocal=true'" /></label></div><div class="sm-actions"><button v-if="task.state === 'UNKNOWN' && task.kind === 'TIMELINE' && capabilities?.canProcess" class="button" :disabled="busy" @click="reconcile(task)">核对识别结果</button><button v-if="task.state === 'FAILED' && capabilities?.canProcess" class="button" :disabled="busy" @click="retry(task)">重试</button><button v-if="task.kind === 'TIMELINE' && ['REVIEW', 'READY'].includes(task.state)" class="button" @click="loadLyrics(task.id); lyricMode = 'timed'; section = 'lyrics'">查看时间轴</button><template v-if="task.state === 'READY' && task.kind === 'SEPARATE'"><button class="button" :disabled="busy || !canDownload" @click="download('WAV', task)">下载伴奏 WAV</button><button class="button" :disabled="busy || !canDownload" @click="download('WAV', task, true)">下载人声 WAV</button></template><button v-else-if="task.state === 'READY' && (task.kind === 'MP3' || task.kind === 'WAV')" class="button" :disabled="busy || !canDownload" @click="download(task.kind, task)">下载 {{ task.kind }}</button></div>
          </div>
        </section>
        <section v-else-if="section === 'usage'" class="sm-tab-content"><h3>栏目使用</h3><p v-if="!detail.usage.length" class="quiet">暂无栏目引用。</p><p v-for="usage in detail.usage" :key="usage.placement">{{ slotLabel(usage.placement) }} <span class="quiet">{{ usage.published ? '已发布' : '' }} {{ usage.draft ? '草稿中引用' : '' }}</span></p><h3>关联发行</h3><p v-if="!detail.distributions.length" class="quiet">暂无关联申请。</p><p v-for="order in detail.distributions" :key="order.id"><a :href="'#distribution?order=' + order.id">查看发行申请 {{ order.id.slice(0, 8) }}</a></p><p class="quiet">栏目封面、名称与上下架继续通过对应栏目的草稿和正式发布操作生效。</p></section>
        <section v-else-if="section === 'storage'" class="sm-tab-content"><h3>当前录音与封面</h3><p v-if="detail.song.source === 'UPLOAD' && capabilities?.canEdit"><a class="link" :href="'#song-library?song=' + encodeURIComponent(detail.song.id)">编辑素材封面与歌词</a><small class="quiet"> · 保存前会确认已发布栏目的影响范围。</small></p><div class="sm-actions"><button class="button" :disabled="busy" @click="inspect">检查音频资源</button><button class="button" :disabled="busy || !canDownload" @click="download('COVER')">下载封面</button></div><p v-if="storage">音频：{{ ({ AVAILABLE: '可读取', MISSING: '文件不存在', UNAVAILABLE: '暂时无法核验' } as Record<string, string>)[storage.audio] || storage.audio }}<small class="quiet"> · {{ date(storage.checkedAt) }}</small></p><p class="quiet">生成文件与当前录音分别保存，处理不会覆盖原录音。</p></section>
        <section v-else class="sm-tab-content"><p v-if="!audit.length" class="quiet">暂无操作记录。</p><p v-for="(entry, index) in audit" :key="index"><strong>{{ entry.actor_name }}</strong> {{ entry.action.startsWith('DOWNLOAD') ? '下载文件' : entry.action.startsWith('APPROVE') ? '核对时间轴' : entry.action.startsWith('RETRY') ? '重试处理' : '发起处理' }}<small class="quiet"> · {{ date(entry.occurred_at) }}</small></p></section>
      </template>
    </article>
  </div>
</template>

<style scoped>
.sm-filters{display:flex;align-items:end;gap:14px;flex-wrap:wrap;padding:20px;margin-bottom:24px}.sm-filters label,.sm-recording{display:grid;gap:7px;font-size:14px;color:#565c59}.sm-filters input,.sm-filters select,.sm-recording select{min-height:42px;border:1px solid #ddd5ce;border-radius:7px;padding:8px 10px;background:#fff;color:#252925;font:inherit}.sm-query{flex:1;min-width:240px}.sm-layout{display:grid;gap:24px;align-items:start}.sm-has-detail{grid-template-columns:minmax(440px,1fr) minmax(480px,1.12fr)}.sm-list{overflow:hidden}.sm-list table{width:100%}.sm-list th{font-size:13px;color:#666;text-align:left;white-space:nowrap}.sm-list td{vertical-align:middle}.sm-selected{background:#fcf0eb}.sm-song{display:flex;gap:12px;align-items:center}.sm-song img{width:52px;height:52px;object-fit:cover;border-radius:6px;background:#f0efeb}.sm-song strong{display:block;max-width:240px;overflow-wrap:anywhere}.sm-song small,.sm-id{display:block;margin-top:5px;color:#777;font-size:12px;overflow-wrap:anywhere}.sm-status{margin-left:10px;color:#a64d37}.sm-pagination{display:flex;gap:14px;align-items:center;justify-content:center;padding:18px;border-top:1px solid #eee9e3;font-size:13px}.sm-detail{padding:24px;min-width:0}.sm-detail-head{display:flex;gap:16px;align-items:start}.sm-detail-head>img{width:96px;height:96px;object-fit:cover;border-radius:8px}.sm-detail-head>div{flex:1;min-width:0}.sm-detail-head h2{font-size:24px;line-height:1.3;margin:4px 0 8px;overflow-wrap:anywhere}.sm-detail-head p{margin:0}.sm-created{font-size:12px;margin:17px 0}.sm-recording select{width:100%;max-width:100%;text-overflow:ellipsis}.sm-audio-meta{display:flex;gap:12px;flex-wrap:wrap;align-items:center;margin:16px 0 10px;font-size:12px;color:#666}.sm-audio-meta .sm-id{width:100%;margin:0}audio{width:100%;height:42px}.sm-actions{display:flex;gap:8px;flex-wrap:wrap;margin-top:14px}.sm-actions .button{padding:9px 13px;font-size:13px;min-height:38px}.sm-format-note{font-size:12px;margin-bottom:0}.sm-tabs{display:flex;gap:2px;border-bottom:1px solid #e6e0d9;margin-top:24px;overflow-x:auto}.sm-tabs button{border:0;border-bottom:3px solid transparent;background:transparent;padding:13px 11px;color:#666;white-space:nowrap;cursor:pointer;font:inherit;font-size:14px}.sm-tabs button.active{color:#ba3a27;border-bottom-color:#ca402a;font-weight:600}.sm-tab-content{padding:18px 0 0;min-height:200px}.sm-tab-content h3{font-size:15px;margin:12px 0}.sm-subtools{display:flex;align-items:center;justify-content:space-between;gap:12px}.sm-subtools p{font-size:12px}.sm-lyrics{white-space:pre-wrap;overflow-wrap:anywhere;font:inherit;line-height:1.9;margin:20px 0;max-height:460px;overflow-y:auto}.sm-empty{padding:32px 18px;color:#777;text-align:center;font-size:14px}.sm-timeline{list-style:none;padding:0;max-height:460px;overflow-y:auto}.sm-timeline button{display:flex;gap:16px;width:100%;padding:10px;border:0;background:transparent;text-align:left;font:inherit;cursor:pointer;line-height:1.6}.sm-timeline time{color:#777;font-size:12px;min-width:42px}.sm-timeline .active button{background:#fbedE7;color:#b53624;border-radius:6px}.sm-task{border-bottom:1px solid #eee8e1;padding:16px 0}.sm-task>div:first-child{display:flex;justify-content:space-between;gap:12px}.sm-task>small{display:block;margin-top:7px}.sm-state{font-size:12px;color:#777}.sm-state.ready{color:#317746}.sm-state.failed,.sm-state.unknown{color:#b0412e}.sm-stem-previews{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin-top:14px}.sm-stem-previews label{font-size:12px;color:#666}.sm-stem-previews audio{margin-top:6px}.sm-task-error{font-size:13px;line-height:1.6;color:#9b402e}.sm-approval{display:flex;align-items:center;gap:8px;margin:18px 0;font-size:13px}.sm-tabs button:focus-visible,.sm-timeline button:focus-visible{outline:2px solid #bd3b29;outline-offset:2px}@media(max-width:1450px){.sm-has-detail{grid-template-columns:1fr}.sm-detail{order:-1}}@media(max-width:680px){.sm-filters{padding:16px;gap:10px}.sm-query{min-width:100%}.sm-filters label:not(.sm-query){flex:1;min-width:130px}.sm-detail{padding:16px}.sm-detail-head>img{width:68px;height:68px}.sm-detail-head h2{font-size:20px}.sm-song img{width:40px;height:40px}.sm-id{font-size:11px}.sm-tabs button{padding:12px 8px}.sm-list td,.sm-list th{padding:10px}.sm-detail-head .plain{font-size:12px}}
</style>
