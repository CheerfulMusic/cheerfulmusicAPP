// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ConsentCard from '../src/modules/analytics/components/AnalyticsConsentBanner.vue'
import PrivacySettingsLink from '../src/shared/analytics/PrivacySettingsLink.vue'
import { clearDiagnosticToken, diagnosticToken } from '../src/shared/analytics/diagnostic-consent'
import { useAnalyticsConsent } from '../src/shared/analytics/useAnalyticsConsent'
import { analyticsEnabled, track } from '../src/shared/analytics/track'
import { ensureCreator, requestJson } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
const identity = vi.hoisted(() => ({ owner: 'current-account' }))
vi.mock('../src/shared/http/api-client', () => ({ currentCreatorId: () => identity.owner, ensureCreator: vi.fn(), requestJson: vi.fn(), apiUrl: (path: string) => '/api/' + path }))

let wrapper: VueWrapper
const consent = useAnalyticsConsent()
const click = async (text: string) => {
  await wrapper.findAll('button').find(button => button.text() === text)!.trigger('click')
  await flushPromises()
}
const open = async () => { consent.manage(); await flushPromises() }
beforeEach(() => {
  vi.clearAllMocks()
  identity.owner = 'current-account'
  consent.privacyIssue.value = ''
  clearDiagnosticToken(); consent.reject(); localStorage.clear(); sessionStorage.clear(); consent.sync(); consent.closeSettings(); setLocale('zh-CN')
  vi.mocked(ensureCreator).mockResolvedValue()
  vi.mocked(requestJson).mockImplementation(async (_p, method) => method === 'POST' ? { enabled: true, token: 'grant' } : method === 'DELETE' ? { deleted: true } : { authorized: true })
  wrapper = mount(ConsentCard)
})
afterEach(() => { wrapper.unmount(); clearDiagnosticToken(); consent.closeSettings(); vi.restoreAllMocks(); vi.useRealTimers(); vi.unstubAllGlobals() })

it('starts with both options off and no collection or diagnostic request', async () => {
  expect(wrapper.text()).toContain('帮助改善创作体验')
  expect(wrapper.text()).toContain('性能诊断会关联当前账号')
  expect(wrapper.findAll('.consent-choice').map(b => b.text())).toEqual(['全部同意', '全部拒绝'])
  await click('自定义')
  expect(wrapper.findAll('input').map(input => (input.element as HTMLInputElement).checked)).toEqual([false, false])
  expect(wrapper.get('[aria-label="性能诊断"]').attributes('disabled')).toBeDefined()
  expect(analyticsEnabled()).toBe(false)
  expect(diagnosticToken()).toBe('')
  expect(requestJson).not.toHaveBeenCalled()
})

it('retains old analytics consent without expanding it into diagnostic consent', async () => {
  localStorage.setItem('qf.analytics.optout', '0'); consent.sync(); await flushPromises()
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  await open()
  expect(analyticsEnabled()).toBe(true)
  expect((wrapper.get('[aria-label="使用分析"]').element as HTMLInputElement).checked).toBe(true)
  expect((wrapper.get('[aria-label="性能诊断"]').element as HTMLInputElement).checked).toBe(false)
  await click('保存选择')
  expect(requestJson).not.toHaveBeenCalled()
  expect(diagnosticToken()).toBe('')
})

it('finishes accept all in one selection when diagnostics are unavailable', async () => {
  vi.mocked(requestJson).mockRejectedValueOnce(new Error('diagnostics unavailable'))
  await click('全部同意')
  expect(analyticsEnabled()).toBe(true)
  expect(diagnosticToken()).toBe('')
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  const link = mount(PrivacySettingsLink)
  expect(link.text()).toContain('诊断暂不可用（未开启）')
  await link.get('button').trigger('click'); await flushPromises()
  expect(wrapper.findAll('input').map(input => (input.element as HTMLInputElement).checked)).toEqual([true, true])
  expect(wrapper.text()).toContain('已同意性能诊断，当前未开启')
  expect(wrapper.text()).not.toContain('本页面诊断已开启')
  expect(requestJson).toHaveBeenCalledTimes(1)
  link.unmount()
})

