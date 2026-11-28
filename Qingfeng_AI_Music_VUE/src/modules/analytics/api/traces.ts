import { getJson } from '../../../shared/http/api-client'

export interface TraceSpan {
  id: string; parentId: string | null; name: string; kind: string
  startOffsetMs: number; durationMs: number; status: string; sql?: string; instanceId?: string
}
export interface TraceRecord {
  traceId: string; userId: string | null; method: string; route: string; status: number
  startedAt: string; durationMs: number; spans?: TraceSpan[]; parentTraceId?: string | null; requestSpanId?: string; durationUs?: number
}
export interface TraceMetrics {
  requests: number | null; errors: number | null; p50Ms: number | null; p95Ms: number | null; p99Ms: number | null
  startedAt: string; overflowRequests: number | null; scope?: string; windowSeconds?: number
}
export interface TraceList {
  allowed: boolean; enabled: boolean; dropped: number | null; backend?: string; cursor?: string; coverage?: string; total: number; page: number; size: number; traces: TraceRecord[]; metrics?: TraceMetrics | null
}
export const fetchTraces = (params: URLSearchParams) => getJson<TraceList>(`app/analytics/traces?${params}`)
export const fetchTrace = (id: string) => getJson<{ allowed: boolean; trace: TraceRecord | null; children?: TraceRecord[] }>(`app/analytics/traces/${encodeURIComponent(id)}`)

export const fetchTraceMetrics = (windowSeconds: number) => getJson<{ allowed: boolean; metrics: TraceMetrics }>(`app/analytics/trace-metrics?windowSeconds=${windowSeconds}`)
