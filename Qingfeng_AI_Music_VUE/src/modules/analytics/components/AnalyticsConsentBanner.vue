<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { analyticsEnabled, syncAnalyticsStorage } from '../../../shared/analytics/track'
import { useAnalyticsConsent } from '../../../shared/analytics/useAnalyticsConsent'
import { acceptDiagnostics, diagnosticAccepted, diagnosticCleanupNeeded, clearDiagnosticCleanup, diagnosticGranted, diagnosticToken, clearDiagnosticToken, setDiagnosticToken } from '../../../shared/analytics/diagnostic-consent'
import { currentCreatorId, ensureCreator, requestJson } from '../../../shared/http/api-client'

const { isUndecided, isAccepted, accept, reject, sync, settingsOpen, closeSettings, privacyIssue } = useAnalyticsConsent()
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
const offline = () => navigator.onLine === false
const dismissed = ref(false), customizing = ref(false), draftAnalytics = ref(false), draftDiagnostics = ref(false)
const pending = ref(0), error = ref(''), notice = ref(''), cleanupPending = ref(false), cleanupFailed = ref(false)
const busy = computed(() => pending.value > 0)
const visible = computed(() => settingsOpen.value || (!dismissed.value && (busy.value || isUndecided.value)))
const card = ref<HTMLElement>(), space = ref(0)
const REVOKED_KEY = 'qf.diagnostics.revokedAt'
let revision = 0, revoking: Promise<boolean> | undefined, opener: HTMLElement | undefined

function close() { dismissed.value = true; closeSettings(); opener?.focus({ preventScroll: true }) }
function customize() {
  draftAnalytics.value = isAccepted.value
  draftDiagnostics.value = diagnosticAccepted()
  customizing.value = true
}
watch(draftAnalytics, value => { if (!value) draftDiagnostics.value = false })
watch(diagnosticAccepted, accepted => { if (!accepted) draftDiagnostics.value = false })

function revoke(): Promise<boolean> {
  revision++
  clearDiagnosticToken() // Stop all diagnostic headers before attempting server cleanup.
  if (revoking) return revoking
  pending.value++; error.value = ''; cleanupFailed.value = false; privacyIssue.value = ''
  revoking = (async () => {
    try {
      await ensureCreator()
      const result = await requestJson<{ deleted?: boolean; revoked?: boolean; cleanupStatus?: string }>('app/analytics/trace-consent', 'DELETE')
      if (result.deleted !== true && !(result.revoked === true && result.cleanupStatus === 'PENDING')) throw new Error('Unconfirmed deletion')
      clearDiagnosticCleanup()
      cleanupPending.value = result.cleanupStatus === 'PENDING'
      notice.value = cleanupPending.value
        ? tr('诊断已关闭，服务端记录正在清理。', 'Diagnostics are off; server records are being deleted.')
        : tr('诊断已关闭，服务端记录已清除。', 'Diagnostics are off; server records have been deleted.')
      return true
    } catch {
      cleanupFailed.value = true
      privacyIssue.value = 'cleanup-unconfirmed'
      error.value = tr('诊断已停止发送，但未能确认删除服务端记录，请重试清理。', 'Diagnostic sending has stopped, but server deletion could not be confirmed. Please retry cleanup.')
      return false
    } finally { pending.value--; revoking = undefined }
  })()
  return revoking
}

async function enableDiagnostics(): Promise<boolean> {
  const started = revision
  pending.value++; error.value = ''; notice.value = ''
  try {
    if (!analyticsEnabled() || offline()) throw new Error('Unavailable')
    await ensureCreator()
    if (started !== revision || !analyticsEnabled()) return false
    const owner = currentCreatorId()
    const result = await requestJson<{ enabled: boolean; token: string }>('app/analytics/trace-consent', 'POST', {})
    if (owner !== currentCreatorId()) { clearDiagnosticToken(); throw new Error('Account changed') }
    if (offline()) throw new Error('Offline')
    if (result.enabled !== true || typeof result.token !== 'string' || !result.token.trim()) throw new Error('Unavailable')
    if (started !== revision || !analyticsEnabled()) {
      // A pending DELETE may have run before this late POST on the server.
      if (revoking) await revoking
      await revoke(); return false
    }
    setDiagnosticToken(result.token)
    return true
  } catch {
    if (started === revision) {
      clearDiagnosticToken(true); privacyIssue.value = 'diagnostics-unavailable'
      error.value = tr('性能诊断当前不可用，未开启。请稍后重试。', 'Performance diagnostics are unavailable and remain off. Please try again later.')
    }
    return false
  } finally { pending.value-- }
}

