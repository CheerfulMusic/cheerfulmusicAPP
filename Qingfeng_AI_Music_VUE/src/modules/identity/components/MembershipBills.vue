<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { requestJson } from '../../../shared/http/api-client'
interface Bill { id: string; kind: string; plan: string; amountMinor: number; credits: number; currency: string; state: string; startsAt: string | null; endsAt: string | null; createdAt: string; refundMinor: number }
const props = defineProps<{ excludeWeChat?: boolean; filter?: string; refreshToken?: number }>()
const en = computed(() => locale.value === 'en')
const items = ref<Bill[]>([]), page = ref(0), more = ref(false), busy = ref(false), error = ref(false)
const names: Record<string, [string,string]> = {
  SUBSCRIPTION:['会员订阅','Subscription'], RENEWAL:['会员续费','Renewal'], UPGRADE:['会员升级','Upgrade'], REFUND:['取消购买退款','Cancelled purchase refund'],
  basic:['基础','Basic'], standard:['创作','Standard'], premium:['进阶','Premium'],
  'basic-annual':['基础年付','Basic Annual'], 'standard-annual':['创作年付','Standard Annual'], 'premium-annual':['进阶年付','Premium Annual'],
  PAID:['已付款','Paid'], PENDING:['待付款','Pending'], CREATING:['结果待确认','Checking'], MANUAL:['待人工核对','Under review'],
  PROCESSING:['付款核对中','Verifying payment'], past_due:['续费待付款','Renewal payment due'], unpaid:['续费未付','Renewal unpaid'],
  CLOSED:['已关闭','Closed'], REFUNDED:['资金已撤回','Payment withdrawn'], PARTIAL_REFUND:['部分退款','Partially refunded'], REVIEW:['资金待核对','Payment under review'],
  REFUND_PENDING:['原路退款处理中','Refund in progress'],
  active:['付款核对中','Checking payment'], open:['待付款','Pending'], creating:['结果待确认','Checking'], canceled:['已取消','Cancelled'], expired:['已过期','Expired'],
  CANCELLED:['已取消','Cancelled'], EXPIRED:['已过期','Expired'], APPROVAL_PENDING:['待授权','Awaiting approval'], APPROVED:['正在核对付款','Checking payment'],
}
const label = (key: string) => names[key]?.[en.value ? 1 : 0] ?? (en.value ? 'Checking' : '核对中')
const time = (value: string | null) => value ? new Date(value).toLocaleString(en.value ? 'en-US' : 'zh-CN') : '—'
const money = (b: Bill, amount = b.amountMinor) => new Intl.NumberFormat(en.value ? 'en-US' : 'zh-CN', {style:'currency',currency:b.currency}).format(amount / 100)
let epoch = 0
async function load(next = page.value) {
  const run = ++epoch
  busy.value = true; error.value = false
  try {
    const suffix = props.excludeWeChat ? `&excludeWeChat=true&filter=${encodeURIComponent(props.filter ?? 'all')}` : ''
    const result = await requestJson<{items: Bill[]; hasMore: boolean}>(`app/membership/bills?page=${next}${suffix}`)
    if(run !== epoch) return
    items.value = result.items; more.value = result.hasMore; page.value = next
  } catch { if(run === epoch) error.value = true }
  finally { if(run === epoch) busy.value = false }
}
onMounted(() => load(0))
watch(() => [props.filter, props.excludeWeChat], () => { void load(0) })
watch(() => props.refreshToken, () => { void load(page.value) })
onUnmounted(() => { ++epoch })
</script>
<template>
  <section class="membership-bills" :aria-label="en ? 'Membership bills' : '会员账单'">
    <div class="bill-heading"><h2>{{ en ? 'Membership bills' : '会员账单' }}</h2><button type="button" :disabled="busy" @click="load()">{{ en ? 'Refresh bills' : '刷新账单' }}</button></div>
    <p v-if="error" role="alert">{{ en ? 'Bills are unavailable. Please refresh.' : '暂时无法读取会员账单，请刷新重试。' }}</p>
    <p v-else-if="busy" role="status">{{ en ? 'Loading bills…' : '正在读取账单…' }}</p>
    <p v-else-if="!items.length">{{ en ? 'No membership bills yet.' : '暂无会员账单。' }}</p>
    <ol v-else class="bill-list">
      <li v-for="b in items" :key="b.kind + b.id">
        <div><strong>{{ label(b.kind) }} · {{ label(b.plan) }}</strong><small>{{ time(b.createdAt) }}</small><small>{{ en ? 'Bill ID: ' : '账单号：' }}{{ b.id }}</small></div>
        <div><strong>{{ money(b) }}</strong><small>{{ b.credits }} {{ en ? 'credits' : '积分' }}{{ b.plan.endsWith('-annual') ? (en ? ' / month' : ' / 月') : '' }}</small><small v-if="b.refundMinor">{{ en ? 'Refund: ' : '退款：' }}{{ money(b, b.refundMinor) }}</small></div>
        <div><span>{{ label(b.state) }}</span><small v-if="b.endsAt">{{ en ? 'Period: ' : '对应周期：' }}{{ time(b.startsAt) }} — {{ time(b.endsAt) }}</small></div>
      </li>
    </ol>
    <div class="bill-pages" v-if="page || more"><button type="button" :disabled="busy || !page" @click="load(page - 1)">{{ en ? 'Previous' : '上一页' }}</button><button type="button" :disabled="busy || !more" @click="load(page + 1)">{{ en ? 'Next' : '下一页' }}</button></div>
  </section>
</template>
<style scoped>
.membership-bills { margin:28px 0; padding:24px; border:1px solid #e7ded8; border-radius:20px; background:#fff; }
.bill-heading,.bill-pages { display:flex; align-items:center; justify-content:space-between; gap:16px; }
h2 { margin:0; font-size:20px; } button { border:1px solid #ded0c7; background:#fff; border-radius:20px; padding:8px 16px; cursor:pointer; } button:disabled { opacity:.5; }
.bill-list { list-style:none; padding:0; margin:20px 0; } li { display:grid; grid-template-columns:1.3fr .6fr 1fr; gap:18px; padding:18px 0; border-top:1px solid #eee7e2; } small { display:block; color:#85776f; font-size:12px; margin-top:7px; overflow-wrap:anywhere; }
[role=alert] { color:#9c392c; } @media(max-width:700px) { .membership-bills { padding:16px; } li { grid-template-columns:1fr; gap:12px; } }
</style>
