<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, ensureCreator, requestJson } from '../../shared/http/api-client'
import SummitCertificate from './SummitCertificate.vue'
import SummitMedal from './SummitMedal.vue'
import SummitGift from './SummitGift.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
import type { SummitReward } from './rewards'
import type { CreatorCertificate } from './certificate'
import { formatDate, t } from '../../shared/i18n'

const props = withDefaults(defineProps<{ workId?: string; celebrate?: boolean; artistId?: string | null }>(), { celebrate: true })
type Reward = SummitReward
type PickupCode = { code: string; expiresAt: string; badgeNumber: string }
const reward = ref<Reward>()
const certificate = ref<CreatorCertificate>()
const certificateDialog = ref<HTMLDialogElement>()
const pickup = ref<PickupCode>()
const error = ref('')
const busy = ref(false)
const celebration = ref<HTMLDialogElement>()
const pickupDialog = ref<HTMLDialogElement>()
const now = ref(Date.now())
const remaining = computed(() => pickup.value ? Math.max(0, Math.ceil((Date.parse(pickup.value.expiresAt) - now.value) / 1000)) : 0)
const visible = computed(() => reward.value && ['AWARDED', 'CLAIMED'].includes(reward.value.state))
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
    if (reward.value?.state !== 'AWARDED' || !reward.value.claimOpen) { pickup.value = undefined; clearInterval(tickTimer) }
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
  pickup.value = undefined
  await nextTick()
  if (disposed || version !== contextVersion) return
  if (!pickupDialog.value?.open) pickupDialog.value?.showModal()
  try {
    await ensureCreator()
    const next = await requestJson<PickupCode>('app/summit/reward/code', 'POST', {})
    if (disposed || version !== contextVersion) return
    pickup.value = next
    now.value = Date.now()
    await nextTick()
    clearInterval(tickTimer)
    tickTimer = setInterval(() => { now.value = Date.now() }, 1000)
  } catch (cause) {
    if (disposed || version !== contextVersion) return
    error.value = cause instanceof ApiError ? cause.message : '领取码暂时无法读取，请重试。'
    void refresh()
  } finally { if (!disposed && version === contextVersion) busy.value = false }
}

function resetContext() {
  contextVersion++
  clearInterval(tickTimer)
  celebration.value?.close()
  certificateDialog.value?.close()
  pickupDialog.value?.close()
  certificate.value = undefined
  reward.value = undefined
  pickup.value = undefined
  busy.value = false
  error.value = ''
  void refresh()
}

