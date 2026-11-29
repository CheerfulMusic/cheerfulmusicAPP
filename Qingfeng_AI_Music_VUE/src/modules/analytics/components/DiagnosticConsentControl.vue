<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { analyticsEnabled } from '../../../shared/analytics/track'
import { useAnalyticsConsent } from '../../../shared/analytics/useAnalyticsConsent'
import { diagnosticGranted, diagnosticToken, clearDiagnosticToken, setDiagnosticToken } from '../../../shared/analytics/diagnostic-consent'
import { ensureCreator, requestJson } from '../../../shared/http/api-client'

const { isAccepted, sync } = useAnalyticsConsent()
const open = ref(false), pending = ref(0), error = ref('')
const cleanupPending = ref(false), notice = ref('')
const busy = computed(() => pending.value > 0)
let revision = 0
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
async function revoke() {
  revision++
  clearDiagnosticToken() // Stop sending immediately even if the network request fails.
  pending.value++; error.value = ''
  try {
    await ensureCreator()
    const result = await requestJson<{ deleted?: boolean; revoked?: boolean; cleanupStatus?: string }>('app/analytics/trace-consent', 'DELETE')
    cleanupPending.value = result.cleanupStatus === 'PENDING'
    notice.value = cleanupPending.value ? tr('已关闭诊断，服务端记录正在清理。', 'Diagnostics are off; server records are being deleted.') : tr('诊断记录已清除。', 'Diagnostic records have been deleted.')
  } catch { error.value = tr('未能确认删除服务端诊断记录，请重试。', 'Could not confirm deletion of server diagnostic records. Please retry.') }
  finally { pending.value-- }
}
async function accept() {
  const started = revision
  pending.value++; error.value = ''
  try {
    if (!analyticsEnabled()) throw new Error('Analytics disabled')
    await ensureCreator()
    if (started !== revision || !analyticsEnabled()) return
    const result = await requestJson<{ enabled: boolean; token: string }>('app/analytics/trace-consent', 'POST', {})
    if (!result.enabled || typeof result.token !== 'string' || !result.token) throw new Error('Unavailable')
    if (started !== revision || !analyticsEnabled()) { await revoke(); return }
    setDiagnosticToken(result.token)
  } catch { error.value = tr('诊断追踪当前不可用，请稍后重试。', 'Diagnostic tracing is unavailable. Please try again later.') }
  finally { pending.value-- }
}
async function verify() {
  const current = diagnosticToken()
  if (!current && diagnosticGranted()) { await revoke(); return }
  if (!current && !cleanupPending.value) return
  try {
    const result = await requestJson<{ authorized: boolean; cleanupStatus?: string }>('app/analytics/trace-consent')
    if (result.cleanupStatus === 'COMPLETE' && cleanupPending.value) { cleanupPending.value = false; notice.value = tr('诊断记录清理已确认完成，延迟数据将继续自动清理。', 'Current diagnostic records are confirmed deleted; delayed data will continue to be removed.') }
    if (current && diagnosticToken() === current && !result.authorized) { clearDiagnosticToken(); error.value = tr('授权已失效，请重新开启。', 'Authorization expired. Please enable it again.') }
  } catch {
    if (diagnosticToken() === current) { clearDiagnosticToken(); error.value = tr('无法确认诊断授权，已停止发送。', 'Authorization could not be verified; sending has stopped.') }
  }
}
watch(isAccepted, (accepted) => { if (!accepted && (diagnosticGranted() || busy.value)) void revoke() })
watch(open, value => { if (value && diagnosticGranted()) void verify() })
const onStorage = (event: StorageEvent) => { if (event.key === 'qf.analytics.optout' || event.key === null) sync() }
let timer: ReturnType<typeof setInterval> | undefined
onMounted(() => { window.addEventListener('storage', onStorage); timer = setInterval(() => { if (diagnosticGranted() || cleanupPending.value) void verify() }, 60000) })
onUnmounted(() => { window.removeEventListener('storage', onStorage); clearInterval(timer) })
</script>

<template>
  <div class="diagnostic-control">
    <button type="button" class="link" @click="open = !open">{{ tr('请求诊断设置', 'Request diagnostics') }}</button>
    <section v-if="open" class="panel" :aria-label="tr('请求诊断设置', 'Request diagnostics')">
      <p>{{ tr('可选择分享与当前账号关联的请求和数据库操作耗时，帮助排查性能问题。不会记录请求内容或 SQL 参数。拒绝不影响使用；刷新页面后需重新开启。', 'You can share request and database operation timings associated with your account to help diagnose performance. Request content and SQL parameters are not recorded. Declining does not affect use; you must enable it again after refreshing.') }}</p>
      <p v-if="!isAccepted">{{ tr('需要先同意分析采集；拒绝分析时不会发送诊断授权。', 'Analytics must be accepted first; no diagnostic grant is sent if analytics is declined.') }}</p>
      <p role="status">{{ diagnosticGranted() && isAccepted ? tr('本页面已开启请求诊断', 'Request diagnostics are enabled for this page') : tr('请求诊断未开启', 'Request diagnostics are off') }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <button v-if="isAccepted && !diagnosticGranted()" type="button" :disabled="busy" @click="accept">{{ tr('同意并开启', 'Agree and enable') }}</button>
      <button type="button" :disabled="busy" @click="revoke">{{ tr('关闭并清除诊断记录', 'Disable and delete diagnostic records') }}</button>
    </section>
  </div>
</template>

<style scoped>
.diagnostic-control { position: fixed; bottom: 16px; left: 16px; z-index: 51; font-size: 12px; }
.link { background: white; border: 1px solid #d7dbe2; border-radius: 999px; padding: 8px 12px; color: #526174; cursor: pointer; }
.panel { position: absolute; bottom: 42px; left: 0; width: min(360px, calc(100vw - 32px)); padding: 16px; background: white; color: #1f2430; border-radius: 12px; box-shadow: 0 8px 30px #0003; line-height: 1.6; }
.panel button { margin: 4px 8px 0 0; padding: 7px 10px; cursor: pointer; }
</style>
