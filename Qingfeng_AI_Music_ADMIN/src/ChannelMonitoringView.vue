<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { RequestError } from './client'
import type { ChannelSnapshot } from './model'

type Row = ChannelSnapshot['metrics'][number]
const props = defineProps<{ read: () => Promise<ChannelSnapshot> }>()
const emit = defineEmits<{ expired: [] }>()
const snapshot = ref<ChannelSnapshot>()
const filter = ref('')
const loading = ref(false)
const error = ref('')
const now = ref(Date.now())
let timer: ReturnType<typeof setInterval> | undefined

const channelNames: Record<string, string> = {
  'kie-primary': 'KIE 音乐 · 主账号', 'kie-b': 'KIE 音乐 · 账号 B', 'kie-c': 'KIE 音乐 · 账号 C',
  'google-login': '谷歌登录', logto: 'Logto 登录', 'native-login': '邮箱及短信验证码',
  email: '验证码邮件', 'sms-cn': '中国大陆短信', 'sms-gb': '英国短信', 'sms-international': '国际短信（全部地区）',
  gpt: 'GPT 歌词', dola: '豆包 Seed 歌词', gemini: '谷歌 Gemini', ark: '火山方舟', qwen: '通义千问',
  stripe: 'Stripe 支付', paypal: 'PayPal 支付', airwallex: '空中云汇',
  'aliyun-review': '阿里云内容审核', oss: '阿里云对象存储', cdn: '内容分发 CDN', esa: '阿里云 ESA',
  youtube: 'YouTube 发布', wechat: '微信公众号', redis: '应用 Redis', mysql: 'MySQL 数据库',
  alb: '负载均衡', rabbitmq: '消息队列', qdrant: '向量数据库',
  'api-a': '服务器 A · 网站接口', 'api-b': '服务器 B · 网站接口', 'worker-b': '服务器 B · 音乐生成任务',
}
const metricNames: Record<string, string> = {
  credit_balance: '剩余积分', prepaid_balance: '预付余额', quota_remaining: '剩余可用额度',
  package_remaining: '套餐余量', traffic_remaining: '剩余流量', available: '可结算余额',
  available_minor: '可结算余额', concurrency_limit: '并发任务上限', create_limit_10s: '每 10 秒创建上限',
  query_limit_rps: '每秒查询上限', occupied: '当前占用', http_attempts_5m: '近 5 分钟请求数',
  http_429_5m: '近 5 分钟限流次数', tenant_limit_rps: '租户每秒请求上限', tenant_burst: '租户突发上限',
  app_provider_calls_1m: '近 1 分钟模型调用', rpm: '每分钟请求上限', tpm: '每分钟 Token 上限',
  cost_today_utc: '今日费用（UTC）', daily_quota: '每日额度', monthly_quota: '每月额度',
  send_limit_rps: '每秒发送上限', daily_limit: '每日发送上限', api_limit_rps: '每秒接口上限',
  request_limit_rps: '每秒请求上限', daily_upload_quota: '每日上传上限',
  daily_api_quota: '每日接口上限', memory_limit: '内存上限', connection_limit: '连接数上限',
  storage_limit: '存储上限', billed_yesterday_cn: '昨日计费条数（北京时间）',
  delivered_yesterday_cn: '昨日送达条数（北京时间）', input_tokens_today_utc: '今日输入 Token（UTC）',
  output_tokens_today_utc: '今日输出 Token（UTC）', num_model_requests_today_utc: '今日模型请求数（UTC）',
}
const unitNames: Record<string, string> = {
  credits: '积分', tasks: '个任务', requests: '次', requests_per_second: '次/秒', requests_per_minute: '次/分钟',
  tokens_per_minute: 'Token/分钟', tokens: 'Token', usd: '美元', usd_cents: '美分', messages: '条',
  messages_per_second: '条/秒', bytes: '字节', uploads: '次上传', connections: '个连接', calls: '次',
}
const sources = { manual: '后台核对', vendor: '供应商接口', prometheus: '服务器监控' }
const balanceMetrics = new Set(['credit_balance', 'prepaid_balance', 'quota_remaining', 'package_remaining', 'traffic_remaining'])
const settlementMetrics = new Set(['available', 'available_minor'])
const allRows = computed(() => snapshot.value?.metrics.filter(row => row.onlineState === 'enabled') ?? [])
const parked = computed(() => {
  const unique = new Map<string, Row>()
  for (const row of snapshot.value?.metrics ?? []) {
    if (row.onlineState !== 'enabled' && !unique.has(row.channel)) unique.set(row.channel, row)
  }
  return [...unique.values()].sort((first, second) =>
    Number(second.onlineState === 'disabled') - Number(first.onlineState === 'disabled'))
})
const serverRows = computed(() => allRows.value.filter(row => row.metric === 'service_health'))
const channels = computed(() => [...new Set(allRows.value.filter(row => row.metric !== 'service_health').map(row => row.channel))])
const platformRows = computed(() => channels.value.filter(channel => !filter.value || channel === filter.value).map(channel => {
  const rows = allRows.value.filter(row => row.channel === channel && row.metric !== 'service_health')
  return {
    channel, remaining: rows.filter(row => balanceMetrics.has(row.metric)),
    settlement: rows.filter(row => settlementMetrics.has(row.metric)),
    detail: rows.filter(row => !balanceMetrics.has(row.metric) && !settlementMetrics.has(row.metric)),
  }
}))
const lowRows = computed(() => allRows.value.filter(row => rechargeStatus(row) === '建议补充'))
const unverifiedCount = computed(() => allRows.value.filter(row => balanceMetrics.has(row.metric) && !current(row)).length)
const noThresholdCount = computed(() => allRows.value.filter(row => balanceMetrics.has(row.metric)
  && row.metric !== 'quota_remaining' && current(row) && row.rechargeBelow == null).length)