async function verify() {
  const current = diagnosticToken()
  if (!current && diagnosticGranted()) { await revoke(); return }
  if (!current && !cleanupPending.value) return
  try {
    const result = await requestJson<{ authorized: boolean; cleanupStatus?: string }>('app/analytics/trace-consent')
    if (result.cleanupStatus === 'COMPLETE' && cleanupPending.value) {
      cleanupPending.value = false
      notice.value = tr('诊断记录清理已确认完成，延迟数据将继续自动清理。', 'Current diagnostic records are confirmed deleted; delayed data will continue to be removed.')
    }
    if (current && diagnosticToken() === current && result.authorized !== true) {
      clearDiagnosticToken(); draftDiagnostics.value = false
      privacyIssue.value = 'diagnostics-unavailable'
      error.value = tr('诊断授权已失效，已停止发送；需再次同意才能开启。', 'Diagnostic authorization expired. Sending has stopped; consent is required to enable it again.')
    }
  } catch {
    if (current && diagnosticToken() === current) {
      clearDiagnosticToken(); draftDiagnostics.value = false
      privacyIssue.value = 'diagnostics-unavailable'
      error.value = tr('无法确认诊断授权，已停止发送。请稍后重试。', 'Diagnostic authorization could not be verified. Sending has stopped; please try again later.')
    }
  }
}

function stopDiagnostics() {
  // Broadcast withdrawals only; grants are never persisted or shared between tabs.
  try { localStorage.setItem(REVOKED_KEY, `${Date.now()}-${Math.random()}`) } catch { /* 本页仍立即停止。 */ }
  if (diagnosticGranted() || diagnosticCleanupNeeded() || busy.value || cleanupPending.value || cleanupFailed.value) return revoke()
  clearDiagnosticToken()
  return Promise.resolve(true)
}
async function save(analysis: boolean, diagnostics: boolean) {
  privacyIssue.value = ''
  draftAnalytics.value = analysis; draftDiagnostics.value = analysis && diagnostics
  if (analysis) accept(); else reject()
  close()
  if (!analysis || !diagnostics) {
    await stopDiagnostics()
  } else if (!diagnosticToken()) {
    acceptDiagnostics()
    await enableDiagnostics()
  }
}
watch(isAccepted, accepted => {
  if (!accepted) {
    if (diagnosticGranted() || busy.value) void revoke()
    else clearDiagnosticToken()
  }
}, { flush: 'sync' })
watch(settingsOpen, async value => {
  if (!value) return
  opener = document.activeElement instanceof HTMLElement ? document.activeElement : undefined
  customize()
  await nextTick(); card.value?.focus({ preventScroll: true })
  void verify()
})
const onStorage = (event: StorageEvent) => {
  if (event.key === 'qf.analytics.optout' || event.key === null) { syncAnalyticsStorage(); sync() }
  if (event.key === REVOKED_KEY || event.key === null) {
    if (diagnosticGranted() || busy.value) void revoke()
    else clearDiagnosticToken()
  }
}
const onOffline = () => {
  if (!diagnosticGranted()) return
  clearDiagnosticToken(); draftDiagnostics.value = false
  privacyIssue.value = 'diagnostics-unavailable'
  error.value = tr('网络不可用，诊断已停止发送。恢复后需重新开启。', 'The network is unavailable. Diagnostic sending has stopped; enable it again after reconnecting.')
}
let timer: ReturnType<typeof setInterval> | undefined, observer: ResizeObserver | undefined
function measure() {
  space.value = card.value ? Math.ceil(card.value.getBoundingClientRect().height + parseFloat(getComputedStyle(card.value).bottom || '0') + 16) : 0
  document.documentElement.style.setProperty('--privacy-card-space', `${space.value}px`)
}
watch([visible, customizing], async () => {
  await nextTick(); observer?.disconnect()
  if (card.value) observer?.observe(card.value)
  measure()
})
onMounted(() => {
  sync()
  window.addEventListener('storage', onStorage); window.addEventListener('offline', onOffline)
  timer = setInterval(() => { if (diagnosticGranted() || cleanupPending.value) void verify() }, 60000)
  if (typeof ResizeObserver !== 'undefined') { observer = new ResizeObserver(measure); if (card.value) observer.observe(card.value) }
  measure()
})
onUnmounted(() => {
  window.removeEventListener('storage', onStorage); window.removeEventListener('offline', onOffline)
  clearInterval(timer); observer?.disconnect(); document.documentElement.style.removeProperty('--privacy-card-space')
})
</script>

