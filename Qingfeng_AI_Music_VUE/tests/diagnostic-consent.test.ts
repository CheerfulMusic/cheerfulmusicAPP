import { afterEach, describe, expect, it, vi } from 'vitest'
import { clearDiagnosticToken, diagnosticToken, setDiagnosticToken } from '../src/shared/analytics/diagnostic-consent'
import { setAnalyticsEnabled } from '../src/shared/analytics/track'
import { requestJson } from '../src/shared/http/api-client'

afterEach(() => { clearDiagnosticToken(); vi.unstubAllGlobals() })
describe('separate diagnostic consent', () => {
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
