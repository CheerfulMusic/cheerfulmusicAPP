// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import DiagnosticConsentControl from '../src/modules/analytics/components/DiagnosticConsentControl.vue'
import { clearDiagnosticToken, diagnosticToken } from '../src/shared/analytics/diagnostic-consent'
import { useAnalyticsConsent } from '../src/shared/analytics/useAnalyticsConsent'
import { ensureCreator, requestJson } from '../src/shared/http/api-client'
vi.mock('../src/shared/http/api-client', () => ({ ensureCreator: vi.fn(), requestJson: vi.fn() }))
beforeEach(() => { localStorage.clear(); clearDiagnosticToken(); vi.mocked(ensureCreator).mockResolvedValue(); vi.mocked(requestJson).mockImplementation(async (_p, m) => m === 'POST' ? { enabled: true, token: 'grant' } : { deleted: true }); useAnalyticsConsent().accept() })
afterEach(() => { clearDiagnosticToken(); vi.clearAllMocks() })
it('requires separate consent and revokes immediately when analytics is rejected', async () => {
  const wrapper = mount(DiagnosticConsentControl)
  await wrapper.find('button').trigger('click')
  expect(diagnosticToken()).toBe('')
  await wrapper.findAll('button').find(b => b.text().includes('同意并开启'))!.trigger('click'); await flushPromises()
  expect(diagnosticToken()).toBe('grant')
  useAnalyticsConsent().reject(); await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'DELETE')
  wrapper.unmount()
})
