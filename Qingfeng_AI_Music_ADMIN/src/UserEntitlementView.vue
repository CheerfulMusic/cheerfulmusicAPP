<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { Employee, EntitlementInput, EntitlementKind, EntitlementOperation, EntitlementPreview, EntitlementReason, EntitlementUser, UserEntitlementsClient } from './model'
import { confirmedReceipt, readPending, type PendingEntitlement } from './entitlement-confirmation'

const props = defineProps<{ api: UserEntitlementsClient; employee: Employee; mode: EntitlementKind }>()
const emit = defineEmits<{ expired: [] }>()
const q = ref(''), searched = ref(''), error = ref(''), notice = ref('')
const users = ref<EntitlementUser[]>([]), user = ref<EntitlementUser>()
const page = ref(0), hasMore = ref(false), busy = ref(false)
const amount = ref(100), days = ref(30), plan = ref('basic')
const reason = ref<EntitlementReason>(props.mode === 'CREDITS' ? 'COMPENSATION' : 'OPERATIONS'), note = ref('')
const proposal = ref<EntitlementPreview>(), pending = ref<PendingEntitlement>(), receipt = ref<EntitlementOperation>()
const recoveryBlocked = ref(false), history = ref<EntitlementOperation[]>([]), historyPage = ref(0), historyMore = ref(false), historyBusy = ref(false)
const storageKey = 'qf-user-entitlement-pending-' + props.employee.id
const planNames: Record<string, string> = { basic: '基础会员', standard: '创作会员', premium: '进阶会员' }
const reasons: Record<EntitlementReason, string> = { OPERATIONS: '运营赠送', COMPENSATION: '客服补偿', EVENT: '活动奖励', OTHER: '其他' }
const canGrant = computed(() => props.mode === 'CREDITS' ? props.employee.canGrantUserCredits : props.employee.canGrantUserMembership)
const locked = computed(() => busy.value || !!pending.value || recoveryBlocked.value)
const formLocked = computed(() => locked.value || !!proposal.value)
const date = (value: string | null | undefined) => value ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium' }).format(new Date(value)) : '—'
let turn = 0, historyTurn = 0, disposed = false
onBeforeUnmount(() => { disposed = true; turn++; historyTurn++ })

