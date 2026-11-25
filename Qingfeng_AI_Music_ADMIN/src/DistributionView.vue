<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { Distribution, DistributionSummary, OperationsClient, Progress, Review } from './model'
import { RequestError } from './client'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const list = ref<DistributionSummary[]>([])
const current = ref<Distribution>()
const query = ref('')
const status = ref('')
const note = ref('')
const link = ref('')
const selected = ref('')
const page = ref(0)
const error = ref('')
const notice = ref('')
const busy = ref(false)
const reviewNames: Record<Review, string> = { DRAFT: '待填资料', SUBMITTED: '待审核', NEEDS_CHANGES: '待补件', APPROVED: '已通过', REJECTED: '已驳回' }
const progressNames: Record<Progress, string> = { WAITING_REVIEW: '待审核', CHECKING: '待投递', DELIVERED: '已送平台', LIVE: '已上架', FAILED: '平台失败' }
const channelNames: Record<string, string> = { spotify: 'Spotify', apple: 'Apple Music', youtube: 'YouTube Music', amazon: 'Amazon Music', 'apple-music': 'Apple Music', qq: 'QQ音乐', 'qq-music': 'QQ音乐', 'youtube-music': 'YouTube Music', 'amazon-music': 'Amazon Music', tiktok: 'TikTok', netease: '网易云音乐' }
const channel = (id: string) => channelNames[id] ?? id
const rightsNames: Record<string, string> = { owned: '自有或已获授权', licensed: '第三方授权', cover: '翻唱或改编' }
const rows = computed(() => list.value.filter(row =>
  (!status.value || status.value === row.review) && (!query.value || [row.title, row.id]
    .some(value => value.toLocaleLowerCase().includes(query.value.toLocaleLowerCase().trim())))))
