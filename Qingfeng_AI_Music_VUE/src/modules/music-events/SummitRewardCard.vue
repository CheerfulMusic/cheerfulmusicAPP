<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, ensureCreator, requestJson } from '../../shared/http/api-client'
import { formatDate, t } from '../../shared/i18n'

const props = withDefaults(defineProps<{ workId?: string; celebrate?: boolean }>(), { celebrate: true })
type Reward = { state: 'HIDDEN' | 'PENDING' | 'CLOSED' | 'SOLD_OUT' | 'AWARDED' | 'CLAIMED'
  id: string | null; badgeNumber: string | null; workId: string | null; songTitle: string | null
  awardedAt: string | null; claimedAt: string | null; acknowledged: boolean; claimOpen: boolean }
type PickupCode = { code: string; expiresAt: string; badgeNumber: string }
const reward = ref<Reward>()
const pickup = ref<PickupCode>()
const error = ref('')
const busy = ref(false)
const celebration = ref<HTMLDialogElement>()
const card = ref<HTMLElement>()
const now = ref(Date.now())
const remaining = computed(() => pickup.value ? Math.max(0, Math.ceil((Date.parse(pickup.value.expiresAt) - now.value) / 1000)) : 0)
const visible = computed(() => reward.value && ['AWARDED', 'CLAIMED', 'SOLD_OUT'].includes(reward.value.state))
let disposed = false, sequence = 0
let refreshTimer: ReturnType<typeof setTimeout> | undefined
let tickTimer: ReturnType<typeof setInterval> | undefined

async function refresh() {
  clearTimeout(refreshTimer)
  const turn = ++sequence
  const current = () => !disposed && sequence === turn
  try {
    await ensureCreator()
    const path = 'app/summit/reward' + (props.workId ? '?work=' + encodeURIComponent(props.workId) : '')
    const next = await requestJson<Reward>(path)
    if (!current()) return
    reward.value = next
    error.value = ''
    if (next.state === 'CLAIMED') { pickup.value = undefined; clearInterval(tickTimer) }
    if (next.state === 'AWARDED' && props.celebrate && !next.acknowledged) {
      const response = await requestJson<{ show: boolean }>('app/summit/reward/acknowledge', 'POST', {})
      if (!current()) return
      if (response.show && window.matchMedia('(max-width: 720px)').matches) {
        await nextTick()
        if (current() && !celebration.value?.open) celebration.value?.showModal()
      }
    }
  } catch {
    if (!current()) return
    error.value = '纪念勋章暂时无法读取，请重试。'
  }
  if (current() && (error.value || reward.value?.state === 'AWARDED' || reward.value?.state === 'PENDING'))
    refreshTimer = setTimeout(() => { if (document.visibilityState === 'visible') void refresh(); else refreshTimer = setTimeout(refresh, 5000) }, 5000)
}

async function showCode() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  celebration.value?.close()
  try {
    await ensureCreator()
    const next = await requestJson<PickupCode>('app/summit/reward/code', 'POST', {})
    if (disposed) return
    pickup.value = next
    now.value = Date.now()
    await nextTick()
    if (window.matchMedia('(max-width: 720px)').matches) card.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    clearInterval(tickTimer)
    tickTimer = setInterval(() => { now.value = Date.now() }, 1000)
  } catch (cause) {
    if (disposed) return
    error.value = cause instanceof ApiError ? cause.message : '领取码暂时无法读取，请重试。'
    if (cause instanceof ApiError && cause.code === 'SUMMIT_REWARD_CLAIMED') void refresh()
  } finally { if (!disposed) busy.value = false }
}

onMounted(() => { void refresh() })
watch(() => props.workId, () => { pickup.value = undefined; reward.value = undefined; void refresh() })
onBeforeUnmount(() => { disposed = true; sequence++; clearTimeout(refreshTimer); clearInterval(tickTimer) })
</script>

