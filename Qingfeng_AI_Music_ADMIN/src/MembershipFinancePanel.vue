<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { MembershipFinanceCase, MembershipFinanceClient, MembershipFinanceReview } from './model'

const props = defineProps<{ client: MembershipFinanceClient }>()
const emit = defineEmits<{ expired: [] }>()
const cases = ref<MembershipFinanceCase[]>([])
const selected = ref<MembershipFinanceCase>()
const history = ref<MembershipFinanceReview[]>([])
const reviewed = ref(false)
const page = ref(0)
const hasMore = ref(false)
const busy = ref(false)
const note = ref('')
const error = ref('')
const notice = ref('')
const reasons: Record<string, string> = {
  none: '退款金额待核对', lost: '拒付结果待核对', won: '资金返还待核对',
  returned_conflict: '资金返还后的争议状态冲突', multiple: '同笔收款有多条争议',
  needs_response: '争议待处理', under_review: '争议核对中',
  warning_needs_response: '预警待处理', warning_under_review: '预警核对中', warning_closed: '预警已结束',
}
const reason = (status: string) => reasons[status] ?? '需要核对支付渠道记录'
const time = (value: string) => new Date(value).toLocaleString('zh-CN')
const money = (minor: number, currency: string) =>
  new Intl.NumberFormat('zh-CN', { currency, style: 'currency' }).format(minor / 100)

async function operate(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''; notice.value = ''
  try { await action() }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else if (cause instanceof RequestError && cause.status === 403) error.value = '当前账号没有月会员资金复核权限。'
    else if (cause instanceof RequestError && cause.status === 404) error.value = '当前环境尚未启用月会员资金复核。'
    else if (cause instanceof RequestError && cause.status === 409) error.value = '复核记录或账单已更新，请刷新后重新核对。'
    else error.value = cause instanceof Error ? cause.message : '暂时无法读取复核记录。'
  } finally { busy.value = false }
}

async function load(next: number) {
  const result = await props.client.list(next, reviewed.value)
  cases.value = result.items
  page.value = next
  hasMore.value = result.hasMore
  selected.value = undefined
  history.value = []
  note.value = ''
}
function switchReview(value: boolean) {
  void operate(async () => { reviewed.value = value; await load(0) })
}
function open(row: MembershipFinanceCase) {
  void operate(async () => {
    history.value = await props.client.history(row.invoice)
    selected.value = row
    note.value = ''
  })
}
function review() {
  const row = selected.value
  if (!row || row.latestReview || note.value.trim().length < 10) return
  void operate(async () => {
    await props.client.review(row.invoice, row.revision, note.value.trim())
    notice.value = '复核意见已记录。'
    await load(0)
  })
}
onMounted(() => void operate(() => load(0)))
</script>

<template>
  <section class="panel">
    <div class="panel-head">
      <h2>月会员资金复核</h2>
      <button class="button" :disabled="busy" @click="operate(() => load(page))">刷新</button>
    </div>
    <div class="tools" aria-label="复核状态">
      <button class="button" :aria-pressed="!reviewed" :disabled="busy" @click="switchReview(false)">待复核</button>
      <button class="button" :aria-pressed="reviewed" :disabled="busy" @click="switchReview(true)">已记录复核</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <div v-if="cases.length" class="table-wrap">
      <table>
        <thead><tr><th>原账单</th><th>原月费</th><th>已退</th><th>退款待核验</th><th>原因</th><th>最近核对</th><th></th></tr></thead>
        <tbody><tr v-for="item in cases" :key="item.invoice">
          <td class="identifier">{{ item.invoice }}</td>
          <td>{{ money(item.amountMinor, item.currency) }}</td>
          <td>{{ money(item.refundMinor, item.currency) }}</td>
          <td>{{ money(item.refundReviewMinor, item.currency) }}</td>
          <td>{{ item.needsReview ? reason(item.disputeStatus) : '已核验资金状态' }}</td>
          <td>{{ time(item.checkedAt) }}</td>
          <td><button class="plain link" :disabled="busy" @click="open(item)">查看</button></td>
        </tr></tbody>
      </table>
    </div>
    <p v-else-if="!busy && !error" class="empty">暂无此状态的复核记录。</p>
    <footer class="pager">
      <button class="button" :disabled="!page || busy" @click="operate(() => load(page - 1))">上一页</button>
      <span>第 {{ page + 1 }} 页</span>
      <button class="button" :disabled="!hasMore || busy" @click="operate(() => load(page + 1))">下一页</button>
    </footer>
  </section>
  <section v-if="selected" class="panel summary">
    <div class="panel-head"><h2>账单复核记录</h2><button class="plain" @click="selected = undefined">关闭</button></div>
    <dl>
      <dt>账单编号</dt><dd>{{ selected.invoice }}</dd>
      <dt>用户编号</dt><dd>{{ selected.owner }}</dd>
      <dt>原付款 / 收款编号</dt><dd>{{ selected.intent }} / {{ selected.charge }}</dd>
      <dt>环境</dt><dd>{{ selected.environment === 'live' ? '正式' : '测试' }}</dd>
      <dt>本期月费权益</dt><dd>{{ selected.unfunded ? '已撤回' : '按原账期生效' }}</dd>
    </dl>
    <ul v-if="selected.disputes.length">
      <li v-for="dispute in selected.disputes" :key="dispute.id">
        {{ dispute.id }} · {{ reason(dispute.status) }} · {{ money(dispute.amountMinor, selected.currency) }}
      </li>
    </ul>
    <form v-if="!reviewed && !selected.latestReview" class="field" @submit.prevent="review">
      <label>复核意见<textarea v-model="note" rows="3" minlength="10" maxlength="500" required /></label>
      <p class="quiet">记录复核意见后，本次资金状态会列入已复核。退款和会员权益仍按支付渠道的核验结果处理。</p>
      <button class="button primary" :disabled="busy || note.trim().length < 10">记录复核</button>
    </form>
    <h3 v-if="history.length">历史复核</h3>
    <ul v-if="history.length">
      <li v-for="entry in history" :key="entry.revision">
        {{ time(entry.reviewedAt) }} · {{ entry.employee }}<p>{{ entry.note }}</p>
      </li>
    </ul>
  </section>
</template>
