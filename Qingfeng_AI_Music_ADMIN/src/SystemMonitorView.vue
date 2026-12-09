<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'

const labels = { normal: '正常', warning: '关注', critical: '严重', unknown: '未知' } as const
interface Metric {
  label: string
  value: string | null
  detail: string
  observedAt: string | null
  maxAgeSeconds: number
  level: keyof typeof labels
}
interface Section { id: string; title: string; rows: Metric[] }
interface Snapshot { collectedAt: string | null; sections: Section[] }

const snapshot = ref<Snapshot>()
const now = ref(Date.now())
const error = ref('')
const pending = ref(false)
const issuesOnly = ref(false)
let request: AbortController | undefined
let polling: number
let clock: number

async function refresh() {
  if (pending.value) return
  pending.value = true
  const controller = new AbortController()
  request = controller
  const timeout = window.setTimeout(() => controller.abort(), 8000)
  try {
    const res = await fetch('/local-monitor/snapshot', { cache: 'no-store', signal: controller.signal })
    if (!res.ok) throw Error(String(res.status))
    const data: Snapshot = await res.json()
    if (!Array.isArray(data?.sections) || !data.sections.every(s => Array.isArray(s?.rows) && s.rows.every(r => r && typeof r.label === 'string' && Object.hasOwn(labels, r.level)))) throw Error('快照格式异常')
    now.value = Date.now()
    snapshot.value = data
    error.value = ''
  } catch (err) {
    error.value = controller.signal.aborted ? '请求超时' : err instanceof Error ? err.message : '无法连接'
  } finally {
    clearTimeout(timeout)
    pending.value = false
  }
}
onMounted(() => {
  void refresh()
  polling = window.setInterval(refresh, 10000)
  clock = window.setInterval(() => { now.value = Date.now() }, 1000)
})
onUnmounted(() => {
  clearInterval(polling)
  clearInterval(clock)
  request?.abort()
})

const formatTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'America/New_York', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
function observed(iso: string | null | undefined) {
  const time = Date.parse(iso ?? '')
  return Number.isFinite(time) ? formatTime.format(time) : '未采集'
}
const tabs = [
  { id: 'flows', title: '业务链路' }, { id: 'models', title: '模型' },
  { id: 'tasks', title: '任务' }, { id: 'infra', title: '设施' }, { id: 'finance', title: '财务' },
]
const selected = ref('flows')
const showHistory = ref(false)
const clockSkewAllowance = 3000
const staleSnapshot = computed(() => {
  const age = now.value - Date.parse(snapshot.value?.collectedAt ?? '')
  return !Number.isFinite(age) || age < -clockSkewAllowance || age > 30000
})
const priority = { critical: 0, warning: 1, normal: 2, unknown: 3 }
const rows = computed(() => (snapshot.value?.sections ?? []).flatMap(section => section.rows.map(row => {
  const age = now.value - Date.parse(row.observedAt ?? '')
  const future = age < -clockSkewAllowance
  const stale = Number.isFinite(age) && age > row.maxAgeSeconds * 1000
  const historic = row.label.startsWith('历史 · ')
  const unavailable = stale || future || !Number.isFinite(age) || !Number.isFinite(row.maxAgeSeconds)
      || error.value || staleSnapshot.value || row.value == null
  const level = unavailable ? 'unknown' : row.level
  return { ...row, section: section.id, level, historic, stale, future }
})))
const current = computed(() => rows.value.filter(r => !r.historic))
const summary = computed(() => [
  { title: '严重异常', count: current.value.filter(r => r.level === 'critical').length, tone: 'critical' },
  { title: '需要关注', count: current.value.filter(r => r.level === 'warning').length, tone: 'warning' },
  { title: '采样过期', count: current.value.filter(r => r.stale).length, tone: 'warning' },
  { title: '状态未知', count: current.value.filter(r => r.level === 'unknown' && !r.stale).length, tone: 'unknown' },
])
const modelOptions = ['全部', 'GPT', 'BytePlus', 'KIE 主', 'KIE B', 'KIE C', 'ACE']
const model = ref('全部')
const categoryRows = computed(() => rows.value.filter(r => r.section === selected.value &&
  (selected.value !== 'models' || model.value === '全部' ||
   r.label.replace(/^历史 · /, '').startsWith(model.value + ' '))))
const historyCount = computed(() => categoryRows.value.filter(r => r.historic).length)
const alertsByTab = computed(() => {
  const counts: Record<string, number> = {}
  for (const row of current.value) {
    if (row.level === 'critical' || row.level === 'warning') counts[row.section] = (counts[row.section] ?? 0) + 1
  }
  return counts
})
function locate(level: string) {
  const first = current.value.find(row => row.level === level)
  if (first) { select(first.section); issuesOnly.value = true }
}
const flowOrder = ['注册成功率', '登录成功率', '歌词成功率', '音乐成功率', '注册耗时 P95', '登录耗时 P95', '歌词平均耗时', '音乐平均耗时']
function rank(row: typeof rows.value[number]) {
  if (row.level === 'critical' || row.level === 'warning') return priority[row.level]
  if (row.section === 'flows') {
    const index = flowOrder.indexOf(row.label)
    if (index >= 0) return 2 + index
  }
  return 20 + priority[row.level]
}
const visible = computed(() => categoryRows.value.filter(r => r.historic ? showHistory.value : !issuesOnly.value || r.level !== 'normal')
  .sort((a, b) => Number(a.historic) - Number(b.historic) || rank(a) - rank(b)))
