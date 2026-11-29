package com.qingfeng.music.server.tracing;

public record TraceSpan(String id, String parentId, String name, String kind, long startOffsetMs, long durationMs, String status) {}
