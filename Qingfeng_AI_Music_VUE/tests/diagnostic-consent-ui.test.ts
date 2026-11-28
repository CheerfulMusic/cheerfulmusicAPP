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

it('does not retain a grant returned after analytics was rejected', async () => {
  let finish!: (v: unknown) => void
  const delayed = new Promise(resolve => { finish = resolve })
  vi.mocked(requestJson).mockImplementation(async (_p, method) => method === 'POST' ? delayed : { deleted: true })
  const wrapper = mount(DiagnosticConsentControl)
  await wrapper.find('button').trigger('click')
  await wrapper.findAll('button').find(b => b.text().includes('同意并开启'))!.trigger('click')
  await flushPromises()
  useAnalyticsConsent().reject(); await flushPromises()
  finish({ enabled: true, token: 'late-grant' }); await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(vi.mocked(requestJson).mock.calls.filter(call => call[1] === 'DELETE').length).toBeGreaterThanOrEqual(2)
  wrapper.unmount()
})

it('revokes when another tab rejects analytics', async () => {
  const wrapper = mount(DiagnosticConsentControl)
  await wrapper.find('button').trigger('click')
  await wrapper.findAll('button').find(b => b.text().includes('同意并开启'))!.trigger('click'); await flushPromises()
  localStorage.setItem('qf.analytics.optout', '1')
  window.dispatchEvent(new StorageEvent('storage', { key: 'qf.analytics.optout', newValue: '1' }))
  await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'DELETE')
  wrapper.unmount()
})

it('clears a grant that the server no longer recognizes', async () => {
  vi.mocked(requestJson).mockImplementation(async (_p, m) => m === 'POST' ? { enabled: true, token: 'grant' } : m === 'GET' ? { authorized: false } : { deleted: true })
  const wrapper = mount(DiagnosticConsentControl)
  await wrapper.find('button').trigger('click')
  await wrapper.findAll('button').find(b => b.text().includes('同意并开启'))!.trigger('click'); await flushPromises()
  await wrapper.find('button').trigger('click')
  await wrapper.find('button').trigger('click'); await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(wrapper.text()).toContain('授权已失效')
  wrapper.unmount()
})

it('reports pending deletion and waits for server confirmation before claiming completion', async () => {
  vi.useFakeTimers()
  try {
    vi.mocked(requestJson).mockImplementation(async (_p, method) => method === 'DELETE' ? { revoked: true, deleted: false, cleanupStatus: 'PENDING' } : { authorized: false, cleanupStatus: 'COMPLETE' })
    const wrapper = mount(DiagnosticConsentControl)
    await wrapper.find('button').trigger('click')
    await wrapper.findAll('button').find(b => b.text().includes('关闭并清除'))!.trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('服务端记录正在清理')
    expect(wrapper.text()).not.toContain('诊断记录已清除')
    await vi.advanceTimersByTimeAsync(60000); await flushPromises()
    expect(wrapper.text()).toContain('清理已确认完成')
    wrapper.unmount()
  } finally { vi.useRealTimers() }
})
