package com.qingfeng.music.server.v76;

import com.qingfeng.music.server.config.CreditSchemaReadiness;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit, test-only V76 bootstrap. It is inert during an ordinary Maven verify. */
@EnabledIfSystemProperty(named = "qf.v76.bootstrap.enabled", matches = "true")
class V76SchemaBootstrapMySqlTest {
    private static final String MIGRATIONS = "classpath:db/migration";
    private static final Path RECEIPT_DIR = Path.of("D:/it_ai/audits/summit-c-20261204/v76-writer-gate-plan");
    private static final Map<String, Long> MIGRATION_ROWS = Map.ofEntries(
            Map.entry("flyway_schema_history", 76L),
            Map.entry("model_usage_lock", 4L),
            Map.entry("credit_lock", 1L),
            Map.entry("rewrite_admission_lock", 1L),
            Map.entry("agent_admission_lock", 1L),
            Map.entry("p0_credit_writer_policy", 1L),
            Map.entry("p0_credit_cutover_state", 1L),
            Map.entry("ai_capacity_slot", 9000L),
            Map.entry("summit_reward_campaign", 1L),
            Map.entry("summit_cover_gate", 1L));

    @Test
    void migrateAndActivateExactlyOneExplicitlyCreatedEmptySchema() throws Exception {
        V76MySqlTestTarget.requireBootstrapOptIn();
        var createdReceipt = V76MySqlTestTarget.requireCreatedReceipt();
        String schema = required("qf.v76.schema");
        assertTrue(V76MySqlTestTarget.SCHEMAS.contains(schema), "schema must be in this run's exact allowlist");
        String createdSha = required("qf.v76.schema-created-sha256");
        assertEquals(createdSha, sha(Files.readAllBytes(Path.of(required("qf.v76.schema-created-file")))));
        String candidateCommit = required("qf.v76.candidate-commit");
        assertEquals(candidateCommit, createdReceipt.path("candidateCommit").asText());

        String url = V76MySqlTestTarget.jdbcUrl(schema);
        verifyIdentity(url, schema);
        try (Connection connection = DriverManager.getConnection(url, "root", "")) {
            assertEquals(0, baseTableCount(connection, schema), "SCHEMA-CREATED must still be empty before Flyway");
            assertEquals(0, viewCount(connection, schema), "fresh schema must not contain pre-existing views");
        }

        Flyway flyway = Flyway.configure()
                .dataSource(url, "root", "")
                .schemas(schema)
                .defaultSchema(schema)
                .locations(MIGRATIONS)
                .target(MigrationVersion.fromVersion("76"))
                .load();
        var migrated = flyway.migrate();
        assertEquals(76, migrated.migrationsExecuted, "must execute the complete versioned schema through V76");
        flyway.validate();

        DriverManagerDataSource source = new DriverManagerDataSource(url, "root", "");
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        assertEquals(schema, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(V76MySqlTestTarget.MYSQL_UUID, jdbc.queryForObject("SELECT @@server_uuid", String.class));
        assertEquals(V76MySqlTestTarget.MYSQL_PORT, jdbc.queryForObject("SELECT @@port", Integer.class));
        CreditSchemaReadiness.requireInstalled(jdbc);

        Map<String, Long> beforeCounts = tableCounts(jdbc, schema);
        assertEquals(153, beforeCounts.size(), "V76 base-table inventory changed; review the allowlist before activation");
        assertMigrationHistory(jdbc);
        assertMigrationSeedSemantics(jdbc);
        assertExpectedCountsAndEmptyBusinessData(beforeCounts);
        assertEquals("PREPARING", jdbc.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1", String.class));

        int activated = jdbc.update("UPDATE p0_credit_cutover_state SET status='ACTIVE',activated_at=CURRENT_TIMESTAMP(6),evidence='SYNTHETIC_V76_EMPTY_SCHEMA_TEST' WHERE id=1 AND status='PREPARING'");
        assertEquals(1, activated, "only the migration-created PREPARING row may be activated");
        CreditSchemaReadiness.requireActive(jdbc);
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1", String.class));
        Map<String, Long> afterCounts = tableCounts(jdbc, schema);
        assertEquals(beforeCounts, afterCounts, "activation may change state fields but must not add/remove rows");
        assertExpectedCountsAndEmptyBusinessData(afterCounts);
        verifyIdentity(url, schema);

        writeActivatedReceipt(schema, candidateCommit, createdSha, beforeCounts, afterCounts);
    }

    private static void assertMigrationHistory(JdbcTemplate jdbc) {
        assertEquals(76, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NOT NULL AND success=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success=0", Integer.class));
        assertEquals(76, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NOT NULL AND type='SQL'", Integer.class));
    }

    private static void assertMigrationSeedSemantics(JdbcTemplate jdbc) {
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(DISTINCT kind) FROM model_usage_lock WHERE kind IN ('MUSIC','LYRICS','TIMING','COVER')", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_lock WHERE kind NOT IN ('MUSIC','LYRICS','TIMING','COVER')", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT protocol FROM p0_credit_writer_policy WHERE id=1", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM p0_credit_writer_policy WHERE id=1 AND epoch IS NOT NULL AND CHAR_LENGTH(epoch)>0", Integer.class));
        assertEquals("PREPARING", jdbc.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_capacity_slot WHERE job_id IS NOT NULL", Integer.class));
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT lane,purpose FROM ai_capacity_slot GROUP BY lane,purpose) seed_groups", Integer.class));
        assertEquals(118, jdbc.queryForObject("SELECT capacity FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM summit_creator_certificate", Integer.class));
        List<Map<String, Object>> capacityGroups = jdbc.queryForList("SELECT lane,purpose,COUNT(*) slot_count,COUNT(job_id) assigned_count FROM ai_capacity_slot GROUP BY lane,purpose");
        assertEquals(6, capacityGroups.size());
        for (Map<String, Object> row : capacityGroups) {
            String lane = String.valueOf(row.get("lane"));
            String purpose = String.valueOf(row.get("purpose"));
            long expected = "ACTIVE".equals(purpose) ? 2000L : 1000L;
            assertTrue(List.of("LYRICS", "COVER", "AGENT").contains(lane));
            assertTrue(List.of("ACTIVE", "EXECUTE").contains(purpose));
            assertEquals(expected, ((Number) row.get("slot_count")).longValue());
            assertEquals(0L, ((Number) row.get("assigned_count")).longValue());
        }
    }

    private static void assertExpectedCountsAndEmptyBusinessData(Map<String, Long> counts) {
        assertEquals(MIGRATION_ROWS.keySet(), counts.entrySet().stream().filter(e -> e.getValue() > 0).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()),
                "only the explicitly reviewed migration/control tables may contain rows before application tests");
        for (var expected : MIGRATION_ROWS.entrySet())
            assertEquals(expected.getValue(), counts.get(expected.getKey()), "migration seed count: " + expected.getKey());
        assertEquals(0L, counts.getOrDefault("summit_creator_certificate", -1L), "historical-business-derived migration seed must remain empty");
        for (var entry : counts.entrySet()) {
            if (!MIGRATION_ROWS.containsKey(entry.getKey()))
                assertEquals(0L, entry.getValue(), "unexpected data in table " + entry.getKey());
        }
    }

    private static Map<String, Long> tableCounts(JdbcTemplate jdbc, String schema) {
        List<String> names = jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME", String.class, schema);
        Map<String, Long> result = new LinkedHashMap<>();
        for (String table : names) {
            if (!table.matches("[A-Za-z0-9_]+")) throw new IllegalStateException("Unexpected table identifier in test schema");
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM `" + schema + "`.`" + table + "`", Long.class);
            result.put(table, count == null ? -1L : count);
        }
        return result;
    }

    private static long baseTableCount(Connection connection, String schema) throws Exception {
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_TYPE='BASE TABLE'")) {
            query.setString(1, schema);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    private static long viewCount(Connection connection, String schema) throws Exception {
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM information_schema.VIEWS WHERE TABLE_SCHEMA=?")) {
            query.setString(1, schema);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    private static void verifyIdentity(String url, String schema) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, "root", "");
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT @@server_uuid,@@port,@@bind_address,@@datadir,@@read_only,@@super_read_only,DATABASE()")) {
            assertTrue(rows.next());
            assertEquals(V76MySqlTestTarget.MYSQL_UUID, rows.getString(1));
            assertEquals(V76MySqlTestTarget.MYSQL_PORT, rows.getInt(2));
            assertEquals("127.0.0.1", rows.getString(3));
            assertEquals(Path.of(V76MySqlTestTarget.DATADIR).toAbsolutePath().normalize(), Path.of(rows.getString(4)).toAbsolutePath().normalize());
            assertEquals(0, rows.getInt(5));
            assertEquals(0, rows.getInt(6));
            assertEquals(schema, rows.getString(7));
        }
    }