it('revokes a late server grant even while the earlier deletion response is pending', async () => {
  let grant!: (value: unknown) => void, deletion!: (value: unknown) => void
  let serverAuthorized = false, deletions = 0
  const grantReply = new Promise(resolve => { grant = resolve })
  const deletionReply = new Promise(resolve => { deletion = resolve })
  vi.mocked(requestJson).mockImplementation(async (_p, method) => {
    if (method === 'POST') { const result = await grantReply; serverAuthorized = true; return result }
    if (method === 'DELETE') { serverAuthorized = false; return ++deletions === 1 ? deletionReply : { deleted: true } }
    return { authorized: serverAuthorized }
  })
  await click('全部同意'); await open(); await click('全部拒绝')
  grant({ enabled: true, token: 'late-grant' }); await flushPromises()
  deletion({ deleted: true }); await flushPromises()
  expect(serverAuthorized).toBe(false)
  expect(deletions).toBe(2)
  expect(diagnosticToken()).toBe('')
})

it('clears an unavailable diagnostic choice when another tab withdraws it', async () => {
  vi.mocked(requestJson).mockRejectedValueOnce(new Error('unavailable'))
  await click('全部同意')
  window.dispatchEvent(new StorageEvent('storage', { key: 'qf.diagnostics.revokedAt' }))
  await open()
  expect(analyticsEnabled()).toBe(true)
  expect((wrapper.get('[aria-label="性能诊断"]').element as HTMLInputElement).checked).toBe(false)
  expect(diagnosticToken()).toBe('')
  expect(requestJson).toHaveBeenCalledTimes(1)
})

it('keeps consent state consistent when browser storage is blocked', async () => {
  vi.stubGlobal('localStorage', { getItem: () => { throw new Error('blocked') }, setItem: () => { throw new Error('blocked') } })
  await click('自定义')
  await wrapper.get('[aria-label="使用分析"]').setValue(true)
  await click('保存选择')
  expect(analyticsEnabled()).toBe(true)
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  await open()
  expect(wrapper.text()).toContain('已同意使用分析')
  await click('全部拒绝')
  expect(analyticsEnabled()).toBe(false)
})

it('respects browser Do Not Track even when accept all is selected', async () => {
  vi.stubGlobal('navigator', { doNotTrack: '1', onLine: true })
  await click('全部同意')
  expect(analyticsEnabled()).toBe(false)
  expect(diagnosticToken()).toBe('')
  expect(requestJson).not.toHaveBeenCalled()
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  await open()
  expect(wrapper.text()).toContain('未开启')
})

it('accepts analytics alone and keeps diagnostics off until separately selected', async () => {
  await click('自定义')
  await wrapper.get('[aria-label="使用分析"]').setValue(true)
  await click('保存选择')
  expect(analyticsEnabled()).toBe(true)
  expect(diagnosticToken()).toBe('')
  await open()
  await wrapper.get('[aria-label="性能诊断"]').setValue(true)
  await click('保存选择')
  expect(diagnosticToken()).toBe('grant')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'POST', {})
})

it('rejects all immediately even while server deletion is unavailable, and allows cleanup retry', async () => {
  await click('全部同意'); await open()
  vi.mocked(requestJson).mockRejectedValueOnce(new Error('offline'))
  const beacon = vi.fn(() => true); vi.stubGlobal('navigator', { sendBeacon: beacon, doNotTrack: '0' })
  await click('全部拒绝')
  expect(analyticsEnabled()).toBe(false)
  expect(diagnosticToken()).toBe('')
  track('pageview'); expect(beacon).not.toHaveBeenCalled()
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  expect(consent.privacyIssue.value).toBe('cleanup-unconfirmed')
  await open()
  expect(wrapper.text()).toContain('未能确认删除服务端记录')
  expect(wrapper.text()).not.toContain('服务端记录已清除')
  await click('重试清理')
  expect(wrapper.text()).toContain('服务端记录已清除')
})

it('disables diagnostics alone without withdrawing analytics', async () => {
  await click('全部同意'); await open()
  await wrapper.get('[aria-label="性能诊断"]').setValue(false)
  await click('保存选择')
  expect(analyticsEnabled()).toBe(true)
  expect(diagnosticToken()).toBe('')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'DELETE')
})

it('withdraws a previous page grant after refresh without restoring its token', async () => {
  await click('全部同意')
  clearDiagnosticToken() // Reload loses the in-memory grant, retaining only the cleanup reminder.
  await open()
  expect((wrapper.get('[aria-label="性能诊断"]').element as HTMLInputElement).checked).toBe(false)
  await click('全部拒绝')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'DELETE')
  expect(diagnosticToken()).toBe('')
})

