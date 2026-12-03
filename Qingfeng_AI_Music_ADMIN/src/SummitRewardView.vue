<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, SummitReward, SummitRewardOverview } from './model'

const props = defineProps<{ api: NonNullable<OperationsClient['summitRewards']> }>()
const emit = defineEmits<{ expired: [] }>()
const overview = ref<SummitRewardOverview>()
const code = ref('')
const inspected = ref<SummitReward>()
const error = ref('')
const receipt = ref<SummitReward>()
const busy = ref(false)
const uncertain = ref(false)
const requestId = ref('')
const checkedCode = ref('')
const canRedeem = computed(() => inspected.value?.state === 'AWARDED' && inspected.value.claimOpen
  && checkedCode.value === code.value)
const date = (value: string | null) => value ? new Date(value).toLocaleString() : ''

function failure(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  error.value = cause instanceof Error ? cause.message : '操作失败，请重试'
}

async function load() {
  try { overview.value = await props.api.overview() } catch (cause) { failure(cause) }
}

async function lookup() {
  if (busy.value || uncertain.value) return
  error.value = ''
  receipt.value = undefined
  inspected.value = undefined
  if (!/^[0-9]{6}$/.test(code.value)) { error.value = '请输入6位领取码'; return }
  busy.value = true
  try {
    inspected.value = await props.api.lookup(code.value)
    checkedCode.value = code.value
    requestId.value = crypto.randomUUID()
  } catch (cause) { failure(cause) }
  finally { busy.value = false }
}

async function redeem() {
  if (busy.value || !inspected.value || !requestId.value || (!canRedeem.value && !uncertain.value)) return
  busy.value = true
  error.value = ''
  try {
    const result = await props.api.redeem(inspected.value.id, checkedCode.value, requestId.value)
    if (result.state !== 'CLAIMED') throw new Error('尚未确认核销结果，请重试核对')
    receipt.value = result
    inspected.value = result
    uncertain.value = false
    await load()
  } catch (cause) {
    uncertain.value = !(cause instanceof RequestError && cause.status < 500)
    failure(cause)
    if (!uncertain.value) {
      inspected.value = undefined
      await load()
    }
  } finally { busy.value = false }
}

function next() {
  code.value = ''
  inspected.value = undefined
  receipt.value = undefined
  error.value = ''
  requestId.value = ''
  checkedCode.value = ''
}
onMounted(load)
</script>

<template>
  <section class="summit-redemption">
    <header class="page-head"><h1>峰会礼品核销</h1><button class="button" :disabled="busy" @click="load">刷新名额</button></header>
    <div v-if="overview" class="reward-totals" aria-label="熊猫挂件名额">
      <p>总名额 <strong>{{ overview.capacity }}</strong></p>
      <p>已发资格 <strong>{{ overview.issued }}</strong></p>
      <p>待领取 <strong>{{ overview.pending }}</strong></p>
      <p>已领取 <strong>{{ overview.claimed }}</strong></p>
      <p>剩余名额 <strong>{{ overview.remaining }}</strong></p>
    </div>
    <div class="redemption-card">
      <h2>输入用户出示的领取码</h2>
      <form class="code-form" @submit.prevent="lookup">
        <label for="summit-pickup-code">6位领取码</label>
        <input id="summit-pickup-code" v-model="code" type="text" inputmode="numeric" maxlength="6"
          autocomplete="off" :disabled="busy || uncertain" placeholder="例如 482761">
        <button class="button primary" :disabled="busy || uncertain">查询领取资格</button>
      </form>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div v-if="receipt" class="redeemed-success" role="status">
        <h2>核销成功，可以发放</h2>
        <p>{{ receipt.badgeNumber }} · {{ receipt.songTitle }}</p>
        <p>领取时间 {{ date(receipt.claimedAt) }}</p>
        <button class="button" :disabled="busy" @click="next">核销下一位</button>
      </div>
      <div v-else-if="inspected" class="reward-confirmation">
        <h2>{{ inspected.badgeNumber }}</h2>
        <p>{{ inspected.songTitle || '峰会首歌作品' }}</p>
        <template v-if="inspected.state === 'CLAIMED'">
          <p class="already-claimed" role="status">挂件已领取</p>
          <p>上次核销 {{ date(inspected.claimedAt) }} · 员工 {{ inspected.claimedBy }}</p>
        </template>
        <template v-else>
          <p v-if="uncertain" role="status">正在核对上次操作结果，请用原操作重试，确认成功后发放挂件。</p>
          <p v-else-if="!inspected.claimOpen">挂件领取已关闭</p>
          <p v-else>待领取 · 请核对熊猫领取凭证上的编号</p>
          <button class="button primary" :disabled="busy || (!canRedeem && !uncertain)" @click="redeem">
            {{ uncertain ? '重试核对上次核销' : '确认核销并发放' }}
          </button>
        </template>
      </div>
    </div>
    <section v-if="overview?.rewards.length" class="reward-history" aria-labelledby="reward-history-title">
      <h2 id="reward-history-title">熊猫挂件领取记录</h2>
      <div class="reward-records">
        <article v-for="reward in overview.rewards" :key="reward.id">
          <strong>{{ reward.badgeNumber }}</strong><span>{{ reward.songTitle || '峰会首歌作品' }}</span>
          <span>{{ reward.state === 'CLAIMED' ? '已领取' : '待领取' }}</span>
          <small>{{ reward.claimedAt ? date(reward.claimedAt) + ' · ' + reward.claimedBy : '获奖 ' + date(reward.awardedAt) }}</small>
        </article>
      </div>
    </section>
  </section>
</template>

<style scoped>
.reward-totals { display:flex; flex-wrap:wrap; gap:12px 28px; margin:0 0 22px; }
.reward-totals p { color:#5f6570; }
.reward-totals strong { color:#1f2937; font-variant-numeric:tabular-nums; }
.redemption-card { background:#fff; border:1px solid #e3e7ed; border-radius:14px; padding:24px; max-width:640px; }
.redemption-card h2,.reward-history h2 { font-size:19px; margin:0 0 16px; }
.code-form { display:flex; flex-wrap:wrap; gap:10px; align-items:center; }
.code-form label { width:100%; font-size:14px; }
.code-form input { width:190px; max-width:100%; min-height:44px; font-size:20px; letter-spacing:.12em; padding:8px 12px; border:1px solid #c7ccd4; border-radius:8px; }
.reward-confirmation,.redeemed-success { margin-top:22px; padding-top:18px; border-top:1px solid #e3e7ed; }
.reward-confirmation p,.redeemed-success p { margin:8px 0; overflow-wrap:anywhere; }
.redeemed-success h2 { color:#147543; }
.already-claimed { font-weight:700; color:#98571a; }
.reward-history { margin-top:28px; }
.reward-records article { display:grid; grid-template-columns:100px minmax(0,1fr) 70px; gap:8px; padding:14px 0; border-bottom:1px solid #e3e7ed; }
.reward-records span { overflow-wrap:anywhere; }
.reward-records small { grid-column:2 / -1; color:#626b78; overflow-wrap:anywhere; }
@media(max-width:700px) { .redemption-card { padding:16px; } .code-form .button { width:100%; } .reward-records article { grid-template-columns:86px minmax(0,1fr); } .reward-records small { grid-column:1 / -1; } }
</style>
