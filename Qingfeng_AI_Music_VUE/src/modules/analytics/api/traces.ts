import { getJson } from '../../../shared/http/api-client'

export interface TraceSpan {
  id: string; parentId: string | null; name: string; kind: string
  startOffsetMs: number; durationMs: number; status: string; sql?: string; instanceId?: string; sqlFingerprint?: string; queueUs?: number; attempt?: number; taskResult?: string
}
export interface TraceRecord {
  traceId: string; userId: string | null; method: string; route: string; status: number
  startedAt: string; durationMs: number; spans?: TraceSpan[]; parentTraceId?: string | null; requestSpanId?: string; requestScopeConfirmed?: boolean; durationUs?: number
}
export interface TraceMetrics {
  requests: number | null; errors: number | null; p50Ms: number | null; p95Ms: number | null; p99Ms: number | null
  startedAt: string; overflowRequests: number | null; scope?: string; windowSeconds?: number; pipelineUp?: number | null; service?: string; environment?: string; version?: string; instanceId?: string
  pipelineOutage?: number | null; exportFailures?: number | null; refusedSpans?: number | null; queuedBatches?: number | null; backendFailures?: number | null
}
export interface TraceList {
  allowed: boolean; enabled: boolean; dropped: number | null; backend?: string; cursor?: string; coverage?: string; total: number; page: number; size: number; traces: TraceRecord[]; metrics?: TraceMetrics | null
}
export const fetchTraces = (params: URLSearchParams) => getJson<TraceList>(`app/analytics/traces?${params}`)
export const fetchTrace = (id: string, spanCursor = '', requestSpanId = '') => {
  const params = new URLSearchParams()
  if (requestSpanId) params.set('requestSpanId', requestSpanId)
  if (spanCursor) params.set('spanCursor', spanCursor)
  return getJson<{ allowed: boolean; trace: TraceRecord | null; children?: TraceRecord[]; nextSpanCursor?: string; totalSpans?: number }>('app/analytics/traces/' + encodeURIComponent(id) + (params.size ? '?' + params : ''))
}

export const fetchTraceMetrics = (windowSeconds: number, version = '', instanceId = '') => getJson<{ allowed: boolean; metrics: TraceMetrics }>(`app/analytics/trace-metrics?${new URLSearchParams({ windowSeconds: String(windowSeconds), version, instanceId })}`)