function fail(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '操作未完成，请刷新核对。'
}
async function search(next = 0) {
  if (locked.value) return
  if (!q.value.trim()) { error.value = '请输入完整的用户编号或邮箱。'; return }
  busy.value = true; error.value = ''; proposal.value = undefined; receipt.value = undefined
  const current = ++turn
  if (!next) searched.value = q.value.trim()
  try {
    const result = await props.api.search(searched.value, next)
    if (disposed || current !== turn) return
    users.value = result.items; hasMore.value = result.hasMore; page.value = next
    user.value = undefined; history.value = []
  } catch (cause) { if (!disposed && current === turn) fail(cause) }
  finally { if (current === turn) busy.value = false }
}
async function select(id: string) {
  if (formLocked.value) return
  busy.value = true; error.value = ''; receipt.value = undefined; notice.value = ''
  history.value = []; historyPage.value = 0; historyTurn++
  const current = ++turn
  try {
    const result = await props.api.detail(id)
    if (disposed || current !== turn) return
    user.value = result; plan.value = result.gift?.plan ?? 'basic'; note.value = ''
    void loadHistory(0)
  } catch (cause) { if (!disposed && current === turn) fail(cause) }
  finally { if (current === turn) busy.value = false }
}
async function preview() {
  if (!user.value || formLocked.value || !canGrant.value) return
  const input: EntitlementInput = { kind: props.mode, amount: props.mode === 'CREDITS' ? amount.value : 0,
    plan: props.mode === 'MEMBERSHIP' ? plan.value : null, days: props.mode === 'MEMBERSHIP' ? days.value : 0, reason: reason.value, note: note.value.trim() }
  busy.value = true; error.value = ''; receipt.value = undefined; notice.value = ''
  try { proposal.value = await props.api.preview(user.value.id, input) }
  catch (cause) { fail(cause) }
  finally { busy.value = false }
}
function clearStored(requestId: string) {
  const stored = sessionStorage.getItem(storageKey)
  if (stored && (JSON.parse(stored) as PendingEntitlement).requestId === requestId) sessionStorage.removeItem(storageKey)
}
async function accept(result: EntitlementOperation, expected: PendingEntitlement) {
  if (!confirmedReceipt(result, expected)) throw new Error('尚未确认发放结果，请核对原操作，不要重新发放。')
  clearStored(expected.requestId)
  pending.value = undefined; proposal.value = undefined; receipt.value = result
  notice.value = result.kind === 'CREDITS' ? '积分已增加。' : '会员时长已赠送，本次未发放积分。'
  try { user.value = await props.api.detail(result.ownerId); void loadHistory(0) }
  catch { error.value = '发放已成功，用户信息暂未刷新，请稍后重新查询。' }
}
async function submit() {
  if (busy.value || recoveryBlocked.value) return
  const retryingUnconfirmed = !!pending.value
  if (!pending.value) {
    const value = proposal.value
    if (!value) return
    const saved: PendingEntitlement = { requestId: value.requestId, stateKey: value.stateKey, input: value.input, ownerId: value.user.id, actorId: props.employee.id }
    try { sessionStorage.setItem(storageKey, JSON.stringify(saved)); pending.value = saved }
    catch { error.value = '浏览器无法保存确认状态，请开启本站存储后重试。'; return }
  }
  const expected = pending.value!
  busy.value = true; error.value = ''
  try { await accept(await props.api.grant(expected.ownerId, expected), expected) }
  catch (cause) {
    // A rejected retry cannot disprove that an earlier interrupted request committed.
    if (!retryingUnconfirmed && cause instanceof RequestError && [400, 401, 403, 404, 409, 422].includes(cause.status)) {
      clearStored(expected.requestId); pending.value = undefined; proposal.value = undefined
    }
    fail(cause)
  } finally { busy.value = false }
}
async function recover() {
  if (!pending.value || busy.value) return
  const expected = pending.value; busy.value = true; error.value = ''
  try { await accept(await props.api.receipt(expected.ownerId, expected.requestId), expected) }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 404) error.value = '暂未查到成功记录。请用原操作重试核对，不会重复发放。'
    else fail(cause)
  } finally { busy.value = false }
}
async function loadHistory(next: number) {
  if (!props.employee.canViewEntitlementAudit) return
  const current = ++historyTurn; historyBusy.value = true
  try {
    const result = await props.api.history(user.value?.id, next)
    if (disposed || current !== historyTurn) return
    history.value = result.items; historyPage.value = next; historyMore.value = result.hasMore
  } catch (cause) { if (!disposed && current === historyTurn) fail(cause) }
  finally { if (current === historyTurn) historyBusy.value = false }
}
onMounted(() => {
  try {
    const raw = sessionStorage.getItem(storageKey)
    if (raw) { pending.value = readPending(raw, props.employee.id); void recover() }
  } catch (cause) { recoveryBlocked.value = true; fail(cause) }
})
</script>

