import { ref } from 'vue'
import { analyticsEnabled } from './track'

// A grant is deliberately scoped to this page session and never restored from storage.
const token = ref('')
let expiresAt = 0
let expiryTimer: ReturnType<typeof setTimeout> | undefined
const GRANT_MS = 24 * 60 * 60 * 1000
const CLEANUP_KEY = 'qf.diagnostics.cleanup-needed'
// A cleanup reminder is not a grant: it can only trigger withdrawal after a refresh.
export function diagnosticCleanupNeeded(): boolean {
  try { return sessionStorage.getItem(CLEANUP_KEY) === '1' } catch { return false }
}
export function clearDiagnosticCleanup(): void {
  try { sessionStorage.removeItem(CLEANUP_KEY) } catch { /* 不影响停止发送。 */ }
}
export function diagnosticGranted(): boolean {
  if (token.value && Date.now() >= expiresAt) clearDiagnosticToken()
  return !!token.value
}
export function diagnosticToken(): string { return analyticsEnabled() && diagnosticGranted() ? token.value : '' }
export function setDiagnosticToken(value: string): void {
  clearDiagnosticToken()
  token.value = value
  if (!value) return
  try { sessionStorage.setItem(CLEANUP_KEY, '1') } catch { /* 授权令牌仍仅保存在内存。 */ }
  expiresAt = Date.now() + GRANT_MS
  expiryTimer = setTimeout(clearDiagnosticToken, GRANT_MS)
}
export function clearDiagnosticToken(): void {
  token.value = ''; expiresAt = 0
  clearTimeout(expiryTimer)
  expiryTimer = undefined
}