function current(row: Row) {
  if (error.value || row.collectionFailed || row.value === null || !row.observedAt) return false
  const age = now.value - Date.parse(row.observedAt)
  return age >= -30000 && age <= row.maxAgeSeconds * 1000
}
function state(row: Row) {
  if (row.collectionFailed) return '采集失败'
  if (!row.observedAt || row.value === null) return '待核对'
  return current(row) ? '已更新' : '数据已过期'
}
function rechargeStatus(row: Row) {
  if (!balanceMetrics.has(row.metric) || row.metric === 'quota_remaining') return '—'
  if (!current(row)) return '待核对'
  if (row.rechargeBelow == null) return '未设提醒线'
  return row.value! < row.rechargeBelow ? '建议补充' : '余量充足'
}
function serverStatus(row: Row) {
  if (!current(row)) return state(row)
  return row.value === 1 ? '正常' : row.value === 0 ? '异常' : '状态待核对'
}
function display(row: Row, value = row.value, decimals?: number) {
  if (value === null) return '待核对'
  if (row.unit === 'bytes' && value >= 1024 ** 2) {
    const [divisor, unit] = value >= 1024 ** 3 ? [1024 ** 3, 'GB'] : [1024 ** 2, 'MB']
    return (value / Number(divisor)).toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' ' + unit
  }
  return value.toLocaleString('zh-CN', { maximumFractionDigits: decimals ?? 2 }) + ' ' + (unitNames[row.unit] ?? '单位待配置')
}
const formatTime = (value: string | null) => value ? new Date(value).toLocaleString('zh-CN') : '—'
const channelName = (channel: string) => channelNames[channel] ?? '其他渠道（' + channel + '）'
const metricName = (metric: string) => metricNames[metric] ?? '其他指标（' + metric + '）'
async function load() {
  if (loading.value) return
  loading.value = true
  try {
    snapshot.value = await props.read()
    error.value = ''
  } catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    error.value = '读取失败，页面保留上一次快照，请稍后重试。'
  } finally {
    now.value = Date.now()
    loading.value = false
  }
}
onMounted(() => { void load(); timer = setInterval(load, 30000) })
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <header class="page-head"><h1>外部渠道监控</h1><button :disabled="loading" @click="load">{{ loading ? '读取中…' : '刷新' }}</button></header>
  <p v-if="error" role="alert">{{ error }}</p>
  <p v-if="snapshot?.status === 'not_configured'" class="panel">尚未配置监控数据来源。</p>
  <p v-else-if="snapshot?.status === 'unavailable'" class="panel">监控数据暂不可用，请检查采集任务。</p>
  <template v-else-if="snapshot">
    <section class="panel monitor-section">
      <h2>服务器是否正常</h2>
      <p v-if="!serverRows.length">尚未接入服务器健康检查。</p>
      <ul v-else class="status-list">
        <li v-for="row in serverRows" :key="row.channel">
          <strong>{{ channelName(row.channel) }}</strong>
          <span :class="{ warning: serverStatus(row) === '异常' }">{{ serverStatus(row) }}</span>
          <small>{{ formatTime(row.observedAt) }}</small>
        </li>
      </ul>
    </section>
    <section class="panel monitor-section">
      <h2>需要充值或续包</h2>
      <p v-if="!lowRows.length">目前没有已确认低于提醒线的渠道。</p>
      <ul v-else class="status-list">
        <li v-for="row in lowRows" :key="row.channel + '/' + row.metric" class="warning">
          {{ channelName(row.channel) }}：{{ metricName(row.metric) }} {{ display(row) }}，提醒线 {{ display(row, row.rechargeBelow!) }}
        </li>
      </ul>
      <p v-if="unverifiedCount || noThresholdCount">{{ unverifiedCount }} 项余量待核对，{{ noThresholdCount }} 项未设置充值提醒线。</p>
    </section>
    <section class="panel monitor-section">
      <h2>各平台还剩多少</h2>
      <label>筛选平台 <select v-model="filter"><option value="">全部平台</option><option v-for="channel in channels" :key="channel" :value="channel">{{ channelName(channel) }}</option></select></label>
      <p v-if="!platformRows.length">暂无已确认开启的供应商指标。</p>
      <div v-else class="table-wrap">
        <table>
          <thead><tr><th>平台</th><th>可用余量</th><th>充值判断</th><th>额度上限与用量</th></tr></thead>
          <tbody>
            <tr v-for="platform in platformRows" :key="platform.channel">
              <th scope="row">{{ channelName(platform.channel) }}</th>
              <td>
                <p v-if="!platform.remaining.length">剩余额度待核对</p>
                <p v-for="row in platform.remaining" :key="row.metric">
                  {{ metricName(row.metric) }}：<strong>{{ display(row) }}</strong>
                  <small>{{ sources[row.source] }} · {{ state(row) }} · {{ formatTime(row.observedAt) }}</small>
                </p>
                <p v-for="row in platform.settlement" :key="row.metric">
                  {{ metricName(row.metric) }}：{{ display(row) }}<small>{{ state(row) }} · {{ formatTime(row.observedAt) }}</small>
                </p>
              </td>
              <td>
                <p v-if="platform.settlement.length && !platform.remaining.length">结算账户</p>
                <p v-else-if="!platform.remaining.length">待核对</p>
                <p v-for="row in platform.remaining" :key="row.metric" :class="{ warning: rechargeStatus(row) === '建议补充' }">{{ rechargeStatus(row) }}</p>
              </td>
              <td>
                <details v-if="platform.detail.length">
                  <summary>查看详情（{{ platform.detail.length }} 项）</summary>
                  <p v-for="row in platform.detail" :key="row.metric">{{ metricName(row.metric) }}：{{ display(row) }}
                    <small>{{ sources[row.source] }} · {{ state(row) }} · {{ formatTime(row.observedAt) }}</small>
                  </p>
                </details>
                <span v-else>—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <section v-if="parked.length" class="panel monitor-section">
      <h2>未开启或待核对的渠道</h2>
      <ul class="status-list">
        <li v-for="row in parked" :key="row.channel">
          <strong>{{ channelName(row.channel) }}</strong>
          <span>{{ row.onlineState === 'disabled' ? '线上未开启' : '启用状态待核对' }}</span>
          <small v-if="row.onlineCheckedAt">上次核对：{{ formatTime(row.onlineCheckedAt) }}</small>
          <small v-if="row.channel === 'redis' && row.onlineState === 'disabled'">历史核验中 Redis 服务在运行，应用集成关闭。</small>
        </li>
      </ul>
    </section>
  </template>
</template>

<style scoped>
.monitor-section + .monitor-section { margin-top: 1rem; }
.table-wrap { overflow-x: auto; margin-top: 0.75rem; }
table { width: 100%; border-collapse: collapse; }
th, td { padding: 0.5rem; text-align: left; vertical-align: top; border-bottom: 1px solid #ddd; }
p { margin: 0.35rem 0; }
small { display: block; font-size: 0.8rem; color: #626674; }
.status-list { padding-left: 1.25rem; }
.status-list li { margin: 0.25rem 0; }
.status-list span { margin-left: 0.75rem; }
.warning { color: #982c0c; font-weight: 600; }
</style>