<template>
  <div v-if="visible" class="consent-space" :style="{ height: `${space}px` }" aria-hidden="true"></div>
  <section v-if="visible" id="privacy-consent-card" ref="card" class="consent-banner" role="region" aria-labelledby="privacy-consent-title" tabindex="-1" @keydown.esc="close">
    <header class="consent-header">
      <h2 id="privacy-consent-title">{{ tr('帮助改善创作体验', 'Help improve your creative experience') }}</h2>
      <button type="button" class="consent-close" :aria-label="tr('关闭隐私设置', 'Close privacy settings')" @click="close">×</button>
    </header>
    <p class="consent-text">{{ tr('页面访问与停留时长用于优化功能，性能耗时用于排查卡顿。性能诊断会关联当前账号。拒绝不影响创作。', 'Page visits and time spent help improve features; performance timings help investigate slowdowns. Performance diagnostics are linked to your current account. Declining does not affect creation.') }}</p>
    <div class="consent-actions">
      <button class="consent-choice" type="button" :disabled="busy" @click="save(true, true)">{{ tr('全部同意', 'Accept all') }}</button>
      <button class="consent-choice" type="button" @click="save(false, false)">{{ tr('全部拒绝', 'Reject all') }}</button>
      <button class="consent-customize" type="button" :aria-expanded="customizing" aria-controls="privacy-consent-options" @click="customizing ? customizing = false : customize()">{{ tr('自定义', 'Customize') }}</button>
    </div>
    <div v-if="customizing" id="privacy-consent-options" class="consent-options">
      <label class="consent-option">
        <span><strong>{{ tr('使用分析', 'Usage analytics') }}</strong><small>{{ tr('收集页面、来源、停留与播放加载耗时、随机访客/会话标识及国家信息；登录后关联账号。', 'Collects page visits, referrers, time spent, playback loading timings, random visitor/session IDs and country. Linked to your account when signed in.') }}</small></span>
        <input v-model="draftAnalytics" type="checkbox" role="switch" :aria-label="tr('使用分析', 'Usage analytics')">
      </label>
      <label class="consent-option">
        <span><strong>{{ tr('性能诊断', 'Performance diagnostics') }}</strong><small>{{ tr('关联当前账号，记录请求路径、状态与请求、数据库、生成服务耗时，以及脱敏 SQL 模板/指纹；不采集请求内容或 SQL 参数。', 'Linked to your current account. Records request routes, status, request/database/generation timings and sanitized SQL templates/fingerprints; excludes request content and SQL parameters.') }}</small></span>
        <input v-model="draftDiagnostics" type="checkbox" role="switch" :disabled="!draftAnalytics" :aria-label="tr('性能诊断', 'Performance diagnostics')" aria-describedby="diagnostic-consent-limits">
      </label>
      <p id="diagnostic-consent-limits" class="consent-detail">{{ tr('诊断需先同意使用分析，关闭分析会同时停止诊断。诊断仅本页面有效，最长 24 小时；刷新后需重新同意。两项默认关闭，旧的分析同意不会开启诊断。', 'Diagnostics require usage analytics consent; turning analytics off also stops diagnostics. Diagnostic consent applies only to this page for up to 24 hours; refreshing requires new consent. Both default to off. Earlier analytics consent never enables diagnostics.') }}</p>
      <p class="consent-detail">{{ tr('以上可选采集不包含歌词、邮箱或手机号；服务自身仍可能记录不关联账号的运行汇总。', 'These optional collections exclude lyrics, email addresses and phone numbers. The service may still keep operational aggregates without account links.') }} <a href="/legal/privacy.html">{{ tr('隐私政策', 'Privacy policy') }}</a></p>
      <p class="consent-detail" role="status">{{ isAccepted && analyticsEnabled() ? tr('已同意使用分析', 'Usage analytics accepted') : tr('使用分析未采集', 'Usage analytics is not collecting') }} · {{ diagnosticToken() ? tr('本页面诊断已开启', 'Diagnostics are enabled for this page') : diagnosticAccepted() ? tr('已同意性能诊断，当前未开启', 'Performance diagnostics accepted, currently off') : tr('性能诊断未开启', 'Performance diagnostics are off') }}</p>
      <button class="consent-save" type="button" :disabled="busy" @click="save(draftAnalytics, draftDiagnostics)">{{ tr('保存选择', 'Save choices') }}</button>
    </div>
    <p v-if="busy" class="consent-detail" role="status">{{ tr('正在确认设置…', 'Confirming settings…') }}</p>
    <p v-if="notice" class="consent-detail" role="status">{{ notice }}</p>
    <p v-if="error" class="consent-error" role="alert">{{ error }} <button v-if="cleanupFailed" type="button" :disabled="busy" @click="revoke">{{ tr('重试清理', 'Retry cleanup') }}</button></p>
  </section>
