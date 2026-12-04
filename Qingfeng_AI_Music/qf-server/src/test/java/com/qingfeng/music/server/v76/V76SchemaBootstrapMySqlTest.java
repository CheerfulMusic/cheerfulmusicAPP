package com.qingfeng.music.server.v76;

import com.qingfeng.music.server.config.CreditSchemaReadiness;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit, test-only V76 bootstrap. It is inert during an ordinary Maven verify. */
@EnabledIfSystemProperty(named = "qf.v76.bootstrap.enabled", matches = "true")
class V76SchemaBootstrapMySqlTest {
    private static final String MIGRATIONS = "classpath:db/migration";
    private static final String OPTIONAL_ANNOTATION_SQL = "db/optional/audio_version_annotations.sql";
    private static final Set<String> CORE_TABLE_NAMES = Set.of(
            "agent_admission_lock",
            "agent_chat_allowance",
            "agent_conversation",
            "agent_conversation_state",
            "agent_message",
            "agent_request_admission",
            "agent_semantic_index_job",
            "ai_capacity_job",
            "ai_capacity_model_usage",
            "ai_capacity_slot",
            "artist_profile",
            "artist_song_release",
            "avatar_generation_task",
            "cover_asset",
            "cover_edit_task",
            "creation_quote",
            "creation_quote_use",
            "creator",
            "creator_authing_identity",
            "creator_avatar",
            "creator_google_identity",
            "creator_oidc_identity",
            "creator_phone_binding",
            "creator_session",
            "credit_account",
            "credit_consumption",
            "credit_ledger",
            "credit_lock",
            "daily_quota",
            "discover_daily_play",
            "discover_song_comment",
            "discover_song_description",
            "discover_song_like",
            "discover_vocal_approval",
            "flyway_schema_history",
            "generation_attempt",
            "generation_audio_candidates",
            "generation_audio_reference",
            "generation_audio_source",
            "generation_music_preferences",
            "generation_task",
            "generation_worker_lock",
            "gift_daily_budget",
            "hot_song_metric",
            "hot_song_reaction",
            "image_moderation",
            "lyric_creative_plan",
            "lyric_revision",
            "lyrics_composition_request",
            "lyrics_preparation_candidate",
            "lyrics_preparation_control",
            "lyrics_preparation_job",
            "media_asset",
            "media_lyrics_timeline",
            "membership_gift",
            "membership_pack_carry",
            "membership_pack_payment",
            "membership_period",
            "membership_subscription",
            "model_usage_lock",
            "model_usage_reservation",
            "music_listening_feedback",
            "music_video_project",
            "music_video_shot",
            "music_work",
            "ops_user_entitlement_operation",
            "p0_credit_allocation",
            "p0_credit_batch",
            "p0_credit_cutover_state",
            "p0_credit_dispute",
            "p0_credit_financial_audit",
            "p0_credit_native_identity",
            "p0_credit_payment_binding",
            "p0_credit_recovery",
            "p0_credit_recovery_approval",
            "p0_credit_recovery_audit",
            "p0_credit_refund",
            "p0_credit_refund_return",
            "p0_credit_refund_terminal",
            "p0_credit_return",
            "p0_credit_writer_policy",
            "p0_legacy_debit_mapping",
            "p0_stripe_dispute_proof",
            "payment_inbox_attempt",
            "payment_inbox_review",
            "payment_order",
            "payment_reconciliation_cursor",
            "payment_risk_case",
            "payment_risk_event",
            "payment_risk_review",
            "payment_webhook_inbox",
            "quick_creation",
            "referral_pending",
            "rewrite_admission_lock",
            "rewrite_consumption",
            "section_edit",
            "share_link",
            "shared_download_entitlement",
            "site_event",
            "stripe_membership_checkout",
            "stripe_membership_payment",
            "stripe_membership_payment_review",
            "stripe_membership_upgrade",
            "summit_cover_attempt",
            "summit_cover_gate",
            "summit_creator_certificate",
            "summit_lyric_call",
            "summit_lyric_run",
            "summit_participant",
            "summit_pending_check_in",
            "summit_reward",
            "summit_reward_campaign",
            "summit_reward_code",
            "summit_reward_staff_limit",
            "summit_text_gate",
            "summit_work",
            "task_event_outbox",
            "text_moderation",
            "wechat_card_binding",
            "wechat_card_delivery",
            "welcome_dialog_receipt",
            "work_audio_selection",
            "work_cover",
            "work_music_preferences");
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
        var target = V76MySqlTestTarget.descriptor();
        var createdReceipt = V76MySqlTestTarget.requireCreatedReceipt();
        String schema = V76MySqlTestTarget.bootstrapSchema();
        assertTrue(target.schemas().contains(schema), "schema must be in this run's exact allowlist");
        String createdSha = V76MySqlTestTarget.createdReceiptSha256();
        assertEquals(createdSha, sha(Files.readAllBytes(target.createdReceiptPath())));
        String candidateCommit = target.candidateCommit();
        assertEquals(candidateCommit, createdReceipt.path("candidateCommit").asText());