function select(id: string) {
  model.value = '全部'
  selected.value = id
  showHistory.value = false
}
</script>

<template>
  <div class="monitor">
    <header class="monitor-head">
      <div><h1>实时系统监控</h1><p>每 10 秒刷新 · 美东时间 · 快照 {{ observed(snapshot?.collectedAt) }}</p></div>
      <button type="button" :disabled="pending" @click="refresh">{{ pending ? '读取中…' : '立即刷新' }}</button>
    </header>
    <p v-if="error" role="alert" class="offline">监控连接异常 · {{ error }}。{{ snapshot ? '下方保留上次快照。' : '等待重新连接。' }}</p>
    <p v-else-if="snapshot && staleSnapshot" role="alert" class="offline">快照时间异常或已超过 30 秒，当前状态未知。</p>
    <div class="summary">
      <component :is="item.count && !staleSnapshot && !error && ['严重异常','需要关注'].includes(item.title) ? 'button' : 'div'" v-for="item in summary" :key="item.title" :class="item.count ? item.tone : ''" @click="['严重异常','需要关注'].includes(item.title) && locate(item.tone)">
        <span>{{ item.title }}</span><strong>{{ current.length && !error && !staleSnapshot ? item.count : '—' }}</strong>
      </component>
    </div>
    <nav class="categories" aria-label="监控分类">
      <button v-for="tab in tabs" :key="tab.id" type="button" :aria-pressed="selected === tab.id" @click="select(tab.id)">{{ tab.title }} <small v-if="alertsByTab[tab.id]" :aria-label="alertsByTab[tab.id] + ' 项异常'">{{ alertsByTab[tab.id] }}</small></button>
    </nav>
    <div class="controls">
      <label v-if="selected === 'models'" class="filter">模型账号
        <select v-model="model"><option v-for="name in modelOptions" :key="name">{{ name }}</option></select>
      </label>
      <label class="filter"><input v-model="issuesOnly" type="checkbox"> 仅看当前异常与未知</label>
      <button v-if="historyCount" type="button" :aria-expanded="showHistory" @click="showHistory = !showHistory">{{ showHistory ? '收起历史核验' : '历史核验' }} ({{ historyCount }})</button>
    </div>
    <section class="metric-section" :aria-label="tabs.find(t => t.id === selected)?.title">
      <p v-if="!visible.length" class="empty">{{ snapshot ? '当前分类或筛选下暂无指标。' : '等待监控快照…' }}</p>
      <div v-for="(row, i) in visible" :key="row.label + i" class="metric" :class="row.level">
        <div class="metric-name"><b>{{ row.label }}</b><small v-if="row.detail">{{ row.detail }}</small></div>
        <strong>{{ row.value ?? '未知' }}</strong>
        <div class="sample"><span class="status">{{ labels[row.level] }}</span><span v-if="row.stale" class="expired">已过期</span><span v-if="row.future" class="expired">时间异常</span><small>{{ observed(row.observedAt) }}</small></div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.monitor { color: #1e293b; display: grid; gap: 16px; min-width: 0; }
.monitor-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.monitor-head h1, .metric-section h3, .monitor-head p { margin: 0; }
.monitor-head p, .metric small, .empty { color: #526479; font-size: .82rem; }
.monitor-head p { margin-top: 6px; }
.summary { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 10px; }
.summary > :is(div, button), .metric-section { background: white; border: 1px solid #d6dfe6; border-radius: 10px; }
.summary > :is(div, button) { padding: 12px 16px; text-align:left; }
.summary strong { display: block; font-size: 1.65rem; font-variant-numeric: tabular-nums; }
.summary span, .filter { font-size: .87rem; }
.filter { display:flex; align-items:center; gap:6px; justify-self:start; }
.filter input { width:auto; margin:0; }
.metric-section { overflow: hidden; }
.metric-section h3 { font-size: 1.05rem; background: #f5f8fa; padding: 13px 16px; }
.metric { display: grid; grid-template-columns: minmax(0,1.5fr) minmax(0,1fr) minmax(110px,.7fr); gap: 12px; align-items:center; border-top:1px solid #e2e8ed; padding:12px 16px; overflow-wrap:anywhere; }
.metric small { display:block; margin-top:3px; font-weight:400; }
.sample { text-align:right; font-variant-numeric:tabular-nums; }
.status, .expired { font-size:.77rem; font-weight:650; }
.normal .status { color:#16704e; }
.critical .status, .summary .critical, .offline { color:#9b2339; }
.metric.critical, .offline { background:#fff0f2; }
.warning .status, .expired, .summary .warning { color:#855200; }
.expired { margin-left:6px; }
.offline, .empty { padding:12px 16px; margin:0; border-radius:8px; }
.categories,.controls { display:flex; align-items:center; gap:8px; flex-wrap:wrap; }
.categories { border-bottom:1px solid #d6dfe6; }
.categories button { padding:8px 10px; border:0; border-radius:0; background:transparent; color:#42526a; }
.categories button[aria-pressed=true] { color:#174b78; box-shadow:inset 0 -3px #196393; font-weight:700; }
.categories small { color:#973b24; font-weight:700; }
.controls select { max-width:100%; width:auto; }
.monitor-head h1 { font-size:clamp(1.45rem, 4vw, 2rem); }
.controls { justify-content:space-between; }
@media(max-width:650px) {
  .summary { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .metric { grid-template-columns:minmax(0,1fr) minmax(0,104px); gap:4px 9px; }
  .metric-name { grid-column:1/-1; }
}
</style>
