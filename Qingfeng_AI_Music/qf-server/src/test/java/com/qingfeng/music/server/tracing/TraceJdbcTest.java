package com.qingfeng.music.server.tracing;

import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TraceJdbcTest {
    @Test void recordsPreparedAndDirectQueriesWithoutSqlOrParameters() throws Exception {
        var context = new TraceContext();
        try (var connection = TraceDataSourceConfiguration.wrap(DriverManager.getConnection("jdbc:h2:mem:trace_jdbc"))) {
            TraceContext.CURRENT.set(context);
            try (var statement = connection.createStatement()) { statement.execute("CREATE TABLE sample(id INT)"); }
            try (var statement = connection.prepareStatement("INSERT INTO sample VALUES (?)")) { statement.setInt(1, 12345); statement.executeUpdate(); }
            try (var statement = connection.prepareStatement("SELECT * FROM sample WHERE id = ?")) { statement.setInt(1, 12345); try (var rows = statement.executeQuery()) { assertTrue(rows.next()); } }
        } finally { TraceContext.CURRENT.remove(); }
        assertEquals(3, context.spans.size());
        assertTrue(context.spans.get(1).name().startsWith("INSERT #"));
        assertTrue(context.spans.get(2).name().startsWith("SELECT #"));
        assertFalse(context.spans.toString().contains("12345"));
        assertFalse(context.spans.toString().contains("sample"));
    }
    @Test void continuesExecutingAfterSpanLimit() throws Exception {
        var context = new TraceContext();
        try (var connection = TraceDataSourceConfiguration.wrap(DriverManager.getConnection("jdbc:h2:mem:trace_limit"))) {
            TraceContext.CURRENT.set(context);
            try (var statement = connection.prepareStatement("SELECT ?")) {
                for (int n = 0; n < 110; n++) {
                    statement.setInt(1, n);
                    try (var rows = statement.executeQuery()) { assertTrue(rows.next()); assertEquals(n, rows.getInt(1)); }
                }
            }
        } finally { TraceContext.CURRENT.remove(); }
        assertEquals(101, context.spans.size());
        assertEquals("TRUNCATED", context.spans.get(100).status());
    }
}
