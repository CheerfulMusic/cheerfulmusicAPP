package com.qingfeng.music.server.tracing;

import java.time.Instant;
import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TraceStoreTest {
    private TraceRecord record(String user, String trace) { return new TraceRecord(trace, user, "GET", "/api/test", 200, Instant.now(), 1, List.of()); }
    @Test void disabledByDefaultStoresNothing() {
        TraceStore store = new TraceStore(false, 10);
        assertNull(store.grantUser("user"));
        assertTrue(store.snapshot().isEmpty());
    }
    @Test void revokeInvalidatesTokenClearsHistoryAndDiscardsInflight() {
        TraceStore store = new TraceStore(true, 2);
        String token = store.grantUser("user");
        long generation = store.authorize("user", token);
        store.add(record("user", "before"), generation);
        store.deleteUser("user");
        store.add(record("user", "late"), generation);
        assertFalse(store.authorized("user", token));
        assertTrue(store.snapshot().isEmpty());
        String renewed = store.grantUser("user");
        assertNotEquals(token, renewed);
        store.add(record("user", "new"), store.authorize("user", renewed));
        assertEquals(1, store.snapshot().size());
    }
    @Test void boundedAndTokensArePerAccount() {
        TraceStore store = new TraceStore(true, 1);
        String token = store.grantUser("one");
        assertFalse(store.authorized("two", token));
        long generation = store.authorize("one", token);
        store.add(record("one", "first"), generation);
        store.add(record("one", "second"), generation);
        assertEquals("second", store.snapshot().get(0).traceId());
        assertEquals(1, store.dropped());
        String newer = store.grantUser("one");
        assertFalse(store.authorized("one", token));
        assertTrue(store.authorized("one", newer));
    }
    @Test void aggregateUsesBoundedRouteAndLatencyBucketsWithoutIdentity() {
        TraceStore store = new TraceStore(true, 2);
        store.recordRequest("/api/items/{id}", 200, 40);
        store.recordRequest("/api/items/{id}", 503, 1200);
        var metrics = store.metrics();
        assertEquals(2L, metrics.get("requests"));
        assertEquals(1L, metrics.get("errors"));
        assertEquals(50L, metrics.get("p50Ms"));
        assertEquals(2500L, metrics.get("p95Ms"));
        assertFalse(metrics.toString().contains("user"));
        for (int i = 0; i < 150; i++) store.recordRequest("/route/" + i, 200, 1);
        assertTrue((long) store.metrics().get("overflowRequests") > 0);
    }
    @Test void expiredGrantsAndRecordsCannotReturnOrReviveInFlightRequests() {
        class MutableClock extends Clock {
            Instant now = Instant.parse("2026-11-28T00:00:00Z");
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        }
        MutableClock clock = new MutableClock();
        TraceStore store = new TraceStore(true, 2, clock);
        String token = store.grantUser("user");
        long generation = store.authorize("user", token);
        var record = new TraceRecord("one", "user", "GET", "/api/test", 200, clock.instant(), 1, List.of());
        store.add(record, generation);
        clock.now = clock.now.plusSeconds(24 * 60 * 60);
        store.sweep();
        assertFalse(store.authorized("user", token));
        assertTrue(store.snapshot().isEmpty());
        store.add(record, generation);
        assertTrue(store.snapshot().isEmpty());
        assertNotNull(store.grantUser("user"));
    }
}