it('does not retain a late grant returned after all consent was withdrawn', async () => {
  let finish!: (v: unknown) => void
  const delayed = new Promise(resolve => { finish = resolve })
  vi.mocked(requestJson).mockImplementation(async (_p, method) => method === 'POST' ? delayed : { deleted: true })
  await click('全部同意')
  await open()
  expect(wrapper.get('.consent-choice').attributes('disabled')).toBeDefined()
  await click('全部拒绝')
  finish({ enabled: true, token: 'late-grant' }); await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(analyticsEnabled()).toBe(false)
  expect(vi.mocked(requestJson).mock.calls.filter(call => call[1] === 'DELETE').length).toBeGreaterThanOrEqual(2)
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
})

it('does not enable a grant belonging to an account that has changed', async () => {
  let finish!: (value: unknown) => void
  vi.mocked(requestJson).mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  await click('全部同意')
  identity.owner = 'another-account'
  finish({ enabled: true, token: 'old-account-grant' }); await flushPromises()
  expect(diagnosticToken()).toBe('')
  await open()
  expect(wrapper.text()).toContain('未开启')
})

it.each(['qf.analytics.optout', 'qf.diagnostics.revokedAt', null])('stops diagnostics after another tab withdraws via %s', async key => {
  await click('全部同意')
  if (key === null) localStorage.clear()
  else if (key === 'qf.analytics.optout') localStorage.setItem(key, '1')
  window.dispatchEvent(new StorageEvent('storage', { key }))
  await flushPromises()
  expect(diagnosticToken()).toBe('')
  expect(requestJson).toHaveBeenCalledWith('app/analytics/trace-consent', 'DELETE')
})

it.each([{ enabled: false, token: '' }, { enabled: true, token: '' }, new Error('503')])('never claims diagnostics are on when grant fails: %s', async result => {
  if (result instanceof Error) vi.mocked(requestJson).mockRejectedValueOnce(result)
  else vi.mocked(requestJson).mockResolvedValueOnce(result)
  await click('全部同意')
  expect(diagnosticToken()).toBe('')
  expect(wrapper.find('.consent-banner').exists()).toBe(false)
  await open()
  expect(wrapper.text()).toContain('未开启')
  expect(wrapper.text()).not.toContain('本页面诊断已开启')
})

it.each([false, new Error('unavailable')])('stops when server verification fails: %s', async result => {
  await click('全部同意')
  if (result instanceof Error) vi.mocked(requestJson).mockRejectedValueOnce(result)
  else vi.mocked(requestJson).mockResolvedValueOnce({ authorized: result })
  await open()
  expect(diagnosticToken()).toBe('')
  expect(wrapper.text()).toContain('已停止发送')
})

it('stops diagnostics when the browser goes offline', async () => {
  await click('全部同意')
  window.dispatchEvent(new Event('offline')); await flushPromises()
  expect(diagnosticToken()).toBe('')
  await open()
  expect(wrapper.text()).toContain('网络不可用')
})

it('does not claim pending or unconfirmed deletion has completed', async () => {
  wrapper.unmount()
  vi.useFakeTimers()
  wrapper = mount(ConsentCard)
  await click('全部同意'); await open()
  vi.mocked(requestJson).mockImplementation(async (_p, method) => method === 'DELETE' ? { revoked: true, deleted: false, cleanupStatus: 'PENDING' } : { authorized: false, cleanupStatus: 'PENDING' })
  await click('全部拒绝'); await open()
  expect(wrapper.text()).toContain('服务端记录正在清理')
  expect(wrapper.text()).not.toContain('服务端记录已清除')
  expect(diagnosticToken()).toBe('')
  vi.mocked(requestJson).mockResolvedValue({ authorized: false, cleanupStatus: 'COMPLETE' })
  await vi.advanceTimersByTimeAsync(60000); await flushPromises()
  expect(wrapper.text()).toContain('清理已确认完成')
})

it('uses the same footer entry for reopening, preserves choices, and supports English', async () => {
  await click('全部同意')
  const link = mount(PrivacySettingsLink)
  await link.get('button').trigger('click'); await flushPromises()
  expect(wrapper.find('.consent-banner').exists()).toBe(true)
  expect(diagnosticToken()).toBe('grant')
  await wrapper.get('.consent-close').trigger('click')
  expect(diagnosticToken()).toBe('grant')
  setLocale('en')
  await link.get('button').trigger('click'); await flushPromises()
  expect(wrapper.text()).toContain('Help improve your creative experience')
  expect(link.text()).toBe('Privacy settings')
  link.unmount()
})
