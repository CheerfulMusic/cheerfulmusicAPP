package com.qingfeng.music.server.v76;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Fail-closed identity and activation receipt checks for this run's synthetic V76 schemas. */
public final class V76MySqlTestTarget {
    public static final int MYSQL_PORT = 57346;
    public static final String MYSQL_UUID = "2a75ec43-ef9f-11f1-a873-84a938421519";
    public static final String RUN_ID = "20261204T060215Z-v76fix01";
    public static final String DATADIR = "D:\\it_ai\\audits\\summit-c-20261204\\mysql\\20261204T045408Z-c530cbb0\\data";
    public static final List<String> SCHEMAS = List.of("qf_summit_2026120403", "qf_summit_2026120404");
    public static final String CORE_TABLE_INVENTORY_SHA256 = "8f9bcb5de87ca0049c1ef6246a9da59fe8e54ef0001289f1d337f66f2a70046c";
    public static final String OPTIONAL_RUNTIME_SQL_SHA256 = "85eddf44f79d6b3ebbc6ee81c67bb5d29fbfd2263743db01058f7fac41bb508d";
    public static final String POST_OPTIONAL_TABLE_INVENTORY_SHA256 = "5eebe67b0e8c03daa79bf24bfcf94456f096ded6153f617b642cd3537fc3b369";
    private static final String JDBC_PREFIX = "jdbc:mysql://127.0.0.1:" + MYSQL_PORT + "/";
    private static final String JDBC_SUFFIX = "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true";
    private static final ObjectMapper JSON = new ObjectMapper();

    private V76MySqlTestTarget() {}

    public static void registerWriterProperties(DynamicPropertyRegistry registry, String schemaKind) {
        requireWriterTestOptIn();
        String schema = switch (schemaKind) {
            case "execution" -> requiredProperty("qf.v76.execution-schema");
            case "quick" -> requiredProperty("qf.v76.quick-schema");
            default -> throw new IllegalArgumentException("Unknown V76 schema kind");
        };
        requireKnownSchema(schema);
        try { requireCreatedReceipt(); }
        catch (IOException e) { throw new IllegalStateException("Unable to verify same-run SCHEMA-CREATED receipt", e); }
        verifyActivatedReceipt(schema, requiredProperty("qf.v76.activated-sha256-" + schemaKind));
        verifyServer(schema);

        registry.add("spring.datasource.url", () -> JDBC_PREFIX + schema + JDBC_SUFFIX);
        registry.add("spring.datasource.username", () -> "root");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("qingfeng.credits.writer-fence.enabled", () -> "true");
        registry.add("qingfeng.credits.writer-fence.expected-database", () -> schema);
        registry.add("qingfeng.credits.writer-fence.expected-port", () -> Integer.toString(MYSQL_PORT));
    }

    public static void requireBootstrapOptIn() {
        if (!"true".equals(System.getProperty("qf.v76.bootstrap.enabled")))
            throw new IllegalStateException("V76 bootstrap requires explicit qf.v76.bootstrap.enabled=true");
        requirePinnedConnectionProperties();
    }

    public static void requireWriterTestOptIn() {
        requireExplicitWriterOptIn();
        requirePinnedConnectionProperties();
        requireTestPortEnvironment("QF_EXECUTION_MYSQL_TEST_PORT");
        requireTestPortEnvironment("QF_QUICK_MYSQL_TEST_PORT");
    }

    public static String jdbcUrl(String schema) {
        requireKnownSchema(schema);
        return JDBC_PREFIX + schema + JDBC_SUFFIX;
    }

    public static Connection open(String schema) throws SQLException {
        requireKnownSchema(schema);
        return DriverManager.getConnection(jdbcUrl(schema), "root", "");
    }

