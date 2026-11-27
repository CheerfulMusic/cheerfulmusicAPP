package com.qingfeng.music.server.tracing;

import java.time.Instant;
import java.util.List;

public record TraceRecord(String traceId, String userId, String method, String route, int status, Instant startedAt, long durationMs, List<TraceSpan> spans) {}
