<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, ensureCreator, requestJson } from '../../shared/http/api-client'
import SummitCertificate from './SummitCertificate.vue'
import type { CreatorCertificate } from './certificate'
import { formatDate, t } from '../../shared/i18n'

const props = withDefaults(defineProps<{ workId?: string; celebrate?: boolean }>(), { celebrate: true })
type Reward = { state: 'HIDDEN' | 'PENDING' | 'CLOSED' | 'SOLD_OUT' | 'AWARDED' | 'CLAIMED'
  id: string | null; badgeNumber: string | null; workId: string | null; songTitle: string | null
  awardedAt: string | null; claimedAt: string | null; acknowledged: boolean; claimOpen: boolean }
type PickupCode = { code: string; expiresAt: string; badgeNumber: string }
const reward = ref<Reward>()
const certificate = ref<CreatorCertificate>()
const certificateDialog = ref<HTMLDialogElement>()
const pickup = ref<PickupCode>()
const error = ref('')
const busy = ref(false)
const celebration = ref<HTMLDialogElement>()
const card = ref<HTMLElement>()
const now = ref(Date.now())
const remaining = computed(() => pickup.value ? Math.max(0, Math.ceil((Date.parse(pickup.value.expiresAt) - now.value) / 1000)) : 0)
const visible = computed(() => reward.value && ['AWARDED', 'CLAIMED', 'SOLD_OUT'].includes(reward.value.state))
let disposed = false, sequence = 0
let contextVersion = 0
let refreshTimer: ReturnType<typeof setTimeout> | undefined
let tickTimer: ReturnType<typeof setInterval> | undefined

async function refresh() {
  clearTimeout(refreshTimer)
  const turn = ++sequence
  const current = () => !disposed && sequence === turn
  try {
    await ensureCreator()
    const query = props.workId ? '?work=' + encodeURIComponent(props.workId) : ''
    const [voucherResult, certificateResult] = await Promise.allSettled([
      requestJson<Reward>('app/summit/reward' + query),
      certificate.value ? Promise.resolve({ certificate: certificate.value })
        : requestJson<{ certificate: CreatorCertificate | null }>('app/summit/reward/certificate' + query),
    ])
    if (!current()) return
    if (voucherResult.status === 'fulfilled') reward.value = voucherResult.value
    if (certificateResult.status === 'fulfilled') certificate.value = certificateResult.value.certificate ?? undefined
    error.value = voucherResult.status === 'rejected' || certificateResult.status === 'rejected' ? '峰会纪念信息暂时无法读取，请重试。' : ''
    if (reward.value?.state === 'CLAIMED') { pickup.value = undefined; clearInterval(tickTimer) }
    if (certificate.value && props.celebrate && !certificate.value.acknowledged) {
      const response = await requestJson<{ show: boolean }>('app/summit/reward/certificate-acknowledge', 'POST', {})
      if (!current()) return
      certificate.value.acknowledged = true
      if (response.show) {
        await nextTick()
        if (current() && !celebration.value?.open) celebration.value?.showModal()
      }
    }
  } catch {
    if (!current()) return
    error.value = '峰会纪念信息暂时无法读取，请重试。'
  }
  if (current() && (error.value || reward.value?.state === 'AWARDED' && reward.value.claimOpen || reward.value?.state === 'PENDING' && !certificate.value))
    refreshTimer = setTimeout(() => { if (document.visibilityState === 'visible') void refresh(); else refreshTimer = setTimeout(refresh, 5000) }, 5000)
}

