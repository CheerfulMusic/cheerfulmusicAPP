import { ref } from 'vue'
import { analyticsEnabled } from './track'

// A grant is deliberately scoped to this page session and never restored from storage.
const token = ref('')
export const diagnosticGranted = () => !!token.value
export function diagnosticToken(): string { return analyticsEnabled() ? token.value : '' }
export function setDiagnosticToken(value: string): void { token.value = value }
export function clearDiagnosticToken(): void { token.value = '' }
