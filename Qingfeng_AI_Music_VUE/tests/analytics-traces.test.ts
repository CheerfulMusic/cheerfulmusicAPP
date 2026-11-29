// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import AnalyticsRequestTraces from '../src/modules/analytics/components/AnalyticsRequestTraces.vue'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const record = { traceId: 't-1', userId: 'u1', method: 'GET', route: '/works', status: 200, startedAt: '2026-11-28T00:00:00Z', durationMs: 40 }

it('keeps requests with the same trace ID separate during detail and span pagination', async () => {
  const roots = ['1111111111111111', '2222222222222222']
  const fetcher = vi.fn((url: unknown) => {
    const path = String(url)
    if (path.includes('trace-metrics')) return Promise.resolve(json({ allowed: true, metrics: { requests: 2, errors: 0, p50Ms: 1, p95Ms: 1, p99Ms: 1, startedAt: record.startedAt } }))
    if (path.includes('/t-1')) {
      const root = new URL(path, 'http://localhost').searchParams.get('requestSpanId')
      return Promise.resolve(json({ allowed: true, trace: { ...record, requestSpanId: root, requestScopeConfirmed: true, route: root === roots[0] ? '/first' : '/second', spans: [] }, nextSpanCursor: path.includes('spanCursor=') ? '' : 'next' }))
    }
    return Promise.resolve(json({ allowed: true, enabled: true, backend: 'opensearch', dropped: null, total: 2, size: 20, traces: roots.map(requestSpanId => ({ ...record, requestSpanId })) }))
  })
  vi.stubGlobal('fetch', fetcher)
  const wrapper = mount(AnalyticsRequestTraces, { props: { userId: 'u1', selection: 0 } })
  await wrapper.setProps({ selection: 1 }); await flushPromises()
  await wrapper.findAll('tbody button')[1]!.trigger('click'); await flushPromises()
  expect(wrapper.find('.detail').text()).toContain('/second')
  await wrapper.findAll('button').find(b => b.text().includes('加载更多步骤'))!.trigger('click'); await flushPromises()
  expect(fetcher.mock.calls.some(c => String(c[0]).includes('requestSpanId=' + roots[1]) && String(c[0]).includes('spanCursor=next'))).toBe(true)
  wrapper.unmount()
})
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

it('paginates standard request and span snapshots and keeps unknown coverage visible', async () => {
  const fetcher = vi.fn((url: unknown) => {
    const path = String(url)
    if (path.includes('trace-metrics')) return Promise.resolve(json({ allowed: true, metrics: { requests: 20, errors: 0, p50Ms: .1, p95Ms: .2, p99Ms: .3, pipelineUp: 1, service: 'music', environment: 'test', startedAt: record.startedAt } }))
    if (path.includes('/t-1')) return Promise.resolve(json({ allowed: true, trace: { ...record, spans: [{ id: path.includes('spanCursor=') ? 'sql-2' : 'sql-1', parentId: null, name: path.includes('spanCursor=') ? 'second SQL' : 'first SQL', kind: 'SQL', startOffsetMs: .001, durationMs: .123, status: 'OK', sql: 'SELECT id FROM work WHERE id = ?' }] }, nextSpanCursor: path.includes('spanCursor=') ? '' : 'span-next#' }))
    return Promise.resolve(json({ allowed: true, enabled: true, backend: 'opensearch', dropped: null, coverage: 'UNKNOWN', total: 40, size: 20, traces: [record], cursor: path.includes('cursor=') ? '' : 'request-next#' }))
  })
  vi.stubGlobal('fetch', fetcher)
  const wrapper = mount(AnalyticsRequestTraces, { props: { userId: 'u1', selection: 0 } })
  await wrapper.find('form').trigger('submit'); await flushPromises()
  expect(wrapper.text()).toContain('采集完整性尚未确认')
  expect(wrapper.text()).toContain('通道可用不代表明细完整')
  expect(wrapper.text()).toContain('≈0.2 ms')
  await wrapper.find('tbody button').trigger('click'); await flushPromises()
  await wrapper.findAll('button').find(b => b.text().includes('加载更多步骤'))!.trigger('click'); await flushPromises()
  expect(wrapper.text()).toContain('first SQL'); expect(wrapper.text()).toContain('second SQL')
  expect(fetcher.mock.calls.some(call => String(call[0]).includes('spanCursor=span-next%23'))).toBe(true)
  await wrapper.findAll('button').find(b => b.text().includes('下一页'))!.trigger('click'); await flushPromises()
  expect(fetcher.mock.calls.some(call => String(call[0]).includes('cursor=request-next%23'))).toBe(true)
  wrapper.unmount()
})
