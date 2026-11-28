import { getJson } from '../../../shared/http/api-client'

export interface TraceSpan {
  id: string; parentId: string | null; name: string; kind: string
  startOffsetMs: number; durationMs: number; status: string
}
export interface TraceRecord {
  traceId: string; userId: string | null; method: string; route: string; status: number
  startedAt: string; durationMs: number; spans?: TraceSpan[]; parentTraceId?: string | null
}
export interface TraceMetrics {
  requests: number; errors: number; p50Ms: number | null; p95Ms: number | null; p99Ms: number | null
  startedAt: string; overflowRequests: number
}
export interface TraceList {
  allowed: boolean; enabled: boolean; dropped: number; total: number; page: number; size: number; traces: TraceRecord[]; metrics?: TraceMetrics | null
}
export const fetchTraces = (params: URLSearchParams) => getJson<TraceList>(`app/analytics/traces?${params}`)
export const fetchTrace = (id: string) => getJson<{ allowed: boolean; trace: TraceRecord | null; children?: TraceRecord[] }>(`app/analytics/traces/${encodeURIComponent(id)}`)
