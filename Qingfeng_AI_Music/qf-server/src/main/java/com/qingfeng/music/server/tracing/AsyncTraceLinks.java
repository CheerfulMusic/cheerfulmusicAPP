package com.qingfeng.music.server.tracing;

import java.time.Instant;

/** Independent diagnostic storage: links must be deleted/rejected on consent revocation. */
public interface AsyncTraceLinks {
    record Link(String userId, String parentTraceId, long generation, Instant expiresAt) {}
    void registerTask(String id, String userId, String parentTraceId, long generation);
    Link taskLink(String id, String userId);
}
