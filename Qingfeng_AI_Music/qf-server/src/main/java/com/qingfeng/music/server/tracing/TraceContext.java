package com.qingfeng.music.server.tracing;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class TraceContext {
    static final ThreadLocal<TraceContext> CURRENT = new ThreadLocal<>();
    final long started = System.nanoTime();
    final String userId, traceId;
    final long generation;
    TraceContext() { this("", "", -1); }
    TraceContext(String userId, String traceId, long generation) { this.userId = userId; this.traceId = traceId; this.generation = generation; }
    final List<TraceSpan> spans = new ArrayList<>();
    boolean saturated() { return spans.size() > 100; }
    void sql(String operation, long start, boolean success) { record(operation, "SQL", start, success); }
    void external(String operation, long start, boolean success) { record(operation, "EXTERNAL", start, success); }
    private void record(String operation, String kind, long start, boolean success) {
        if (spans.size() == 100) spans.add(new TraceSpan(UUID.randomUUID().toString(), null, "Trace detail truncated", "TRUNCATED", 0, 0, "TRUNCATED"));
        if (spans.size() > 100) return;
        spans.add(new TraceSpan(UUID.randomUUID().toString(), null, operation, kind, Math.max(0, (start - started) / 1_000_000), Math.max(0, (System.nanoTime() - start) / 1_000_000), success ? "OK" : "ERROR"));
    }
}
