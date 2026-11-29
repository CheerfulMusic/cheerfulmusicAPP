package com.qingfeng.music.server.tracing;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class TraceFingerprintTest {
    @Test void groupsLiteralVariationsWithoutExposingValues() {
        var a = TraceDataSourceConfiguration.fingerprint("select * from work where id = 12 and title = 'private'");
        var b = TraceDataSourceConfiguration.fingerprint("select * from work where id = 93 and title = 'secret'");
        assertEquals(a, b);
        assertTrue(a.matches("[0-9a-f]{16}"));
        assertEquals(a, TraceDataSourceConfiguration.fingerprint("select * from work where id = 12 and title = 'private'"));
        assertNotEquals(a, TraceDataSourceConfiguration.fingerprint("select * from another_table"));
    }
}
