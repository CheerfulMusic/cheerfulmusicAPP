import { afterEach, describe, expect, it, vi } from 'vitest'
import { clearDiagnosticToken, diagnosticToken, setDiagnosticToken } from '../src/shared/analytics/diagnostic-consent'
import { setAnalyticsEnabled } from '../src/shared/analytics/track'
import { requestJson, resetCreatorSession, uploadForm } from '../src/shared/http/api-client'

afterEach(() => { clearDiagnosticToken(); vi.unstubAllGlobals(); vi.useRealTimers() })
describe('separate diagnostic consent', () => {
  it('expires a page grant after 24 hours without silently renewing it', () => {
    vi.useFakeTimers()
    vi.stubGlobal('localStorage', { getItem: () => '0' })
    vi.stubGlobal('navigator', { doNotTrack: '0' })
    setDiagnosticToken('temporary-grant')
    expect(diagnosticToken()).toBe('temporary-grant')
    vi.advanceTimersByTime(24 * 60 * 60 * 1000 - 1)
    expect(diagnosticToken()).toBe('temporary-grant')
    vi.advanceTimersByTime(1)
    expect(diagnosticToken()).toBe('')
  })
  it('never carries a diagnostic grant to another account session', () => {
    vi.stubGlobal('localStorage', { getItem: () => '0' })
    vi.stubGlobal('navigator', { doNotTrack: '0' })
    setDiagnosticToken('old-account-grant')
    resetCreatorSession()
    expect(diagnosticToken()).toBe('')
  })
  it('keeps creator grants and creation confirmation out of scoped administrator requests', async () => {
    const data = new Map<string, string>()
    vi.stubGlobal('localStorage', { getItem: (key: string) => data.get(key) ?? null, setItem: (key: string, value: string) => data.set(key, value) })
    vi.stubGlobal('navigator', { doNotTrack: '0' })
    setAnalyticsEnabled(true)
    setDiagnosticToken('private-creator-grant')
    expect(diagnosticToken()).toBe('private-creator-grant')
    const confirm = vi.fn()
    vi.stubGlobal('confirm', confirm)
    const send = vi.fn<typeof fetch>(async () => Response.json({ code: 'CREATION_QUOTE_REQUIRED' }, { status: 428 }))
    vi.stubGlobal('fetch', send)
    const scope = { apiBase: '/api/admin', csrf: 'admin-csrf' }
    await expect(requestJson('app/inspiration/rewrite', 'POST', {}, 10000, scope)).rejects.toMatchObject({ status: 428 })
    await expect(uploadForm('app/works/work/lyrics/generate-photo', new FormData(), scope)).rejects.toMatchObject({ status: 428 })
    expect(send).toHaveBeenCalledTimes(2)
    expect(confirm).not.toHaveBeenCalled()
    expect(send.mock.calls.map(call => call[0])).toEqual(['/api/admin/app/inspiration/rewrite', '/api/admin/app/works/work/lyrics/generate-photo'])
    for (const call of send.mock.calls) {
      const headers = new Headers(call[1]?.headers)
      expect(headers.get('X-XSRF-TOKEN')).toBe('admin-csrf')
      expect(headers.has('X-QF-Diagnostic-Consent')).toBe(false)
      expect(headers.has('X-Creation-Confirmation')).toBe(false)
    }
  })
  it('does not send a diagnostic token before explicit grant or after analytics is declined', async () => {
    const data = new Map<string, string>()
    vi.stubGlobal('localStorage', { getItem: (key: string) => data.get(key) ?? null, setItem: (key: string, value: string) => data.set(key, value) })
    vi.stubGlobal('navigator', { doNotTrack: '0' })
    const fetchMock = vi.fn(async (_url: string | URL | Request, _options?: RequestInit) => new Response(JSON.stringify({ ok: true }), { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)
    setAnalyticsEnabled(true)
    await requestJson('app/example')
    expect((fetchMock.mock.calls[0]![1] as RequestInit).headers).not.toHaveProperty('X-QF-Diagnostic-Consent')
    setDiagnosticToken('diagnostic-grant')
    await requestJson('app/example')
    expect((fetchMock.mock.calls[1]![1] as RequestInit).headers).toHaveProperty('X-QF-Diagnostic-Consent', 'diagnostic-grant')
    setAnalyticsEnabled(false)
    expect(diagnosticToken()).toBe('')
    await requestJson('app/example')
    expect((fetchMock.mock.calls[2]![1] as RequestInit).headers).not.toHaveProperty('X-QF-Diagnostic-Consent')
  })
})
