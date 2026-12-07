// @vitest-environment happy-dom
import { afterEach, expect, it, vi } from 'vitest'
vi.mock('../src/shared/http/api-client', () => ({ requestJson: vi.fn() }))
afterEach(() => { vi.resetModules(); vi.resetAllMocks() })
it('reports a failed refresh while preserving the last published page, then recovers', async () => {
  const { requestJson } = await import('../src/shared/http/api-client')
  const { loadEditorialPage } = await import('../src/shared/http/editorial')
  const old = { 'discover.featured': { enabled: true, version: 2, tracks: [] } }
  const next = { 'discover.featured': { enabled: true, version: 3, tracks: [] } }
  const failure = vi.fn()
  vi.mocked(requestJson).mockResolvedValueOnce(old).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(next)
  expect(await loadEditorialPage('discover', true, failure)).toEqual(old)
  expect(await loadEditorialPage('discover', true, failure)).toEqual(old)
  expect(failure).toHaveBeenCalledTimes(1)
  expect(await loadEditorialPage('discover', true, failure)).toEqual(next)
})
it('does not let an earlier slow read replace the cache after a newer read has completed', async () => {
  const { requestJson } = await import('../src/shared/http/api-client')
  const { loadEditorialPage } = await import('../src/shared/http/editorial')
  let resolve!: (value: unknown) => void
  vi.mocked(requestJson).mockReturnValueOnce(new Promise(yes => { resolve = yes }))
  const first = loadEditorialPage('discover')
  const next = { 'discover.featured': { enabled: true, version: 3, tracks: [] } }
  vi.mocked(requestJson).mockResolvedValueOnce(next)
  await loadEditorialPage('discover')
  resolve({ 'discover.featured': { enabled: true, version: 2, tracks: [] } }); await first
  vi.mocked(requestJson).mockRejectedValueOnce(new Error('offline'))
  expect(await loadEditorialPage('discover')).toEqual(next)
})
