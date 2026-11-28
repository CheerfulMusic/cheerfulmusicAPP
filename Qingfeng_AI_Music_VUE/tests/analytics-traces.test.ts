// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import AnalyticsRequestTraces from '../src/modules/analytics/components/AnalyticsRequestTraces.vue'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const record = { traceId: 't-1', userId: 'u1', method: 'GET', route: '/works', status: 200, startedAt: '2026-11-28T00:00:00Z', durationMs: 40 }
afterEach(() => vi.unstubAllGlobals())
it('按用户查询并展开请求及 SQL 明细', async () => {
  const fetcher = vi.fn((url: unknown) => Promise.resolve(String(url).includes('/t-1')
    ? json({ allowed: true, trace: { ...record, spans: [{ id: '1', parentId: null, name: 'service', kind: 'service', startOffsetMs: 0, durationMs: 40, status: 'OK' }, { id: '2', parentId: '1', name: 'SELECT work WHERE id = ?', kind: 'SQL', startOffsetMs: 5, durationMs: 10, status: 'OK' }] } })
    : json({ allowed: true, enabled: true, dropped: 0, total: 1, page: 1, size: 20, traces: [record], metrics: { requests: 100, errors: 2, p50Ms: 50, p95Ms: 500, p99Ms: -1, startedAt: '2026-11-28T00:00:00Z', overflowRequests: 0 } })))
  vi.stubGlobal('fetch', fetcher)
  const wrapper = mount(AnalyticsRequestTraces, { props: { userId: 'u1', selection: 0 } })
  await wrapper.setProps({ selection: 1 }); await flushPromises()
  expect(fetcher.mock.calls[0]![0]).toContain('userId=u1')
  expect(wrapper.text()).toContain('GET /works')
  expect(wrapper.text()).toContain('2.00%')
  expect(wrapper.text()).toContain('≤500 ms')
  expect(wrapper.text()).toContain('>60,000 ms')
  expect(wrapper.text()).toContain('重启后清零')
  await wrapper.find('tbody button').trigger('click'); await flushPromises()
  expect(wrapper.text()).toContain('SELECT work WHERE id = ?')
  expect(wrapper.text()).toContain('10 ms')
  wrapper.unmount()
})
it('禁用及拒绝授权都不会呈现为零请求', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(json({ allowed: true, enabled: false, dropped: 0, total: 0, page: 1, size: 20, traces: [] })).mockResolvedValueOnce(json({ allowed: false }, 403)))
  const wrapper = mount(AnalyticsRequestTraces, { props: { userId: '', selection: 0 } })
  await wrapper.find('form').trigger('submit'); await flushPromises()
  expect(wrapper.text()).toContain('请求追踪当前未启用')
  await wrapper.find('form').trigger('submit'); await flushPromises()
  expect(wrapper.text()).toContain('无权查看请求追踪')
  wrapper.unmount()
})

it('shows associated asynchronous job detail without adding it to request totals', async () => {
  const child = { ...record, traceId: 'child', parentTraceId: 't-1', method: 'ASYNC', route: 'quick-creation/advance', durationMs: 80, spans: [{ id: 'sql-child', parentId: null, name: 'SELECT #123 repository.find', kind: 'SQL', startOffsetMs: 2, durationMs: 12, status: 'OK' }] }
  vi.stubGlobal('fetch', vi.fn((url: unknown) => Promise.resolve(String(url).includes('/t-1')
    ? json({ allowed: true, trace: record, children: [child] })
    : json({ allowed: true, enabled: true, dropped: 0, total: 1, page: 1, size: 20, traces: [record] }))))
  const wrapper = mount(AnalyticsRequestTraces, { props: { userId: 'u1', selection: 0 } })
  await wrapper.setProps({ selection: 1 }); await flushPromises()
  await wrapper.find('tbody button').trigger('click'); await flushPromises()
  expect(wrapper.text()).toContain('关联异步任务')
  expect(wrapper.text()).toContain('quick-creation/advance')
  expect(wrapper.text()).toContain('SELECT #123 repository.find')
  expect(wrapper.text()).toContain('共 1')
  wrapper.unmount()
})