    public static JsonNode requireCreatedReceipt() throws IOException {
        String file = requiredProperty("qf.v76.schema-created-file");
        String expectedSha = requiredProperty("qf.v76.schema-created-sha256");
        Path path = Path.of(file).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path))
            throw new IllegalStateException("Same-run SCHEMA-CREATED receipt is absent or not a regular file");
        byte[] bytes = Files.readAllBytes(path);
        requireSha(expectedSha, sha256(bytes), "SCHEMA-CREATED receipt");
        JsonNode receipt = JSON.readTree(bytes);
        if (!"qf-c-v76-schema-created-v1".equals(text(receipt, "format"))
                || !RUN_ID.equals(text(receipt, "runId"))
                || !MYSQL_UUID.equals(text(receipt, "mysqlUuid"))
                || number(receipt, "mysqlPort") != MYSQL_PORT
                || !"127.0.0.1".equals(text(receipt, "bindAddress"))
                || !Path.of(DATADIR).toAbsolutePath().normalize().equals(Path.of(text(receipt, "datadir")).toAbsolutePath().normalize())
                || number(receipt, "tablesCreated") != 0
                || number(receipt, "migrationsRun") != 0
                || receipt.path("writerActivated").asBoolean(true))
            throw new IllegalStateException("SCHEMA-CREATED receipt does not match this isolated run");
        String candidateCommit = requiredProperty("qf.v76.candidate-commit");
        if (!candidateCommit.equals(text(receipt, "candidateCommit")))
            throw new IllegalStateException("SCHEMA-CREATED receipt is bound to another candidate commit");
        JsonNode schemas = receipt.path("schemas");
        if (!schemas.isArray() || schemas.size() != SCHEMAS.size())
            throw new IllegalStateException("SCHEMA-CREATED receipt schema set is incomplete");
        for (String schema : SCHEMAS) {
            boolean found = false;
            for (JsonNode item : schemas) if (schema.equals(item.asText())) found = true;
            if (!found) throw new IllegalStateException("SCHEMA-CREATED receipt schema set is wrong");
        }
        verifyServer(SCHEMAS.get(0));
        return receipt;
    }

    private static void verifyActivatedReceipt(String schema, String expectedSha) {
        try {
            String file = requiredProperty("qf.v76.activated-file-" + (schema.equals(SCHEMAS.get(0)) ? "execution" : "quick"));
            Path path = Path.of(file).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path) || Files.isSymbolicLink(path))
                throw new IllegalStateException("Same-run schema activation receipt is absent or not a regular file");
            byte[] bytes = Files.readAllBytes(path);
            requireSha(expectedSha, sha256(bytes), "schema activation receipt");
            JsonNode receipt = JSON.readTree(bytes);
            if (!"qf-c-v76-schema-activated-v1".equals(text(receipt, "format"))
                    || !RUN_ID.equals(text(receipt, "runId"))
                    || !schema.equals(text(receipt, "schema"))
                    || !MYSQL_UUID.equals(text(receipt, "mysqlUuid"))
                    || number(receipt, "mysqlPort") != MYSQL_PORT
                    || !"127.0.0.1".equals(text(receipt, "bindAddress"))
                    || number(receipt, "flywayVersion") != 76
                    || !"PASS".equals(text(receipt, "flywayValidation"))
                    || !CORE_TABLE_INVENTORY_SHA256.equals(text(receipt, "coreTableInventorySha256"))
                    || !"db/optional/audio_version_annotations.sql".equals(text(receipt, "optionalRuntimeSupportSqlPath"))
                    || !OPTIONAL_RUNTIME_SQL_SHA256.equals(text(receipt, "optionalRuntimeSupportSqlSha256"))
                    || !"media_asset_annotation".equals(text(receipt, "optionalRuntimeSupportTable"))
                    || number(receipt, "optionalRuntimeSupportRowsAtBootstrap") != 0
                    || number(receipt, "baseTableCountAfterOptionalRuntimeSupport") != 125
                    || !POST_OPTIONAL_TABLE_INVENTORY_SHA256.equals(text(receipt, "baseTableSetAfterOptionalRuntimeSupportSha256"))
                    || !receipt.path("businessTablesEmptyBeforeAndAfter").asBoolean(false)
                    || !receipt.path("writerActivated").asBoolean(false))
                throw new IllegalStateException("Schema activation receipt does not match the requested target");
            if (!requiredProperty("qf.v76.candidate-commit").equals(text(receipt, "candidateCommit")))
                throw new IllegalStateException("Schema activation receipt is bound to another candidate commit");
            String createdSha = requiredProperty("qf.v76.schema-created-sha256");
            requireSha(createdSha, text(receipt, "schemaCreatedReceiptSha256"), "bound SCHEMA-CREATED receipt");
            verifyOptionalRuntimeTable(schema);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to verify same-run schema activation receipt", e);
        }
    }

    private static void verifyOptionalRuntimeTable(String schema) {
        try (Connection connection = open(schema); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='media_asset_annotation' AND ENGINE='InnoDB'")) {
                if (!rows.next() || rows.getLong(1) != 1) throw new IllegalStateException("Pinned optional media annotation table is absent");
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='media_asset_annotation' AND COLUMN_NAME IN ('asset_id','note','note_version','deleted_at')")) {
                if (!rows.next() || rows.getLong(1) != 4) throw new IllegalStateException("Pinned optional media annotation columns are incomplete");
            }
            try (var rows = statement.executeQuery("SELECT m.COLLATION_NAME,a.COLLATION_NAME FROM information_schema.COLUMNS m JOIN information_schema.COLUMNS a ON a.TABLE_SCHEMA=m.TABLE_SCHEMA AND a.TABLE_NAME='media_asset_annotation' AND a.COLUMN_NAME='asset_id' WHERE m.TABLE_SCHEMA=DATABASE() AND m.TABLE_NAME='media_asset' AND m.COLUMN_NAME='id'")) {
                if (!rows.next() || !java.util.Objects.equals(rows.getString(1), rows.getString(2)))
                    throw new IllegalStateException("Optional media annotation identifier collation differs from media_asset.id");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to verify the pinned optional media annotation table", e);
        }
    }

    private static void verifyServer(String schema) {
        requirePinnedConnectionProperties();
        try (Connection connection = open(schema);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT @@server_uuid,@@port,@@bind_address,@@datadir,@@read_only,@@super_read_only,DATABASE()")) {
            if (!rows.next()
                    || !MYSQL_UUID.equals(rows.getString(1))
                    || rows.getInt(2) != MYSQL_PORT
                    || !"127.0.0.1".equals(rows.getString(3))
                    || !Path.of(DATADIR).toAbsolutePath().normalize().equals(Path.of(rows.getString(4)).toAbsolutePath().normalize())
                    || rows.getInt(5) != 0 || rows.getInt(6) != 0
                    || !schema.equals(rows.getString(7)))
                throw new IllegalStateException("Actual MySQL identity differs from the fixed C-only synthetic target");
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to verify the fixed synthetic MySQL target", e);
        }
    }

    private static void requirePinnedConnectionProperties() {
        if (Integer.parseInt(requiredProperty("qf.v76.mysql-port")) != MYSQL_PORT
                || !MYSQL_UUID.equals(requiredProperty("qf.v76.mysql-uuid"))
                || !Path.of(DATADIR).toAbsolutePath().normalize().equals(Path.of(requiredProperty("qf.v76.mysql-datadir")).toAbsolutePath().normalize())
                || !RUN_ID.equals(requiredProperty("qf.v76.run-id")))
            throw new IllegalStateException("V76 test target properties do not match this C-only MySQL run");
        if (!requiredProperty("qf.v76.candidate-commit").matches("[0-9a-f]{40}"))
            throw new IllegalStateException("V76 candidate commit must be a full Git SHA");
    }

    private static void requireExplicitWriterOptIn() {
        if (!"true".equals(System.getProperty("qf.v76.writer-tests.enabled")))
            throw new IllegalStateException("V76 writer tests require explicit qf.v76.writer-tests.enabled=true");
    }

    private static void requireTestPortEnvironment(String name) {
        if (!Integer.toString(MYSQL_PORT).equals(System.getenv(name)))
            throw new IllegalStateException(name + " must explicitly match the isolated 57346 port");
    }

    private static void requireKnownSchema(String schema) {
        if (!SCHEMAS.contains(schema) || !schema.matches("qf_summit_[0-9]+"))
            throw new IllegalArgumentException("Schema is outside the two schemas created for this run");
    }

    private static String requiredProperty(String key) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Required V76 test property is missing: " + key);
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw new IllegalStateException("Receipt field is missing: " + field);
        return value.asText();
    }

    private static long number(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber()) throw new IllegalStateException("Receipt field is not an integer: " + field);
        return value.asLong();
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
    }

    private static void requireSha(String expected, String actual, String what) {
        if (!expected.matches("[0-9a-f]{64}") || !MessageDigest.isEqual(expected.getBytes(), actual.getBytes()))
            throw new IllegalStateException(what + " SHA-256 does not match the independently supplied pin");
    }
}