async function showCode() {
  if (busy.value) return
  const version = contextVersion
  busy.value = true
  error.value = ''
  celebration.value?.close()
  try {
    await ensureCreator()
    const next = await requestJson<PickupCode>('app/summit/reward/code', 'POST', {})
    if (disposed || version !== contextVersion) return
    pickup.value = next
    now.value = Date.now()
    await nextTick()
    if (window.matchMedia('(max-width: 720px)').matches) card.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    clearInterval(tickTimer)
    tickTimer = setInterval(() => { now.value = Date.now() }, 1000)
  } catch (cause) {
    if (disposed || version !== contextVersion) return
    error.value = cause instanceof ApiError ? cause.message : '领取码暂时无法读取，请重试。'
    if (cause instanceof ApiError && cause.code === 'SUMMIT_REWARD_CLAIMED') void refresh()
  } finally { if (!disposed && version === contextVersion) busy.value = false }
}

function resetContext() {
  contextVersion++
  clearInterval(tickTimer)
  celebration.value?.close()
  certificateDialog.value?.close()
  certificate.value = undefined
  reward.value = undefined
  pickup.value = undefined
  busy.value = false
  error.value = ''
  void refresh()
}

onMounted(() => {
  window.addEventListener('qingfeng:identity-changed', resetContext)
  void refresh()
})
watch(() => props.workId, resetContext)
onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('qingfeng:identity-changed', resetContext)
  clearTimeout(refreshTimer)
  clearInterval(tickTimer)
})
</script>

<template>
  <section v-if="certificate || visible || error" ref="card" class="summit-reward" :aria-label="t('我的峰会纪念')">
    <template v-if="certificate">
      <h2>{{ t('音乐创作者纪念证书') }}</h2>
      <SummitCertificate :certificate="certificate" compact />
      <button class="button" type="button" @click="certificateDialog?.showModal()">{{ t('查看并保存证书') }}</button>
    </template>
    <template v-if="reward?.state === 'SOLD_OUT'">
      <h2 class="gift-heading">{{ t('纽约峰会纪念礼品') }}</h2>
      <p>{{ t('纪念礼品名额已发完') }}</p>
    </template>
    <template v-else-if="visible">
      <p class="reward-state">{{ t(reward?.state === 'CLAIMED' ? '挂件已领取' : '熊猫挂件领取资格已获得') }}</p>
      <div class="reward-panda" role="img" :aria-label="t('峰会熊猫挂件')" />
      <h2>{{ t('熊猫挂件领取凭证') }}</h2>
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
      <h2 id="reward-celebration-title">{{ t('你的首歌纪念证书已生成') }}</h2>
      <SummitCertificate v-if="certificate" :certificate="certificate" />
      <p v-if="reward?.state === 'AWARDED'">{{ t('你还获得了一份峰会熊猫挂件') }}</p>
      <button type="button" class="button creation-primary" @click="celebration?.close()">{{ t('继续编辑') }}</button>
    </dialog>
    <dialog ref="certificateDialog" class="certificate-dialog" :aria-label="t('音乐创作者纪念证书')">
      <button type="button" class="text-button certificate-close" @click="certificateDialog?.close()">{{ t('关闭') }}</button>
      <SummitCertificate v-if="certificate" :certificate="certificate" />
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
.reward-celebration { width:min(560px,calc(100% - 32px)); padding:20px; overflow-y:auto; background:#fff; color:#2a201b; text-align:center; border:1px solid #eddcd4; border-radius:22px; max-height:calc(100svh - 32px); }
.reward-celebration::backdrop { background:#21151099; }
.reward-celebration .button { display:block; width:100%; margin:16px 0 10px; }
.reward-celebration .text-button { min-height:44px; }
.summit-reward .gift-heading { margin-top:24px; padding-top:16px; border-top:1px solid #eddcd4; }
@media(max-width:720px) { .summit-reward { max-width:none; padding:16px; } }
.certificate-dialog { width:min(700px,calc(100% - 24px)); max-height:94svh; overflow-y:auto; padding:22px; border:1px solid #e4e4e4; border-radius:20px; background:white; }
.certificate-dialog::backdrop { background:#151515aa; }
.certificate-close { display:block; margin-left:auto; min-height:44px; }
.summit-reward > .reward-state:not(:first-child) { margin-top:24px; padding-top:18px; border-top:1px solid #eddcd4; }
</style>