<template>
  <section class="user-entitlements">
    <header class="page-head"><div><h1>{{ mode === 'CREDITS' ? '积分管理' : '会员管理' }}</h1>
      <p class="quiet">{{ mode === 'CREDITS' ? '为指定用户增加不过期的赠送积分。' : '赠送会员时长，积分单独管理。' }}</p></div></header>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <section v-if="pending" class="recovery" aria-label="待核对的发放">
      <h2>先核对上次发放结果</h2><p>用户 {{ pending.ownerId }}</p><p class="quiet">操作编号 {{ pending.requestId }}</p>
      <p>确认成功前，请使用原操作核对，避免再次发放。</p>
      <div class="actions"><button class="button" :disabled="busy" @click="recover">查询发放结果</button>
        <button class="button primary" :disabled="busy" @click="submit">用原操作重试核对</button></div>
    </section>
    <form class="search-bar" @submit.prevent="search(0)"><label for="entitlement-search">用户编号或邮箱</label>
      <input id="entitlement-search" v-model="q" :disabled="locked" maxlength="320" placeholder="输入完整用户编号或邮箱" autocomplete="off">
      <button class="button primary" :disabled="locked">{{ busy ? '正在处理…' : '查找用户' }}</button></form>
    <div class="entitlement-workspace">
      <aside class="user-results" aria-label="查询结果">
        <p v-if="!searched" class="quiet">先查找并选择需要发放权益的用户。</p>
        <p v-else-if="!users.length" class="quiet">没有找到用户，请核对完整编号或登录邮箱。</p>
        <button v-for="item in users" :key="item.id" class="user-result" :class="{ selected: user?.id === item.id }" :disabled="formLocked" @click="select(item.id)">
          <strong>{{ item.name || '未设置昵称' }}</strong><span>{{ item.email || '未登记邮箱' }}</span><small>{{ item.id }}</small>
        </button>
        <div v-if="users.length" class="pagination"><button class="button" :disabled="formLocked || page === 0" @click="search(page - 1)">上一页</button>
          <button class="button" :disabled="formLocked || !hasMore" @click="search(page + 1)">下一页</button></div>
      </aside>
      <section v-if="user" class="entitlement-detail" aria-label="用户权益详情">
        <header class="target-user"><h2>{{ user.name || '未设置昵称' }}</h2><p>{{ user.email || '未登记邮箱' }}</p><p class="quiet">用户编号 {{ user.id }}</p></header>
        <dl class="entitlement-stats"><div><dt>可用积分</dt><dd>{{ user.balance }}</dd></div><div><dt>可用于下载的积分</dt><dd>{{ user.downloadBalance }}</dd></div>
          <div><dt>付费会员有效期</dt><dd>{{ user.paidUntil ? date(user.paidUntil) : '当前无有效付费会员' }}</dd></div>
          <div><dt>赠送会员</dt><dd>{{ user.gift ? planNames[user.gift.plan] + ' · ' + (user.gift.active ? '已生效' : '待生效') : '暂无' }}</dd>
            <dd v-if="user.gift" class="quiet">截至 {{ date(user.gift.endsAt) }}</dd></div></dl>
        <p v-if="mode === 'MEMBERSHIP' && user.billing.blocked" class="error" role="status">{{ user.billing.message }}</p>
        <p v-if="!canGrant" class="quiet">当前账号可查看用户权益，发放操作需要单独授权。</p>
        <form v-else @submit.prevent="preview">
          <fieldset :disabled="formLocked || (mode === 'MEMBERSHIP' && user.billing.blocked)">
            <legend>{{ mode === 'CREDITS' ? '增加积分' : '赠送会员时长' }}</legend>
            <template v-if="mode === 'CREDITS'"><label for="grant-amount">增加数量</label>
              <input id="grant-amount" v-model.number="amount" type="number" min="1" max="1000000" step="1" required>
              <div class="presets"><button v-for="value in [100, 300, 700]" :key="value" type="button" class="button" @click="amount = value">{{ value }} 积分</button></div>
              <p class="quiet">赠送积分不过期，仍沿用现有消费和冻结规则。</p></template>
            <template v-else><label for="grant-plan">会员类型</label><select id="grant-plan" v-model="plan"><option v-for="(name, key) in planNames" :key="key" :value="key">{{ name }}</option></select>
              <label for="grant-days">赠送天数</label><input id="grant-days" v-model.number="days" type="number" min="1" max="365" step="1" required>
              <div class="presets"><button v-for="value in [7, 30, 90]" :key="value" type="button" class="button" @click="days = value">{{ value }} 天</button></div>
              <p class="quiet">只赠送时长，不发积分，不自动续费；同类型赠送会员按原到期时间顺延。</p></template>
            <label for="grant-reason">发放原因</label><select id="grant-reason" v-model="reason"><option v-for="(name, key) in reasons" :key="key" :value="key">{{ name }}</option></select>
            <label for="grant-note">操作备注（必填）</label><textarea id="grant-note" v-model="note" maxlength="1000" rows="3" required placeholder="填写活动、补偿或赠送的具体原因" />
            <button class="button primary" type="submit">预览发放变化</button>
          </fieldset>
        </form>
        <section v-if="proposal && !pending" class="confirm-grant" aria-label="确认发放">
          <h3>请再次核对用户和发放内容</h3><p><strong>{{ proposal.user.name || '未设置昵称' }}</strong> {{ proposal.user.email }}</p><p class="quiet">{{ proposal.user.id }}</p>
          <p v-if="proposal.input.kind === 'CREDITS'">增加 <strong>{{ proposal.input.amount }} 积分</strong>，当前 {{ proposal.user.balance }}，完成后预计 {{ proposal.balanceAfter }}。有效期：不过期。</p>
          <template v-else><p>{{ planNames[proposal.input.plan!] }}，赠送 <strong>{{ proposal.input.days }} 天</strong>，本次增加积分 <strong>0</strong>。</p>
            <p>预计生效 {{ date(proposal.startsAt) }}<br>预计到期 {{ date(proposal.endsAt) }}</p><p class="quiet">立即生效的赠送以实际确认时间为准。</p></template>
          <p>{{ reasons[proposal.input.reason] }}：{{ proposal.input.note }}</p><div class="actions">
            <button class="button" :disabled="busy" @click="proposal = undefined">返回修改</button>
            <button class="button primary" :disabled="busy" @click="submit">{{ proposal.input.kind === 'CREDITS' ? '确认增加积分' : '确认赠送会员时长' }}</button></div>
        </section>
      </section>
      <section v-else class="empty-target"><h2>选择需要管理的用户</h2><p class="quiet">核对昵称、邮箱与用户编号后，再预览本次发放。</p></section>
    </div>
    <section v-if="receipt" class="grant-receipt" aria-label="发放回执"><h2>{{ receipt.kind === 'CREDITS' ? '积分增加成功' : '会员时长赠送成功' }}</h2>
      <p>用户 {{ receipt.ownerId }}</p><p v-if="receipt.kind === 'CREDITS'">增加 {{ receipt.amount }} 积分，发放前 {{ receipt.balanceBefore }}，发放后 {{ receipt.balanceAfter }}，不过期。</p>
      <p v-else>{{ planNames[receipt.plan!] }} · {{ receipt.days }} 天 · 本次未发放积分<br>{{ date(receipt.startsAt) }} 至 {{ date(receipt.endsAt) }}</p>
      <p>{{ reasons[receipt.reason] }}：{{ receipt.note }}</p><p class="quiet">{{ receipt.actorName }} · {{ date(receipt.createdAt) }}</p><p class="quiet">操作编号 {{ receipt.requestId }}</p></section>
    <section v-if="employee.canViewEntitlementAudit && user" class="entitlement-history" aria-label="发放记录"><header class="page-head"><h2>该用户的发放记录</h2><button class="button" :disabled="historyBusy" @click="loadHistory(0)">刷新记录</button></header>
      <p v-if="!history.length" class="quiet">暂无发放记录。</p><div v-else class="table-wrap"><table><thead><tr><th>时间 / 操作编号</th><th>发放内容</th><th>原因 / 备注</th><th>操作员工</th></tr></thead><tbody>
        <tr v-for="item in history" :key="item.requestId"><td>{{ date(item.createdAt) }}<small>{{ item.requestId }}</small></td>
          <td v-if="item.kind === 'CREDITS'">增加 {{ item.amount }} 积分<small>{{ item.balanceBefore }} → {{ item.balanceAfter }} · 不过期</small></td>
          <td v-else>{{ planNames[item.plan!] }} {{ item.days }} 天<small>{{ date(item.startsAt) }} 至 {{ date(item.endsAt) }} · 不含积分</small></td>
          <td>{{ reasons[item.reason] }}<small>{{ item.note }}</small></td><td>{{ item.actorName }}<small>{{ item.actorId }}</small></td></tr>
      </tbody></table></div><div class="pagination"><button class="button" :disabled="historyBusy || historyPage === 0" @click="loadHistory(historyPage - 1)">上一页</button><span>第 {{ historyPage + 1 }} 页</span><button class="button" :disabled="historyBusy || !historyMore" @click="loadHistory(historyPage + 1)">下一页</button></div>
    </section><p class="quiet timezone">时间均为北京时间。发放记录保留，不提供直接覆盖或删除。</p>
  </section>