        var bootstrap = V76MySqlTestTarget.bootstrapCredentials();
        String url = V76MySqlTestTarget.jdbcUrl(schema);
        verifyIdentity(url, schema, bootstrap);
        try (Connection connection = DriverManager.getConnection(url, bootstrap.username(), bootstrap.password())) {
            assertEquals(0, baseTableCount(connection, schema), "SCHEMA-CREATED must still be empty before Flyway");
            assertEquals(0, viewCount(connection, schema), "fresh schema must not contain pre-existing views");
        }

        Flyway flyway = Flyway.configure()
                .dataSource(url, bootstrap.username(), bootstrap.password())
                .schemas(schema)
                .defaultSchema(schema)
                .locations(MIGRATIONS)
                .target(MigrationVersion.fromVersion("76"))
                .load();
        var migrated = flyway.migrate();
        assertEquals(76, migrated.migrationsExecuted, "must execute the complete versioned schema through V76");
        flyway.validate();

        DriverManagerDataSource source = new DriverManagerDataSource(url, bootstrap.username(), bootstrap.password());
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        assertEquals(schema, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(target.mysqlUuid(), jdbc.queryForObject("SELECT @@server_uuid", String.class));
        assertEquals(target.mysqlPort(), jdbc.queryForObject("SELECT @@port", Integer.class));
        CreditSchemaReadiness.requireInstalled(jdbc);

        Map<String, Long> beforeCounts = tableCounts(jdbc, schema);
        assertEquals(124, beforeCounts.size(), "core V1..V76 migration table inventory changed; review before activation");
        assertEquals(CORE_TABLE_NAMES, beforeCounts.keySet(), "base-table set must exactly match fixed core V1..V76 migrations and Flyway history");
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
        verifyIdentity(url, schema, bootstrap);
        var optionalRuntime = installOptionalRuntimeSupport(jdbc, url, schema, bootstrap);

        writeActivatedReceipt(target, schema, candidateCommit, createdSha, beforeCounts, afterCounts, optionalRuntime);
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
        assertEquals(110, jdbc.queryForObject("SELECT voucher_capacity FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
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

    private static OptionalRuntimeSupport installOptionalRuntimeSupport(JdbcTemplate jdbc, String url, String schema,
            V76MySqlTestTarget.Credentials bootstrap) throws Exception {
        ClassPathResource optionalSql = new ClassPathResource(OPTIONAL_ANNOTATION_SQL);
        assertTrue(optionalSql.exists(), "the pinned optional media annotation SQL must be available from qf-infrastructure");
        byte[] scriptBytes;
        try (var input = optionalSql.getInputStream()) { scriptBytes = input.readAllBytes(); }
        String scriptSha = sha(scriptBytes);
        assertEquals(V76MySqlTestTarget.OPTIONAL_RUNTIME_SQL_SHA256, scriptSha,
                "optional runtime support must use the exact reviewed non-Flyway SQL resource");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME='media_asset_annotation'", Integer.class, schema));
        try (Connection connection = DriverManager.getConnection(url, bootstrap.username(), bootstrap.password())) {
            ScriptUtils.executeSqlScript(connection, new EncodedResource(optionalSql, StandardCharsets.UTF_8));
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM media_asset_annotation", Integer.class));
        assertEquals("InnoDB", jdbc.queryForObject("SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME='media_asset_annotation'", String.class, schema));
        String mediaCollation = jdbc.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME='media_asset' AND COLUMN_NAME='id'", String.class, schema);
        String annotationCollation = jdbc.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME='media_asset_annotation' AND COLUMN_NAME='asset_id'", String.class, schema);
        assertEquals(mediaCollation, annotationCollation, "optional asset identifier must preserve the media_asset.id collation");
        List<String> installedNames = jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME", String.class, schema);
        Set<String> expectedNames = new java.util.HashSet<>(CORE_TABLE_NAMES);
        expectedNames.add("media_asset_annotation");
        assertEquals(125, installedNames.size());
        assertEquals(expectedNames, new java.util.HashSet<>(installedNames), "post-bootstrap inventory is 124 Flyway tables plus the one pinned optional runtime table");
        String installedSetSha = sha((String.join("\n", installedNames) + "\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(V76MySqlTestTarget.POST_OPTIONAL_TABLE_INVENTORY_SHA256, installedSetSha);
        return new OptionalRuntimeSupport(scriptSha, installedSetSha, installedNames.size());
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

    private static void verifyIdentity(String url, String schema, V76MySqlTestTarget.Credentials bootstrap) throws Exception {
        var target = V76MySqlTestTarget.descriptor();
        try (Connection connection = DriverManager.getConnection(url, bootstrap.username(), bootstrap.password());
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT @@server_uuid,@@port,@@bind_address,@@datadir,@@read_only,@@super_read_only,DATABASE()")) {
            assertTrue(rows.next());
            assertEquals(target.mysqlUuid(), rows.getString(1));
            assertEquals(target.mysqlPort(), rows.getInt(2));
            assertEquals(target.bindAddress(), rows.getString(3));
            assertEquals(target.datadir(), Path.of(rows.getString(4)).toAbsolutePath().normalize());
            assertEquals(0, rows.getInt(5));
            assertEquals(0, rows.getInt(6));
            assertEquals(schema, rows.getString(7));
        }
    }

    private static void writeActivatedReceipt(V76MySqlTestTarget.RunDescriptor target, String schema, String candidateCommit, String createdSha,
            Map<String, Long> beforeCounts, Map<String, Long> afterCounts, OptionalRuntimeSupport optionalRuntime) throws IOException {
        Path output = target.activatedReceiptPath(schema);
        if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Refusing to overwrite an existing V76 activation receipt");
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("format", "qf-c-v76-schema-activated-v1");
        receipt.put("runId", target.runId());
        receipt.put("runDescriptorSha256", target.sha256());
        receipt.put("candidateCommit", candidateCommit);
        receipt.put("schemaCreatedReceiptSha256", createdSha);
        receipt.put("schema", schema);
        receipt.put("mysqlUuid", target.mysqlUuid());
        receipt.put("mysqlPort", target.mysqlPort());
        receipt.put("bindAddress", target.bindAddress());
        receipt.put("datadir", target.datadir().toString());
        receipt.put("flywayVersion", 76);
        receipt.put("flywayValidation", "PASS");
        receipt.put("coreTableInventorySha256", V76MySqlTestTarget.CORE_TABLE_INVENTORY_SHA256);
        receipt.put("optionalRuntimeSupportSqlPath", OPTIONAL_ANNOTATION_SQL);
        receipt.put("optionalRuntimeSupportSqlSha256", optionalRuntime.sqlSha256());
        receipt.put("optionalRuntimeSupportTable", "media_asset_annotation");
        receipt.put("optionalRuntimeSupportRowsAtBootstrap", 0);
        receipt.put("baseTableCountAfterOptionalRuntimeSupport", optionalRuntime.baseTableCount());
        receipt.put("baseTableSetAfterOptionalRuntimeSupportSha256", optionalRuntime.baseTableSetSha256());
        receipt.put("migrationTableRowCounts", beforeCounts);
        receipt.put("postActivationTableRowCounts", afterCounts);
        receipt.put("businessTablesEmptyBeforeAndAfter", true);
        receipt.put("writerActivated", true);
        receipt.put("activationEvidence", "SYNTHETIC_V76_EMPTY_SCHEMA_TEST");
        byte[] bytes = JSON_BYTES(receipt);
        Files.write(output, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        System.out.println("V76 synthetic schema activated; non-secret evidence=" + output.toAbsolutePath().normalize());
        System.out.println("V76 synthetic schema receipt sha256=" + sha(bytes));
    }

    private static byte[] JSON_BYTES(Map<String, Object> value) {
        try { return new tools.jackson.databind.ObjectMapper().writeValueAsBytes(value); }
        catch (Exception e) { throw new IllegalStateException("Unable to serialize test receipt", e); }
    }

    private static String sha(byte[] input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }

    private record OptionalRuntimeSupport(String sqlSha256, String baseTableSetSha256, int baseTableCount) {}
}