    private static void writeActivatedReceipt(String schema, String candidateCommit, String createdSha,
            Map<String, Long> beforeCounts, Map<String, Long> afterCounts) throws IOException {
        Path outputDir = RECEIPT_DIR.toAbsolutePath().normalize();
        Files.createDirectories(outputDir);
        Path output = outputDir.resolve("SCHEMA-ACTIVATED-" + schema + ".json");
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("format", "qf-c-v76-schema-activated-v1");
        receipt.put("runId", V76MySqlTestTarget.RUN_ID);
        receipt.put("candidateCommit", candidateCommit);
        receipt.put("schemaCreatedReceiptSha256", createdSha);
        receipt.put("schema", schema);
        receipt.put("mysqlUuid", V76MySqlTestTarget.MYSQL_UUID);
        receipt.put("mysqlPort", V76MySqlTestTarget.MYSQL_PORT);
        receipt.put("bindAddress", "127.0.0.1");
        receipt.put("datadir", V76MySqlTestTarget.DATADIR);
        receipt.put("flywayVersion", 76);
        receipt.put("flywayValidation", "PASS");
        receipt.put("migrationTableRowCounts", beforeCounts);
        receipt.put("postActivationTableRowCounts", afterCounts);
        receipt.put("businessTablesEmptyBeforeAndAfter", true);
        receipt.put("writerActivated", true);
        receipt.put("activationEvidence", "SYNTHETIC_V76_EMPTY_SCHEMA_TEST");
        byte[] bytes = JSON_BYTES(receipt);
        Files.write(output, bytes);
        System.out.println("V76 synthetic schema activated; non-secret evidence=" + output.toAbsolutePath().normalize());
        System.out.println("V76 synthetic schema receipt sha256=" + sha(bytes));
    }

    private static byte[] JSON_BYTES(Map<String, Object> value) {
        try { return new tools.jackson.databind.ObjectMapper().writeValueAsBytes(value); }
        catch (Exception e) { throw new IllegalStateException("Unable to serialize test receipt", e); }
    }

    private static String required(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing explicit V76 bootstrap property: " + name);
        return value;
    }

    private static String sha(byte[] input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
}