</template>

<style scoped>
.consent-space { flex:none; }
.consent-banner { position:fixed; z-index:45; inset-inline:16px; bottom:16px; width:min(680px, calc(100% - 32px)); max-height:calc(100dvh - 100px); box-sizing:border-box; overflow-y:auto; overscroll-behavior:contain; margin-inline:auto; padding:18px 22px; border:1px solid #f2d7cf; border-radius:20px; background:#fff; color:#302621; box-shadow:0 8px 32px #643a2524; font-size:13px; line-height:1.6; }
.consent-header { display:flex; align-items:center; justify-content:space-between; gap:12px; }
.consent-header h2 { margin:0; color:#b93627; font-size:17px; line-height:1.4; }
.consent-close { display:grid; place-items:center; flex:none; width:32px; height:32px; border:0; border-radius:50%; background:transparent; color:#77645c; font-size:24px; cursor:pointer; }
.consent-text { margin:6px 0 14px; }
.consent-actions { display:grid; grid-template-columns:1fr 1fr auto; gap:10px; }
.consent-choice,.consent-save { min-height:44px; border:1px solid #ed9b8c; border-radius:10px; padding:8px 16px; background:#fff0ed; color:#a72e20; font:inherit; font-weight:600; cursor:pointer; }
.consent-choice:hover,.consent-save:hover { background:#ffe1d9; }
.consent-customize { min-height:44px; border:0; padding:8px 10px; background:transparent; color:#a72e20; text-decoration:underline; text-underline-offset:3px; font:inherit; cursor:pointer; }
.consent-banner button:focus-visible,.consent-banner input:focus-visible,.consent-banner a:focus-visible { outline:2px solid #b93627; outline-offset:3px; }
.consent-banner button:disabled { opacity:.55; cursor:wait; }
.consent-options { margin-top:16px; padding-top:4px; border-top:1px solid #f1e4df; }
.consent-option { display:flex; gap:20px; align-items:center; justify-content:space-between; padding:12px 0; cursor:pointer; }
.consent-option strong,.consent-option small { display:block; }
.consent-option strong { font-size:14px; }
.consent-option small { margin-top:4px; color:#75645d; font-size:12px; line-height:1.6; }
.consent-option input { flex:none; width:20px; height:20px; margin:10px; accent-color:#bd3825; cursor:pointer; }
.consent-option input:disabled { cursor:not-allowed; }
.consent-detail { margin:8px 0 0; color:#75645d; font-size:12px; }
.consent-detail a,.consent-error button { color:#a72e20; text-decoration:underline; text-underline-offset:3px; }
.consent-save { width:100%; margin-top:12px; }
.consent-error { margin:10px 0 0; color:#a72e20; }
.consent-error button { border:0; padding:4px; background:transparent; font:inherit; cursor:pointer; }
:global(html) { scroll-padding-bottom:var(--privacy-card-space, 0px); }
:global(.has-preview) .consent-banner { bottom:calc(var(--player-clearance, 160px) + 16px); max-height:calc(100dvh - var(--player-clearance, 160px) - 100px); }
@media (max-width:600px) {
  .consent-banner { inset-inline:12px; bottom:max(12px, env(safe-area-inset-bottom)); width:calc(100% - 24px); padding:14px 16px; border-radius:16px; }
  .consent-header h2 { font-size:16px; }
  .consent-close { width:36px; height:36px; }
  .consent-actions { gap:8px; }
  .consent-choice { padding-inline:8px; }
  .consent-customize { padding-inline:4px; }
}
</style>