</template>

<style scoped>
.page-head p { margin: 12px 0 0; }
.search-bar { display:flex; flex-wrap:wrap; align-items:center; gap:12px; padding:20px 0; border-bottom:1px solid var(--line); }
.search-bar label { font-weight:650; }.search-bar input { flex:1; min-width:230px; max-width:560px; }
.entitlement-workspace { display:grid; grid-template-columns:290px minmax(0,1fr); min-height:350px; margin-top:22px; background:white; border:1px solid var(--line); border-radius:12px; overflow:hidden; }
.user-results { padding:18px; background:#fbfaf8; border-right:1px solid var(--line); }
.user-result { display:block; width:100%; text-align:left; border:1px solid transparent; background:transparent; padding:14px 10px; border-radius:7px; cursor:pointer; }
.user-result span,.user-result small { display:block; margin-top:7px; overflow-wrap:anywhere; color:var(--quiet); }.user-result.selected { border-color:var(--accent); background:var(--wash); }
.entitlement-detail,.empty-target { padding:28px; }.target-user h2 { margin:0 0 12px; }.target-user p { overflow-wrap:anywhere; }
.entitlement-stats { display:grid; grid-template-columns:1fr 1fr; gap:20px; padding:20px 0; border-top:1px solid var(--line); border-bottom:1px solid var(--line); margin:24px 0; }
dt { color:var(--quiet); font-size:14px; margin-bottom:7px; }dd { margin:0; font-weight:650; }dd.quiet { font-size:13px; font-weight:400; margin-top:6px; }
fieldset { border:0; padding:0; margin:0; display:grid; gap:12px; }legend { font-size:20px; font-weight:750; padding:0 0 20px; }
fieldset label { font-weight:600; }fieldset input,fieldset select { max-width:360px; }fieldset textarea { width:100%; max-width:680px; }fieldset .primary { justify-self:start; margin-top:8px; }
.presets { display:flex; gap:8px; flex-wrap:wrap; }.presets .button { font-size:14px; padding:7px 12px; }.confirm-grant,.recovery { background:#fff8ed; border-left:4px solid #ac6b1b; padding:20px; margin:24px 0; overflow-wrap:anywhere; }
.confirm-grant h3,.recovery h2 { margin:0 0 14px; }.grant-receipt { border-left:4px solid #287547; background:#f0f7f1; padding:22px; margin-top:24px; overflow-wrap:anywhere; }
.entitlement-history { margin-top:32px; }.entitlement-history .table-wrap { overflow-x:auto; }.entitlement-history table { min-width:850px; }small { display:block; color:var(--quiet); margin-top:6px; font-size:12px; overflow-wrap:anywhere; }td { vertical-align:top; }td:nth-child(3) { max-width:360px; overflow-wrap:anywhere; }
.pagination { display:flex; gap:12px; align-items:center; margin-top:16px; }.timezone { font-size:13px; margin-top:24px; }
@media(max-width:850px) { .entitlement-workspace { grid-template-columns:1fr; }.user-results { border-right:0; border-bottom:1px solid var(--line); }.entitlement-detail,.empty-target { padding:20px; }.entitlement-stats { grid-template-columns:1fr; } }
</style>