const selectedChannel = computed(() => current.value?.platforms.find(item => item.id === selected.value))
const amount = (order: DistributionSummary) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: order.currency }).format(order.totalMinor / 100)
const paymentLabels: Record<string, string> = {
  SIMULATED_PAID: '模拟已付', PAID: '支付成功', CANCELLED: '已取消', FAILED: '支付失败', EXPIRED: '已过期',
  REFUNDED: '已退款', PARTIALLY_REFUNDED: '部分退款',
}
const payment = (state: string) => paymentLabels[state] ?? '待支付'
const reviewBlocked = computed(() => !!current.value?.payment && !['PAID', 'SIMULATED_PAID'].includes(current.value.payment))
const decisions: { state: Review; label: string }[] = [
  { state: 'NEEDS_CHANGES', label: '退回补件' }, { state: 'REJECTED', label: '驳回' }, { state: 'APPROVED', label: '审核通过' },
]
function fail(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof RequestError && cause.status === 404
    ? '当前环境尚未接通发行审核。' : cause instanceof Error ? cause.message : '无法读取发行申请'
}
async function load(next: number) {
  busy.value = true; error.value = ''
  try { list.value = await props.client.distribution(next); page.value = next }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function open(row: DistributionSummary) {
  busy.value = true; error.value = ''; note.value = ''; selected.value = ''; link.value = ''; notice.value = ''
  try { current.value = await props.client.distributionOrder(row.id) }
  catch (cause) { fail(cause) } finally { busy.value = false }
}
async function update(operation: () => Promise<Distribution>) {
  busy.value = true; error.value = ''; notice.value = ''
  try {
    current.value = await operation()
    const order = current.value
    list.value = list.value.map(row => row.id === order.id ? { ...row, review: order.review } : row)
    note.value = ''; link.value = ''; notice.value = '处理结果已保存'
  } catch (cause) { fail(cause) } finally { busy.value = false }
}
function review(decision: Review) {
  const order = current.value
  if (!order || busy.value) return
  if (decision !== 'APPROVED' && !note.value.trim()) { error.value = '请先填写处理原因'; return }
  void update(() => props.client.reviewDistribution(order.id, order.revision, decision, note.value))
}
function progress(state: Progress) {
  const order = current.value
  const platform = selectedChannel.value
  if (order && platform && !busy.value)
    void update(() => props.client.updateDelivery(order.id, order.revision, platform.id, state, note.value, link.value))
}
async function copyEmail() {
  const order = current.value
  const platform = selectedChannel.value
  if (!order || !platform) return
  try {
    await navigator.clipboard.writeText(`发行申请 ${order.id}\n\n平台：${channel(platform.id)}\n歌曲：${order.draft.title}\n艺人：${order.draft.artist}\n录音版本：${order.recording.version ?? '—'}\n`)
    notice.value = '邮件草稿已复制'
  } catch { error.value = '复制失败，请根据送审资料填写邮件' }
}
onMounted(() => void load(0))
</script>

<template>
  <header class="page-head"><h1>发行申请</h1></header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <section v-if="!current" class="panel">
    <div class="tools">
      <input v-model="query" aria-label="筛选当前页申请" placeholder="筛选当前页的单号或歌曲">
      <select v-model="status" aria-label="审核状态"><option value="">全部审核状态</option><option v-for="(label, value) in reviewNames" :key="value" :value="value">{{ label }}</option></select>
    </div>
    <div class="table-wrap"><table><thead><tr><th>申请单</th><th>歌曲与版本</th><th>支付</th><th>审核</th><th>平台数</th><th>操作</th></tr></thead>
      <tbody><tr v-for="order in rows" :key="order.id">
        <td class="identifier">{{ order.id }}</td><td>{{ order.title }} · {{ order.version ?? '—' }}</td>
        <td>{{ payment(order.payment) }} · {{ amount(order) }}</td><td><span class="tag">{{ reviewNames[order.review] }}</span></td><td>{{ order.platformCount }}</td>
        <td><button class="plain link" :disabled="busy || order.review === 'DRAFT'" @click="open(order)">查看</button></td>
      </tr></tbody></table></div>
    <p v-if="!rows.length && !error" class="empty">{{ busy ? '正在读取…' : '暂无发行申请。' }}</p>
    <div class="pager"><button class="button" :disabled="busy || !page" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页</span><button class="button" :disabled="busy || list.length < 20" @click="load(page + 1)">下一页</button></div>
  </section>
  <template v-else>
    <section class="panel">
      <div class="panel-head"><div><h2>{{ current.draft.title || current.recording.title }}</h2><small class="quiet">{{ current.id }} · 录音版本 {{ current.recording.version ?? '—' }} · {{ reviewNames[current.review] }}</small></div>
        <button class="button" @click="current = undefined; notice = ''; error = ''">返回申请</button></div>
      <div class="player"><audio :src="current.audio" controls preload="none" /></div>
    </section>
    <div class="editor-grid distribution-detail">
      <section class="panel summary"><h2>送审资料</h2>
        <dl><dt>主要艺人</dt><dd>{{ current.draft.artist }}</dd><dt>申请人</dt><dd>{{ current.draft.applicant }}</dd>
          <dt>联系邮箱</dt><dd>{{ current.draft.email || '—' }}</dd>
          <dt>国家或地区</dt><dd>{{ current.draft.country || '—' }}</dd>
          <dt>语言与曲风</dt><dd>{{ current.draft.language }} · {{ current.draft.genre }}</dd>
          <dt>显式内容</dt><dd>{{ current.draft.explicit === null ? '—' : current.draft.explicit ? '有' : '无' }}</dd>
          <dt>期望发行日</dt><dd>{{ current.draft.requestedDate || '—' }}</dd>
          <dt>词曲署名</dt><dd>{{ current.draft.lyricist || '—' }} / {{ current.draft.composer || '—' }}</dd>
          <dt>授权声明</dt><dd>{{ current.draft.authorizationVersion || '—' }}</dd>
          <dt>录音权利人</dt><dd>{{ current.draft.recordingOwner }}</dd>
          <dt>词曲权利人</dt><dd>{{ current.draft.compositionOwner }}</dd>
          <dt>歌曲权利来源</dt><dd>{{ rightsNames[current.draft.rights] ?? '—' }}</dd>
          <dt>封面权利来源</dt><dd>{{ rightsNames[current.draft.coverRights] ?? '—' }}</dd>
          <dt>AI 参与</dt><dd>{{ current.draft.aiUses.join('、') || '—' }}</dd>
          <dt>发行封面</dt><dd><a v-if="current.cover" class="link" :href="current.cover" target="_blank" rel="noopener">查看封面</a><span v-else>—</span></dd>
          <dt>授权附件</dt><dd><a v-if="current.evidence" class="link" :href="current.evidence">下载附件</a><span v-else>—</span></dd>
        </dl>
        <p v-if="current.reviewNote" class="quiet">审核说明为 {{ current.reviewNote }}</p>
      </section>
      <section class="panel summary">
        <p v-if="reviewBlocked" role="status">支付状态为{{ payment(current.payment ?? '') }}，审核和渠道操作已暂停。</p>
        <template v-else-if="current.review === 'SUBMITTED'">
          <h2>审核结论</h2>
          <label class="field">用户可见说明<textarea v-model="note" maxlength="300" rows="4"></textarea></label>
          <div class="actions"><button v-for="decision in decisions" :key="decision.state" class="button" :class="{ primary: decision.state === 'APPROVED' }"
            :disabled="busy" @click="review(decision.state)">{{ decision.label }}</button></div>
        </template>
        <template v-else-if="current.review === 'APPROVED'">
          <h2>逐平台处理</h2>
          <div class="work-list"><button v-for="platform in current.platforms" :key="platform.id" type="button" class="platform-row"
            :aria-pressed="selected === platform.id" :disabled="busy" @click="selected = platform.id; note = ''; link = ''">
            {{ channel(platform.id) }} <span class="tag">{{ progressNames[platform.progress] }}</span></button></div>
          <template v-if="selectedChannel">
            <p v-if="selectedChannel.note" class="quiet">{{ selectedChannel.note }}</p>
            <a v-if="selectedChannel.url" class="link" :href="selectedChannel.url" target="_blank" rel="noopener noreferrer">查看作品</a>
            <label v-else class="field">用户可见说明<textarea v-model="note" maxlength="300" rows="2"></textarea></label>
            <label v-if="selectedChannel.progress === 'DELIVERED'" class="field">上架链接<input v-model.trim="link" type="url" maxlength="500" placeholder="https://"></label>
            <div class="actions">
              <button v-if="selectedChannel.progress === 'CHECKING'" class="button" :disabled="busy" @click="copyEmail">复制邮件草稿</button>
              <button v-if="selectedChannel.progress === 'CHECKING'" class="button primary" :disabled="busy" @click="progress('DELIVERED')">登记已发送</button>
              <button v-if="selectedChannel.progress === 'DELIVERED'" class="button primary" :disabled="busy || !link" @click="progress('LIVE')">登记已上架</button>
              <button v-if="['CHECKING', 'DELIVERED'].includes(selectedChannel.progress)" class="button" :disabled="busy || !note.trim()" @click="progress('FAILED')">记录失败</button>
              <button v-if="selectedChannel.progress === 'FAILED'" class="button" :disabled="busy" @click="progress('CHECKING')">恢复待投递</button>
            </div>
          </template>
        </template>
        <template v-else><h2>审核结论</h2><p class="quiet">{{ reviewNames[current.review] }}</p></template>
      </section>
    </div>
  </template>
</template>