<template>
  <section v-if="visible || error" ref="card" class="summit-reward" aria-labelledby="summit-reward-title">
    <template v-if="reward?.state === 'SOLD_OUT'">
      <h2 id="summit-reward-title">{{ t('纽约峰会纪念礼品') }}</h2>
      <p>{{ t('纪念礼品名额已发完') }}</p>
    </template>
    <template v-else-if="visible">
      <p class="reward-state">{{ t(reward?.state === 'CLAIMED' ? '挂件已领取' : '首歌勋章已获得') }}</p>
      <div class="reward-panda" role="img" :aria-label="t('峰会熊猫挂件')" />
      <h2 id="summit-reward-title">{{ t('纽约峰会纪念勋章') }}</h2>
      <p class="reward-number">{{ reward?.badgeNumber }}</p>
      <p>{{ t('完成了你的第一首峰会歌曲') }}</p>
      <p v-if="reward?.claimedAt" class="reward-claimed">{{ t('领取时间') }} {{ formatDate(reward.claimedAt) }}</p>
      <div v-else class="reward-pickup">
        <p>{{ t('现场领取熊猫挂件') }}</p>
        <p class="reward-hint">{{ t('每个账号限领一份') }}</p>
        <template v-if="pickup">
          <template v-if="remaining">
            <strong class="reward-code" aria-live="off">{{ pickup.code.slice(0, 3) }} {{ pickup.code.slice(3) }}</strong>
            <p>{{ t('向现场工作人员出示') }}</p>
            <p class="reward-hint">{{ t('领取码 {seconds} 秒后过期', { seconds: remaining }) }}</p>
          </template>
          <p v-else role="status">{{ t('领取码已过期，请重新获取') }}</p>
        </template>
        <button v-if="reward?.claimOpen" type="button" class="button creation-primary" :disabled="busy" @click="showCode">
          {{ t(busy ? '正在获取领取码…' : pickup ? '重新获取领取码' : '查看领取码') }}
        </button>
        <p v-else>{{ t('挂件领取已关闭') }}</p>
      </div>
    </template>
    <p v-if="error" role="alert" class="reward-error">{{ t(error) }} <button class="text-button" @click="refresh">{{ t('重试') }}</button></p>
    <dialog ref="celebration" class="reward-celebration" aria-labelledby="reward-celebration-title">
      <div class="reward-panda" role="img" :aria-label="t('峰会熊猫挂件')" />
      <h2 id="reward-celebration-title">{{ t('首歌纪念勋章已解锁') }}</h2>
      <p>{{ t('纽约 AI 峰会 · 首歌创作者') }}</p>
      <p class="reward-number">{{ reward?.badgeNumber }}</p>
      <button type="button" class="button creation-primary" @click="celebration?.close()">{{ t('继续编辑') }}</button>
      <button v-if="reward?.claimOpen" type="button" class="text-button" @click="showCode">{{ t('现场领取') }}</button>
    </dialog>
  </section>
</template>

<style scoped>
.summit-reward { background:#fffaf7; border:1px solid #eddcd4; border-radius:18px; padding:20px; color:#2a201b; text-align:center; margin-bottom:20px; max-width:420px; }
.summit-reward h2 { margin:6px 0; font-size:20px; line-height:1.35; }
.summit-reward p { margin:7px 0; font-size:14px; line-height:1.5; }
.reward-state { color:#a9281c; font-weight:650; }
.reward-panda { width:120px; height:120px; margin:10px auto; border-radius:18px; background:#fff url('/media/summit-panda.jpg') 49.7% 34.1% / 284% auto no-repeat; }
.reward-number { font-variant-numeric:tabular-nums; color:#a9281c; font-weight:650; }
.reward-pickup { border-top:1px dashed #e5cfc3; margin-top:16px; padding-top:12px; }
.reward-pickup .button { width:100%; margin-top:10px; }
.reward-code { display:block; font-size:32px; letter-spacing:.13em; margin:12px 0; font-variant-numeric:tabular-nums; }
.reward-hint,.reward-claimed { color:#66574f; }
.reward-error { color:#a51e15; }
.reward-celebration { width:min(380px,calc(100% - 32px)); padding:24px; background:#fffaf7; color:#2a201b; text-align:center; border:1px solid #eddcd4; border-radius:22px; max-height:calc(100svh - 32px); }
.reward-celebration::backdrop { background:#21151099; }
.reward-celebration .button { display:block; width:100%; margin:16px 0 10px; }
.reward-celebration .text-button { min-height:44px; }
@media(max-width:720px) { .summit-reward { max-width:none; padding:16px; } }
</style>
