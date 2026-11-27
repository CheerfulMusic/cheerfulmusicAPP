<script setup lang="ts">
import { ref, watch } from 'vue'
import { locale } from '../../../shared/i18n'
import { analyticsEnabled } from '../../../shared/analytics/track'
import { useAnalyticsConsent } from '../../../shared/analytics/useAnalyticsConsent'
import { diagnosticGranted, clearDiagnosticToken, setDiagnosticToken } from '../../../shared/analytics/diagnostic-consent'
import { ensureCreator, requestJson } from '../../../shared/http/api-client'

const { isAccepted } = useAnalyticsConsent()
const open = ref(false), busy = ref(false), error = ref('')
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
async function revoke() {
  clearDiagnosticToken() // Stop sending immediately even if the network request fails.
  busy.value = true; error.value = ''
  try {
    await ensureCreator()
    await requestJson('app/analytics/trace-consent', 'DELETE')
  } catch { error.value = tr('未能确认删除服务端诊断记录，请重试。', 'Could not confirm deletion of server diagnostic records. Please retry.') }
  finally { busy.value = false }
}
async function accept() {
  busy.value = true; error.value = ''
  try {
    if (!analyticsEnabled()) throw new Error('Analytics disabled')
    await ensureCreator()
    const result = await requestJson<{ enabled: boolean; token: string }>('app/analytics/trace-consent', 'POST', {})
    if (!result.enabled || typeof result.token !== 'string' || !result.token) throw new Error('Unavailable')
    setDiagnosticToken(result.token)
  } catch { error.value = tr('诊断追踪当前不可用，请稍后重试。', 'Diagnostic tracing is unavailable. Please try again later.') }
  finally { busy.value = false }
}
watch(isAccepted, (accepted) => { if (!accepted && diagnosticGranted()) void revoke() })
</script>

<template>
  <div class="diagnostic-control">
    <button type="button" class="link" @click="open = !open">{{ tr('请求诊断设置', 'Request diagnostics') }}</button>
    <section v-if="open" class="panel" :aria-label="tr('请求诊断设置', 'Request diagnostics')">
      <p>{{ tr('可选择分享与当前账号关联的请求和数据库操作耗时，帮助排查性能问题。不会记录请求内容或 SQL 参数。拒绝不影响使用；刷新页面后需重新开启。', 'You can share request and database operation timings associated with your account to help diagnose performance. Request content and SQL parameters are not recorded. Declining does not affect use; you must enable it again after refreshing.') }}</p>
      <p v-if="!isAccepted">{{ tr('需要先同意分析采集；拒绝分析时不会发送诊断授权。', 'Analytics must be accepted first; no diagnostic grant is sent if analytics is declined.') }}</p>
      <p role="status">{{ diagnosticGranted() && isAccepted ? tr('本页面已开启请求诊断', 'Request diagnostics are enabled for this page') : tr('请求诊断未开启', 'Request diagnostics are off') }}</p>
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
