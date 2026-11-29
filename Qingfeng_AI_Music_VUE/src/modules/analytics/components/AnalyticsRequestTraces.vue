<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { ApiError } from '../../../shared/http/api-client'
import { fetchTrace, fetchTraces, fetchTraceMetrics, type TraceList, type TraceRecord, type TraceSpan } from '../api/traces'
import TraceSpanNode, { type SpanNode } from './TraceSpanNode.vue'

const props = defineProps<{ userId: string; selection: number }>()
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
const userId = ref(''), route = ref(''), status = ref(''), minDuration = ref(''), from = ref(''), to = ref('')
const positions = ref<string[]>([''])
const metricWindow = ref(900), metricsError = ref('')
const metricVersion = ref(''), metricInstance = ref('')
const page = ref(1), result = ref<TraceList | null>(null), loading = ref(false), error = ref('')
const children = ref<TraceRecord[]>([])
const spanCursor = ref(''), spanLoading = ref(false)
const selected = ref<TraceRecord | null>(null), detailLoading = ref(false), detailError = ref('')
let listTurn = 0, detailTurn = 0, metricsTurn = 0
function buildParams(): URLSearchParams {
  const p = new URLSearchParams({ page: String(page.value), size: '20' })
  const cursor = positions.value[page.value - 1]
  if (cursor) p.set('cursor', cursor)
  for (const [key, value] of Object.entries({ userId: userId.value.trim(), route: route.value.trim(), status: status.value.trim(), minDurationMs: minDuration.value })) if (value) p.set(key, value)
  if (from.value) p.set('from', new Date(from.value).toISOString())
  if (to.value) p.set('to', new Date(to.value).toISOString())
  return p
}
async function load(reset = false) {
  if (reset) { page.value = 1; positions.value = [''] }
  const turn = ++listTurn; ++detailTurn; ++metricsTurn
  loading.value = true; error.value = ''; selected.value = null; children.value = []; result.value = null; detailLoading.value = false; detailError.value = ''; spanLoading.value = false; spanCursor.value = ''
  try {
    const data = await fetchTraces(buildParams())
    if (turn !== listTurn) return
    if (data.allowed !== true || !Array.isArray(data.traces) || typeof data.enabled !== 'boolean') throw new Error('invalid')
    result.value = data
    if (data.backend === 'opensearch') void loadMetrics()
  } catch (e) {
    if (turn === listTurn) error.value = e instanceof ApiError && e.status === 403 ? tr('无权查看请求追踪。', 'You do not have access to request traces.') : tr('请求追踪加载失败，请重试。', 'Could not load traces. Please retry.')
  } finally { if (turn === listTurn) loading.value = false }
}
watch(() => props.selection, () => { userId.value = props.userId; void load(true) })
async function show(id: string, requestSpanId = '') {
  const turn = ++detailTurn; spanCursor.value = ''; spanLoading.value = false; selected.value = null; children.value = []; detailError.value = ''; detailLoading.value = true
  try {
    const data = await fetchTrace(id, '', requestSpanId)
    if (turn !== detailTurn) return
    if (!data.allowed || !data.trace) throw new Error('missing')
    selected.value = data.trace
    spanCursor.value = data.nextSpanCursor ?? ''
    children.value = Array.isArray(data.children) ? data.children : []
  } catch { if (turn === detailTurn) detailError.value = tr('追踪详情不可用，可能已过期或未采集。', 'Trace details are unavailable, expired or not collected.') }
  finally { if (turn === detailTurn) detailLoading.value = false }
}
async function moreSpans() {
  if (!selected.value || !spanCursor.value || spanLoading.value) return
  const turn = detailTurn, id = selected.value.traceId
  spanLoading.value = true
  try {
    const data = await fetchTrace(id, spanCursor.value, selected.value.requestSpanId)
    if (turn !== detailTurn || !selected.value) return
    if (!data.allowed || !data.trace) throw new Error('Unavailable')
    const spans = new Map((selected.value.spans ?? []).map(span => [span.id, span]))
    for (const span of data.trace.spans ?? []) spans.set(span.id, span)
    selected.value.spans = [...spans.values()]
    spanCursor.value = data.nextSpanCursor ?? ''
  } catch { if (turn === detailTurn) detailError.value = tr('更多步骤加载失败，请重试。', 'More steps could not be loaded. Please retry.') }
  finally { if (turn === detailTurn) spanLoading.value = false }
}
function spanNodes(trace: TraceRecord | null): SpanNode[] {
  const spans: TraceSpan[] = Array.isArray(trace?.spans) ? trace.spans : []
  const byId = new Map<string, SpanNode>(), roots: SpanNode[] = []
  for (const span of spans) if (span.id && !byId.has(span.id)) byId.set(span.id, { span, children: [] })
  for (const node of byId.values()) {
    let ancestor = node.span.parentId, cyclic = false
    const visited = new Set([node.span.id])
    while (ancestor && byId.has(ancestor)) {
      if (visited.has(ancestor)) { cyclic = true; break }
      visited.add(ancestor); ancestor = byId.get(ancestor)!.span.parentId
    }
    const parent = node.span.parentId ? byId.get(node.span.parentId) : undefined
    if (parent && !cyclic) parent.children.push(node); else roots.push(node)
  }
  return roots
}
const nodes = computed(() => spanNodes(selected.value))
const standard = computed(() => result.value?.backend === 'opensearch')
async function loadMetrics() {
  const turn = ++metricsTurn
  metricsError.value = ''; if (result.value) result.value.metrics = null
  try { const data = await fetchTraceMetrics(metricWindow.value, metricVersion.value.trim(), metricInstance.value.trim()); if (turn === metricsTurn && result.value) result.value.metrics = data.metrics }
  catch { if (turn === metricsTurn) metricsError.value = tr('稳定性指标暂不可用。', 'Stability metrics are unavailable.') }
}
const canNext = computed(() => !!result.value && (standard.value ? !!result.value.cursor : page.value * result.value.size < result.value.total))
function move(step: number) { if (standard.value && step > 0 && result.value?.cursor) positions.value[page.value] = result.value.cursor; page.value = Math.max(1, page.value + step); void load() }
function percentile(value: number | null | undefined) { return value == null ? '—' : value < 0 ? '>60,000 ms' : `${standard.value ? '≈' : '≤'}${value.toLocaleString(locale.value, { maximumFractionDigits: 3 })} ms` }
function when(value: string) { const d = new Date(value); return Number.isNaN(d.getTime()) ? '—' : d.toLocaleString(locale.value, { hour12: false }) }
</script>
<template>
  <div class="traces">
    <p v-if="standard">{{ tr('授权用户的请求明细保留24小时，可跨实例关联后台任务。稳定性指标独立统计全部业务 API，保留30天；采集缺失会单独标记。', 'Authorized request details are retained for 24 hours, including linked jobs across instances. Separate stability metrics cover all business APIs for 30 days; collection gaps are marked.') }}</p>
    <p v-else>{{ tr('明细仅覆盖当前进程中获得授权的同步 HTTP 处理及 JDBC 调用，并非所有浏览器请求；部分一键创作任务在同进程关联，其他异步任务和 SSE 最终状态尚未完整关联；外部调用仅覆盖部分歌词和音乐服务。SQL 显示操作、匿名指纹及可定位的项目调用位置，不显示 SQL 原文和参数；指纹会在进程重启后变化。明细可能缺失，并行步骤耗时不能直接相加。', 'Details cover authorized synchronous HTTP processing and JDBC calls in this process only, not all browser requests. Some quick-creation jobs are linked in the same process; other asynchronous jobs and final SSE outcomes are not fully linked; external call coverage is limited to some lyrics and music services. SQL shows operation, anonymous fingerprint and application call site when available, without query text or parameters; fingerprints change after restart. Details may be missing; parallel durations cannot be added directly.') }}</p>
    <form class="filters" @submit.prevent="load(true)">
      <label>{{ tr('用户 ID', 'User ID') }}<input v-model="userId" autocomplete="off"></label>
      <label>{{ tr('接口', 'Route') }}<input v-model="route" autocomplete="off"></label>
      <label>{{ tr('状态码', 'Status') }}<input v-model="status" inputmode="numeric"></label>
      <label>{{ tr('最低耗时（毫秒）', 'Minimum duration (ms)') }}<input v-model="minDuration" type="number" min="0"></label>
      <label>{{ tr('开始时间', 'From') }}<input v-model="from" type="datetime-local"></label>
      <label>{{ tr('结束时间', 'To') }}<input v-model="to" type="datetime-local"></label>
      <button type="submit" :disabled="loading">{{ tr('查询', 'Search') }}</button>
    </form>
    <p v-if="loading" role="status">{{ tr('正在加载请求追踪…', 'Loading traces…') }}</p>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <template v-else-if="result">
      <p v-if="!result.enabled" role="status">{{ tr('请求追踪当前未启用。', 'Request tracing is disabled.') }}</p>
      <template v-else>
        <form v-if="standard" class="filters" @submit.prevent="loadMetrics">
          <label>{{ tr('统计窗口', 'Window') }}<select v-model="metricWindow"><option :value="900">15 min</option><option :value="3600">1 h</option><option :value="86400">24 h</option><option :value="604800">7 d</option><option :value="2592000">30 d</option></select></label>
          <label>{{ tr('版本（全部可留空）', 'Version (blank for all)') }}<input v-model="metricVersion" maxlength="160"></label>
          <label>{{ tr('实例（全部可留空）', 'Instance (blank for all)') }}<input v-model="metricInstance" maxlength="160"></label>
          <button type="submit">{{ tr('更新稳定性指标', 'Update stability metrics') }}</button>
        </form>
        <div v-if="result.metrics" class="metrics">
          <strong>{{ standard ? tr('服务稳定性', 'Service stability') : tr('服务稳定性（本进程）', 'Service stability (this process)') }}</strong>
          <p v-if="!standard">{{ tr('仅覆盖本进程启用追踪后的同步 API 请求；不含静态资源、追踪接口及异步最终状态。数据在内存中，重启后清零。耗时分位数为分桶上界估计。', 'Covers synchronous API requests in this process since tracing was enabled, excluding static assets, tracing endpoints and asynchronous outcomes. In-memory data resets on restart. Latency percentiles are bucket upper-bound estimates.') }}</p>
          <p v-if="standard">{{ result.metrics.service }} / {{ result.metrics.environment }} · {{ tr('采集通道', 'Collection pipeline') }}: {{ result.metrics.pipelineUp === 1 ? tr('可用', 'Available') : tr('状态未确认或不可用', 'Unverified or unavailable') }} · {{ tr('窗口指标依据抓取数据估算；通道可用不代表明细完整。', 'Window metrics are estimated from scraped data; pipeline availability does not prove trace completeness.') }}</p>
          <p v-if="standard">{{ tr('窗口内发现采集通道中断', 'Pipeline outage observed in window') }}: {{ result.metrics.pipelineOutage == null ? '—' : result.metrics.pipelineOutage > 0 ? tr('是', 'Yes') : tr('未发现', 'Not observed') }} · {{ tr('积压批次', 'Queued batches') }}: {{ result.metrics.queuedBatches ?? '—' }} · {{ tr('发送失败／拒收记录', 'Failed sends / refused records') }}: {{ result.metrics.exportFailures ?? '—' }} / {{ result.metrics.refusedSpans ?? '—' }} · {{ tr('存储访问失败', 'Storage access failures') }}: {{ result.metrics.backendFailures ?? '—' }}. {{ tr('重试和拒收数不能直接当作最终丢失数。', 'Retries and refused records do not equal final data loss.') }}</p>
          <div class="metric-values">
            <span>{{ tr('开始', 'Since') }}: {{ when(result.metrics.startedAt) }}</span>
            <span>{{ standard ? tr('请求（窗口估算）', 'Requests (window estimate)') : tr('请求', 'Requests') }}: {{ result.metrics.requests ?? '—' }}</span>
            <span>{{ tr('错误（5xx / 异常）', 'Errors (5xx / exceptions)') }}: {{ result.metrics.errors ?? '—' }}</span>
            <span>{{ tr('错误率', 'Error rate') }}: {{ result.metrics.requests && result.metrics.errors != null ? (result.metrics.errors * 100 / result.metrics.requests).toFixed(2) + '%' : '—' }}</span>
            <span>P50: {{ result.metrics.requests ? percentile(result.metrics.p50Ms) : '—' }}</span><span>P95: {{ result.metrics.requests ? percentile(result.metrics.p95Ms) : '—' }}</span><span>P99: {{ result.metrics.requests ? percentile(result.metrics.p99Ms) : '—' }}</span>
            <span v-if="!standard">{{ tr('聚合溢出', 'Aggregate overflow') }}: {{ result.metrics.overflowRequests }}</span>
          </div>
        </div>
        <p v-else>{{ tr('稳定性聚合数据不可用。', 'Stability metrics are unavailable.') }}</p>
        <p v-if="metricsError" role="status">{{ metricsError }}</p>
        <p v-if="result.dropped == null">{{ tr('采集完整性尚未确认，不能将无明细视为无请求。', 'Collection completeness is unverified; missing details do not mean no requests.') }}</p>
        <p v-else>{{ tr('采集丢弃数', 'Dropped records') }}: {{ result.dropped }} · {{ tr('数据可能不完整。', 'Data may be incomplete.') }}</p>
        <p v-if="!result.traces.length">{{ tr('没有符合条件的追踪记录；这不代表没有请求。', 'No matching trace records; this does not mean there were no requests.') }}</p>
        <div v-else class="table-scroll"><table><thead><tr><th>{{ tr('时间', 'Time') }}</th><th>{{ tr('用户 ID', 'User ID') }}</th><th>{{ tr('请求', 'Request') }}</th><th>{{ tr('状态', 'Status') }}</th><th>{{ tr('耗时', 'Duration') }}</th><th>{{ tr('详情', 'Details') }}</th></tr></thead><tbody>
          <tr v-for="trace in result.traces" :key="trace.traceId + (trace.requestSpanId || '')"><td>{{ when(trace.startedAt) }}</td><td>{{ trace.userId || '—' }}</td><td>{{ trace.method }} {{ trace.route }}</td><td>{{ trace.status }}</td><td>{{ trace.durationMs }} ms</td><td><button type="button" @click="show(trace.traceId, trace.requestSpanId)">{{ tr('展开', 'Open') }}</button></td></tr>
        </tbody></table></div>
        <div class="pages"><button type="button" :disabled="page <= 1" @click="move(-1)">{{ tr('上一页', 'Previous') }}</button><span>{{ page }} · {{ tr('共', 'Total') }} {{ result.total }}</span><button type="button" :disabled="!canNext" @click="move(1)">{{ tr('下一页', 'Next') }}</button></div>
      </template>
    </template>
    <p v-if="detailLoading" role="status">{{ tr('正在加载详情…', 'Loading details…') }}</p><p v-if="detailError" role="alert">{{ detailError }}</p>
    <div v-if="selected" class="detail"><strong>{{ selected.method }} {{ selected.route }} · {{ selected.durationMs }} ms</strong><p>{{ tr('追踪编号', 'Trace ID') }}: {{ selected.traceId }}</p><p v-if="standard">{{ tr('步骤按查询快照分页，后台任务或尚在入库的步骤可刷新后查看；完整性尚未确认。', 'Steps are paginated from a query snapshot. Refresh for new background or delayed steps; completeness is unverified.') }} <button type="button" @click="show(selected.traceId, selected.requestSpanId)">{{ tr('刷新步骤', 'Refresh steps') }}</button></p><p v-if="!nodes.length">{{ tr('没有可用的步骤明细，不代表没有 SQL 调用。', 'No step details are available; this does not mean there were no SQL calls.') }}</p><p v-if="standard && selected.requestScopeConfirmed === false">{{ tr('旧记录没有请求边界标记，步骤按整条追踪展示。', 'Older records have no request boundary; steps cover the whole trace.') }}</p><ul v-if="nodes.length"><TraceSpanNode v-for="node in nodes" :key="node.span.id" :node="node" /></ul><button v-if="spanCursor" type="button" :disabled="spanLoading" @click="moreSpans">{{ tr('加载更多步骤', 'Load more steps') }}</button>
      <p v-if="children.length">{{ tr('关联异步任务（同进程尽力采集，可能缺失；不计入请求总数）', 'Associated asynchronous jobs (best effort in this process; may be missing; excluded from request totals)') }}</p>
      <details v-for="child in children" :key="child.traceId"><summary>{{ child.route }} · {{ when(child.startedAt) }} · {{ child.durationMs }} ms</summary><p v-if="!spanNodes(child).length">{{ tr('没有可用的步骤明细。', 'No step details are available.') }}</p><ul v-else><TraceSpanNode v-for="node in spanNodes(child)" :key="node.span.id" :node="node" /></ul></details>
    </div>
  </div>
</template>
<style scoped>
.metrics { border: 1px solid #f0e5e0; border-radius: 12px; padding: 14px; margin-top: 14px; background: #fffaf8; } .metric-values { display: flex; flex-wrap: wrap; gap: 10px 18px; }
.traces { color: #493a35; font-size: 13px; } p { color: #82736e; line-height: 1.6; } .filters { display: flex; flex-wrap: wrap; align-items: end; gap: 10px; } label { display: grid; gap: 4px; color: #7d6f69; font-size: 12px; } input, button { border: 1px solid #f0e1dc; border-radius: 8px; background: #fff; padding: 7px 9px; color: inherit; font: inherit; } button { cursor: pointer; } button:disabled { opacity: .5; cursor: default; } .table-scroll { overflow-x: auto; } table { border-collapse: collapse; width: 100%; } th, td { text-align: left; padding: 10px; border-bottom: 1px solid #f0e5e0; white-space: nowrap; } .pages { display: flex; gap: 12px; align-items: center; margin-top: 12px; } .detail { padding: 15px; margin-top: 15px; background: #fffaf8; border: 1px solid #f0e5e0; border-radius: 12px; overflow-wrap: anywhere; } .detail ul { padding-left: 20px; }
</style>
