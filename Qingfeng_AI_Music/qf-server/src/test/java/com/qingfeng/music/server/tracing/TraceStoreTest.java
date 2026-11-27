package com.qingfeng.music.server.tracing;

import java.time.Instant;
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
}