function clearCode() {
  pickup.value = undefined
  clearInterval(tickTimer)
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
  <section v-if="certificate || visible || error" class="summit-reward" :aria-label="t('我的峰会纪念')">
    <section v-if="visible && reward" class="reward-gift-section">
      <div class="reward-section-title"><h2>{{ t('我的现场礼物') }}</h2><span>{{ t('仅自己可见') }}</span></div>
      <SummitGift :reward="reward" :busy="busy" @pickup="showCode" />
    </section>
    <section v-if="certificate" class="reward-honor-section">
      <h2>{{ t('我的勋章') }}</h2>
      <button class="reward-honor-record" type="button" @click="certificateDialog?.showModal()">
        <span class="reward-honor-art"><SummitMedal /></span>
        <span class="reward-honor-copy"><strong>{{ t('纽约峰会创作勋章') }}</strong><small>{{ formatDate(certificate.issuedAt) }}</small><b>{{ t('查看纪念证书') }} <NavIcon name="arrow" /></b></span>
      </button>
      <p class="reward-profile-link"><RouterLink :to="artistId ? '/artist/' + encodeURIComponent(artistId) : '/profile'">{{ t(artistId ? '在公开歌手页展示' : '已自动存入我的资料') }} <NavIcon name="chevron-right" /></RouterLink></p>
    </section>
    <p v-if="error" role="alert" class="reward-error">{{ t(error) }} <button class="text-button" @click="refresh">{{ t('重试') }}</button></p>
    <dialog ref="celebration" class="reward-celebration" :aria-label="t('首歌创作勋章')">
      <button class="reward-close" type="button" :aria-label="t('关闭')" @click="celebration?.close()"><NavIcon name="close" /></button>
      <div class="reward-celebration-art">
        <div class="reward-medal"><SummitMedal /></div>
        <div class="reward-art-title"><span lang="en">New York</span><span lang="en">AI Summit 2026</span></div>
      </div>
      <div class="reward-celebration-copy">
        <p class="reward-finished">{{ t('首歌创作完成') }}</p>
        <h2>{{ t('你获得了纽约创作勋章') }}</h2>
        <p>{{ t('纪念证书已自动存入「我的资料」。') }}</p>
        <SummitGift v-if="visible && reward" :reward="reward" :busy="busy" @pickup="showCode" />
        <RouterLink to="/profile" class="reward-profile-action" @click="celebration?.close()">{{ t('去我的资料查看勋章') }} <NavIcon name="arrow" /></RouterLink>
      </div>
    </dialog>
    <dialog ref="pickupDialog" class="reward-code-dialog" :aria-label="t('熊猫领取凭证')" @close="clearCode">
      <button class="reward-close" type="button" :aria-label="t('关闭')" @click="pickupDialog?.close()"><NavIcon name="close" /></button>
      <p class="reward-finished">{{ t('我的现场礼物') }}</p><h2>{{ t('熊猫领取凭证') }}</h2>
      <SummitGift v-if="reward" :reward="reward" :busy="busy" @pickup="showCode" class="code-gift" />
      <div v-if="reward?.state === 'CLAIMED'" class="reward-code-state">{{ t('挂件已领取') }}<p>{{ t('你的勋章和证书继续保留。') }}</p></div>
      <template v-else-if="reward?.claimOpen && reward.state === 'AWARDED'">
        <p>{{ t('向现场工作人员出示') }}</p>
        <strong v-if="pickup && remaining" class="reward-code" aria-live="off">{{ pickup.code.slice(0,3) }} {{ pickup.code.slice(3) }}</strong>
        <p v-if="pickup && remaining" class="reward-hint">{{ t('领取码 {seconds} 秒后过期', { seconds: remaining }) }}</p>
        <p v-else role="status">{{ t(busy ? '正在获取领取码…' : '领取码已过期，请重新获取') }}</p>
        <button v-if="!busy && !remaining" class="button creation-primary" type="button" @click="showCode">{{ t('重新获取领取码') }}</button>
        <p class="reward-hint">{{ t('由工作人员核销后交付挂件，每份凭证可领 1 个。') }}</p>
      </template>
      <p v-else>{{ t('挂件领取已关闭') }}</p>
      <p v-if="error" role="alert" class="reward-error">{{ t(error) }}</p>
      <button class="text-button" type="button" @click="pickupDialog?.close()">{{ t('返回') }}</button>
    </dialog>
    <dialog ref="certificateDialog" class="certificate-dialog" :aria-label="t('音乐创作者纪念证书')">
      <button type="button" class="text-button certificate-close" @click="certificateDialog?.close()">{{ t('关闭') }}</button>
      <SummitCertificate v-if="certificate" :certificate="certificate" />
    </dialog>
  </section>
</template>
<style scoped>
.summit-reward { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:22px; margin:0 0 24px; color:#231e23; }
.summit-reward h2 { margin:0 0 10px; font-size:18px; line-height:1.3; }
.reward-gift-section { order:1; }
.reward-section-title { display:flex; align-items:baseline; justify-content:space-between; gap:8px; }
.reward-section-title>span { font-size:12px; color:#71696d; }
.reward-honor-record { display:flex; align-items:stretch; width:100%; padding:0; border:1px solid #e9e3e1; border-radius:10px; background:#fbf9f8; color:#231e23; text-align:left; overflow:hidden; cursor:pointer; }
.reward-honor-art { display:grid; place-items:center; width:118px; flex:none; min-height:112px; background:linear-gradient(0deg,#12162888,transparent),url('/brand/events/new-york-2026/playlist-sunset.webp') center/cover; }
.reward-honor-art :deep(.summit-medal) { width:75px; }
.reward-honor-art :deep(.medal-city),.reward-honor-art :deep(.medal-year) { display:none; }
.reward-honor-copy { display:flex; flex-direction:column; justify-content:center; gap:5px; padding:14px; }
.reward-honor-copy strong { font-size:16px; }
.reward-honor-copy small { color:#71696d; font-size:12px; }
.reward-honor-copy b { color:#ba3022; font-size:12px; display:flex; gap:5px; align-items:center; }
.reward-honor-copy :deep(svg),.reward-profile-link :deep(svg),.reward-profile-action :deep(svg) { width:14px; height:14px; }
.reward-profile-link { margin:7px 0 0; }
.reward-profile-link a { display:inline-flex; align-items:center; gap:4px; font-size:12px; color:#71696d; }
.reward-error { grid-column:1/-1; color:#a51e15; font-size:13px; }
dialog { color:#231e23; background:#fff; border:1px solid #e4e2de; border-radius:17px; max-height:calc(100svh - 24px); overflow:auto; }
dialog::backdrop { background:#211b2266; backdrop-filter:blur(3px); }
.reward-celebration { width:min(756px,calc(100% - 28px)); padding:0; }
.reward-celebration[open] { display:grid; grid-template-columns:minmax(0,.78fr) minmax(0,1.22fr); }
.reward-close { position:absolute; right:9px; top:9px; width:36px; height:36px; display:grid; place-items:center; border:0; border-radius:50%; background:#fff; color:#5e565c; cursor:pointer; z-index:1; }
.reward-close :deep(svg) { width:18px; height:18px; }
.reward-celebration-art { min-height:345px; display:flex; flex-direction:column; align-items:center; justify-content:space-around; gap:20px; padding:32px 15px; color:#fff8ed; background:linear-gradient(0deg,#12162899,transparent 64%),url('/brand/events/new-york-2026/playlist-sunset.webp') center/cover; }
.reward-medal { width:166px; max-width:85%; }
.reward-art-title { display:grid; text-align:center; gap:4px; }
.reward-art-title span:first-child { font:italic 500 51px/1.05 Georgia,serif; letter-spacing:-.07em; }
.reward-art-title span:last-child { font-size:13px; font-weight:600; letter-spacing:.05em; }
.reward-celebration-copy { padding:36px 27px 18px; align-self:center; }
.reward-finished { color:#ba3022; font-size:13px; font-weight:650; margin:0 0 7px; }
.reward-celebration-copy h2 { font-size:27px; letter-spacing:-.035em; margin:0 0 8px; }
.reward-celebration-copy>p:not(.reward-finished) { color:#5e565c; font-size:14px; margin:0 0 19px; }
.reward-profile-action { display:flex; align-items:center; justify-content:center; gap:7px; min-height:40px; margin-top:8px; font-size:13px; font-weight:650; color:#5e565c; }
.reward-code-dialog { width:min(410px,calc(100% - 24px)); padding:34px 23px 16px; text-align:center; }
.reward-code-dialog .code-gift { margin:16px 0; }
.code-gift :deep(.gift-action) { display:none; }
.reward-code-dialog p { font-size:13px; line-height:1.55; }
.reward-code { display:block; font:700 46px/1.4 'Courier New',monospace; font-variant-numeric:tabular-nums; }
.reward-hint { color:#66574f; }
.reward-code-dialog .text-button { min-height:40px; }
.certificate-dialog { width:min(460px,calc(100% - 24px)); padding:12px; }
.certificate-close { display:block; margin-left:auto; min-height:36px; }
@media(max-width:720px) { .summit-reward { grid-template-columns:1fr; gap:17px; } .reward-gift-section { order:-1; } }
@media(max-width:520px) {
  .reward-celebration { margin:auto auto 0; width:calc(100% - 16px); max-height:94svh; border-radius:17px 17px 0 0; }
  .reward-celebration[open] { display:block; }
  .reward-celebration-art { min-height:0; flex-direction:row; justify-content:flex-start; padding:13px 19px; gap:13px; }
  .reward-medal { width:61px; flex:none; }
  .reward-art-title { text-align:left; }
  .reward-art-title span:first-child { font-size:29px; }
  .reward-art-title span:last-child { font-size:11px; }
  .reward-celebration .reward-close { background:#0c1223aa; color:#fff; }
  .reward-celebration-copy { padding:16px 16px 8px; }
  .reward-celebration-copy h2 { font-size:23px; margin-bottom:5px; }
  .reward-celebration-copy>p:not(.reward-finished) { font-size:13px; margin-bottom:12px; }
  .reward-profile-action { margin-top:3px; }
}
</style>
