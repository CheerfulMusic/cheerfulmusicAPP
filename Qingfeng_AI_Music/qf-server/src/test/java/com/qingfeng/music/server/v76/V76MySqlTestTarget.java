package com.qingfeng.music.server.v76;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Fail-closed identity, receipt, and least-privilege checks for a private synthetic V76 run. */
public final class V76MySqlTestTarget {
    public static final String CORE_TABLE_INVENTORY_SHA256 = "8f9bcb5de87ca0049c1ef6246a9da59fe8e54ef0001289f1d337f66f2a70046c";
    public static final String OPTIONAL_RUNTIME_SQL_PATH = "db/optional/audio_version_annotations.sql";
    public static final String OPTIONAL_RUNTIME_SQL_SHA256 = "85eddf44f79d6b3ebbc6ee81c67bb5d29fbfd2263743db01058f7fac41bb508d";
    public static final String POST_OPTIONAL_TABLE_INVENTORY_SHA256 = "5eebe67b0e8c03daa79bf24bfcf94456f096ded6153f617b642cd3537fc3b369";
    private static final int CORE_TABLE_COUNT = 124;
    private static final int POST_OPTIONAL_TABLE_COUNT = 125;
    private static final String DESCRIPTOR_FORMAT = "qf-c-v76-run-descriptor-v2";
    private static final Pattern RUN_ID = Pattern.compile("20[0-9]{6}T[0-9]{6}Z-[0-9a-f]{8}");
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F-]{36}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private V76MySqlTestTarget() {}

    public record RunDescriptor(
            Path file,
            Path runDirectory,
            String sha256,
            String runId,
            String candidateCommit,
            String mysqlUuid,
            String mysqlVersion,
            String bindAddress,
            int mysqlPort,
            Path datadir,
            String executionSchema,
            String quickSchema) {
        public String schema(String schemaKind) {
            return switch (schemaKind) {
                case "execution", "execution-api", "execution-worker" -> executionSchema;
                case "quick", "quick-api" -> quickSchema;
                default -> throw new IllegalArgumentException("Unknown V76 schema kind");
            };
        }

        public List<String> schemas() { return List.of(executionSchema, quickSchema); }
        public Path createdReceiptPath() { return runDirectory.resolve("SCHEMA-CREATED.json"); }
        public Path activatedReceiptPath(String schema) {
            if (!schemas().contains(schema)) throw new IllegalArgumentException("Schema is outside this V76 run");
            return runDirectory.resolve("SCHEMA-ACTIVATED-" + schema + ".json");
        }
    }

    public static RunDescriptor descriptor() {
        try {
            Path file = Path.of(requiredProperty("qf.v76.run-descriptor-file")).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalStateException("Private V76 run descriptor is absent or not a regular file");
            Path realFile = file.toRealPath();
            if (!realFile.equals(file)) throw new IllegalStateException("V76 run descriptor path resolves through an alias");
            byte[] bytes = Files.readAllBytes(file);
            String actualSha = sha256(bytes);
            requireSha(requiredProperty("qf.v76.run-descriptor-sha256"), actualSha, "V76 run descriptor");

            JsonNode root = JSON.readTree(bytes);
            if (!DESCRIPTOR_FORMAT.equals(text(root, "format")))
                throw new IllegalStateException("Unsupported V76 run descriptor format");
            String runId = text(root, "runId");
            if (!RUN_ID.matcher(runId).matches()) throw new IllegalStateException("V76 run ID is malformed");
            Path runDirectory = file.getParent();
            if (!"RUN-DESCRIPTOR.json".equals(file.getFileName().toString())
                    || runDirectory == null || !runDirectory.getFileName().toString().equals(runId)
                    || !Path.of("D:/it_ai/audits/summit-c-20261204/v76-writer-runs").toRealPath()
                            .equals(runDirectory.getParent().toRealPath()))
                throw new IllegalStateException("V76 descriptor is outside its exact per-run audit directory");
            if (Files.isSymbolicLink(runDirectory) || !Files.isDirectory(runDirectory, LinkOption.NOFOLLOW_LINKS)
                    || !runDirectory.toRealPath().equals(runDirectory))
                throw new IllegalStateException("V76 run directory is not a private canonical directory");

            String candidateCommit = text(root, "candidateCommit");
            if (!candidateCommit.matches("[0-9a-f]{40}")
                    || !candidateCommit.equals(requiredProperty("qf.v76.candidate-commit")))
                throw new IllegalStateException("V76 descriptor is not bound to the explicitly pinned candidate commit");

            JsonNode mysql = root.path("mysql");
            String mysqlUuid = text(mysql, "uuid");
            if (!UUID.matcher(mysqlUuid).matches()) throw new IllegalStateException("MySQL UUID is malformed");
            String mysqlVersion = text(mysql, "version");
            if (!"8.0.46".equals(mysqlVersion)) throw new IllegalStateException("V76 tests require the pinned MySQL 8.0.46 engine");
            String bindAddress = text(mysql, "bindAddress");
            int port = integer(mysql, "port");
            if (!"127.0.0.1".equals(bindAddress) || port < 57000 || port > 57999)
                throw new IllegalStateException("V76 MySQL target must use one approved loopback 57xxx port");
            Path datadir = Path.of(text(mysql, "dataDir")).toAbsolutePath().normalize();
            Path mysqlRoot = Path.of("D:/it_ai/audits/summit-c-20261204/mysql").toRealPath();
            if (Files.isSymbolicLink(datadir) || !Files.isDirectory(datadir, LinkOption.NOFOLLOW_LINKS)
                    || !datadir.toRealPath().equals(datadir) || !datadir.startsWith(mysqlRoot)
                    || !runId.equals(datadir.getParent().getFileName().toString())
                    || !"data".equals(datadir.getFileName().toString()))
                throw new IllegalStateException("V76 MySQL datadir is not this run's canonical private data directory");

            JsonNode schemas = root.path("schemas");
            String execution = text(schemas, "execution");
            String quick = text(schemas, "quick");
            String prefix = "qf_summit_" + runId.substring(0, 8) + "_" + runId.substring(runId.length() - 8);
            if (!execution.equals(prefix + "_execution") || !quick.equals(prefix + "_quick") || execution.equals(quick))
                throw new IllegalStateException("V76 schemas are not the unique execution/quick pair derived from this run ID");
            requireIdentifier(execution);
            requireIdentifier(quick);

            JsonNode pins = root.path("pins");
            if (integer(pins, "coreBaseTableCount") != CORE_TABLE_COUNT
                    || !CORE_TABLE_INVENTORY_SHA256.equals(text(pins, "coreTableInventorySha256"))
                    || !OPTIONAL_RUNTIME_SQL_PATH.equals(text(pins, "optionalSqlPath"))
                    || !OPTIONAL_RUNTIME_SQL_SHA256.equals(text(pins, "optionalSqlSha256"))
                    || integer(pins, "postOptionalTableCount") != POST_OPTIONAL_TABLE_COUNT
                    || !POST_OPTIONAL_TABLE_INVENTORY_SHA256.equals(text(pins, "postOptionalTableSetSha256")))
                throw new IllegalStateException("V76 descriptor table/optional-resource pins differ from the reviewed values");

            return new RunDescriptor(file, runDirectory, actualSha, runId, candidateCommit, mysqlUuid,
                    mysqlVersion, bindAddress, port, datadir, execution, quick);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to verify the private V76 run descriptor", e);
        }
    }

    public static void registerWriterProperties(DynamicPropertyRegistry registry, String roleKind) {
        requireWriterTestOptIn();
        RunDescriptor run = descriptor();
        String schema = run.schema(roleKind);
        Credentials credentials = credentialsFor(roleKind);
        String activationKind = schema.equals(run.executionSchema()) ? "execution" : "quick";
        requireCreatedReceipt();
        String createdSha = createdReceiptSha256();
        verifyActivatedReceipt(run, schema, activationKind, createdSha, credentials);
        verifyServer(run, schema, credentials);

        registry.add("spring.datasource.url", () -> jdbcUrl(run, schema));
        registry.add("spring.datasource.username", credentials::username);
        registry.add("spring.datasource.password", credentials::password);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("qingfeng.credits.writer-fence.enabled", () -> "true");
        registry.add("qingfeng.credits.writer-fence.expected-database", () -> schema);
        registry.add("qingfeng.credits.writer-fence.expected-port", () -> Integer.toString(run.mysqlPort()));
    }

    public static void requireBootstrapOptIn() {
        if (!"true".equals(System.getProperty("qf.v76.bootstrap.enabled")))
            throw new IllegalStateException("V76 bootstrap requires explicit qf.v76.bootstrap.enabled=true");
        requirePinnedConnectionProperties();
        bootstrapSchema();
    }

    public static void requireWriterTestOptIn() {
        if (!"true".equals(System.getProperty("qf.v76.writer-tests.enabled")))
            throw new IllegalStateException("V76 writer tests require explicit qf.v76.writer-tests.enabled=true");
        requirePinnedConnectionProperties();
    }

    public static String bootstrapSchema() {
        String schema = descriptor().schema(requiredProperty("qf.v76.bootstrap.schema"));
        if (!descriptor().schemas().contains(schema)) throw new IllegalStateException("Bootstrap schema is outside this run");
        return schema;
    }

    public static JsonNode requireCreatedReceipt() {
        RunDescriptor run = descriptor();
        Path path = run.createdReceiptPath();
        Path suppliedPath = readPinnedPathProperty("qf.v76.schema-created-file", "SCHEMA-CREATED receipt");
        if (!path.equals(suppliedPath)) throw new IllegalStateException("SCHEMA-CREATED path differs from this run descriptor");
        byte[] bytes = readPinnedFile(path, requiredProperty("qf.v76.schema-created-sha256"), "SCHEMA-CREATED receipt");
        try {
            JsonNode receipt = JSON.readTree(bytes);
            if (!"qf-c-v76-schema-created-v1".equals(text(receipt, "format"))
                    || !"SCHEMAS_CREATED_EMPTY".equals(text(receipt, "state"))
                    || !run.runId().equals(text(receipt, "runId"))
                    || !run.sha256().equals(text(receipt, "runDescriptorSha256"))
                    || !run.candidateCommit().equals(text(receipt, "candidateCommit"))
                    || !run.mysqlUuid().equals(text(receipt, "mysqlUuid"))
                    || integer(receipt, "mysqlPort") != run.mysqlPort()
                    || !run.bindAddress().equals(text(receipt, "bindAddress"))
                    || !run.datadir().equals(Path.of(text(receipt, "datadir")).toAbsolutePath().normalize())
                    || integer(receipt, "tablesCreated") != 0
                    || integer(receipt, "migrationsRun") != 0
                    || receipt.path("writerActivated").asBoolean(true))
                throw new IllegalStateException("SCHEMA-CREATED receipt does not match this run descriptor");
            JsonNode schemas = receipt.path("schemas");
            if (!schemas.isArray() || schemas.size() != 2
                    || !containsExactly(schemas, run.schemas()))
                throw new IllegalStateException("SCHEMA-CREATED receipt does not bind exactly the two run schemas");
            return receipt;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read the same-run SCHEMA-CREATED receipt", e);
        }
    }

    public static String createdReceiptSha256() {
        String sha = requiredProperty("qf.v76.schema-created-sha256");
        requireHexSha(sha, "SCHEMA-CREATED receipt SHA");
        return sha;
    }

    public static String candidateCommit() { return descriptor().candidateCommit(); }

    public static Path activationReceiptPath(String schema) { return descriptor().activatedReceiptPath(schema); }

    public static String jdbcUrl(String schema) {
        RunDescriptor run = descriptor();
        requireKnownSchema(run, schema);
        return jdbcUrl(run, schema);
    }

    public static Connection open(String schema, String roleKind) throws SQLException {
        RunDescriptor run = descriptor();
        requireKnownSchema(run, schema);
        Credentials credentials = credentialsFor(roleKind);
        return DriverManager.getConnection(jdbcUrl(run, schema), credentials.username(), credentials.password());
    }

    public static void verifyBootstrapServer(String schema) {
        RunDescriptor run = descriptor();
        requireKnownSchema(run, schema);
        verifyServer(run, schema, bootstrapCredentials());
    }

    public static Credentials bootstrapCredentials() {
        String username = System.getenv("QF_V76_BOOTSTRAP_USER");
        String password = System.getenv("QF_V76_BOOTSTRAP_PASSWORD");
        if (username == null || username.isBlank() || password == null || !"root".equalsIgnoreCase(username))
            throw new IllegalStateException("Explicit private local bootstrap credentials are required");
        return new Credentials(username, password);
    }

    public static final class Credentials {
        private final String username;
        private final String password;
        private Credentials(String username, String password) { this.username = username; this.password = password; }
        public String username() { return username; }
        public String password() { return password; }
        @Override public String toString() { return "Credentials[redacted]"; }
    }

    private static void verifyOptionalRuntimeTable(String schema, Credentials credentials) {
        RunDescriptor run = descriptor();
        requireKnownSchema(run, schema);
        try (Connection connection = DriverManager.getConnection(jdbcUrl(run, schema), credentials.username(), credentials.password());
             var statement = connection.createStatement()) {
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
            throw new IllegalStateException("Unable to verify the pinned optional runtime table using the configured writer role", e);
        }
    }

    private static void verifyActivatedReceipt(RunDescriptor run, String schema, String kind,
            String createdSha, Credentials credentials) {
        String expectedSha = requiredProperty("qf.v76.activated-sha256-" + kind);
        Path path = run.activatedReceiptPath(schema);
        Path suppliedPath = Path.of(requiredProperty("qf.v76.activated-file-" + kind)).toAbsolutePath().normalize();
        if (!path.equals(suppliedPath)) throw new IllegalStateException("Schema activation receipt path differs from this run descriptor");
        byte[] bytes = readPinnedFile(path, expectedSha, "schema activation receipt");
        try {
            JsonNode receipt = JSON.readTree(bytes);
            if (!"qf-c-v76-schema-activated-v1".equals(text(receipt, "format"))
                    || !run.runId().equals(text(receipt, "runId"))
                    || !run.sha256().equals(text(receipt, "runDescriptorSha256"))
                    || !run.candidateCommit().equals(text(receipt, "candidateCommit"))
                    || !schema.equals(text(receipt, "schema"))
                    || !run.mysqlUuid().equals(text(receipt, "mysqlUuid"))
                    || integer(receipt, "mysqlPort") != run.mysqlPort()
                    || !run.bindAddress().equals(text(receipt, "bindAddress"))
                    || !run.datadir().equals(Path.of(text(receipt, "datadir")).toAbsolutePath().normalize())
                    || integer(receipt, "flywayVersion") != 76
                    || !"PASS".equals(text(receipt, "flywayValidation"))
                    || !CORE_TABLE_INVENTORY_SHA256.equals(text(receipt, "coreTableInventorySha256"))
                    || !OPTIONAL_RUNTIME_SQL_PATH.equals(text(receipt, "optionalRuntimeSupportSqlPath"))
                    || !OPTIONAL_RUNTIME_SQL_SHA256.equals(text(receipt, "optionalRuntimeSupportSqlSha256"))
                    || !"media_asset_annotation".equals(text(receipt, "optionalRuntimeSupportTable"))
                    || integer(receipt, "optionalRuntimeSupportRowsAtBootstrap") != 0
                    || integer(receipt, "baseTableCountAfterOptionalRuntimeSupport") != POST_OPTIONAL_TABLE_COUNT
                    || !POST_OPTIONAL_TABLE_INVENTORY_SHA256.equals(text(receipt, "baseTableSetAfterOptionalRuntimeSupportSha256"))
                    || !receipt.path("businessTablesEmptyBeforeAndAfter").asBoolean(false)
                    || !receipt.path("writerActivated").asBoolean(false)
                    || !createdSha.equals(text(receipt, "schemaCreatedReceiptSha256")))
                throw new IllegalStateException("Schema activation receipt does not match the requested run and candidate");
            verifyOptionalRuntimeTable(schema, credentials);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to verify the same-run schema activation receipt", e);
        }
    }

    private static void verifyServer(RunDescriptor run, String schema, Credentials credentials) {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(run, schema), credentials.username(), credentials.password());
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT @@server_uuid,@@version,@@port,@@bind_address,@@datadir,@@read_only,@@super_read_only,DATABASE(),CURRENT_USER()")) {
            if (!rows.next()
                    || !run.mysqlUuid().equals(rows.getString(1))
                    || !run.mysqlVersion().equals(rows.getString(2))
                    || rows.getInt(3) != run.mysqlPort()
                    || !run.bindAddress().equals(rows.getString(4))
                    || !run.datadir().equals(Path.of(rows.getString(5)).toAbsolutePath().normalize())
                    || rows.getInt(6) != 0 || rows.getInt(7) != 0
                    || !schema.equals(rows.getString(8))
                    || !runAsUsername(rows.getString(9), credentials.username()))
                throw new IllegalStateException("Actual MySQL identity differs from this run descriptor");
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to verify actual MySQL identity with the configured non-root role", e);
        }
    }

    private static boolean runAsUsername(String currentUser, String expectedUsername) {
        if (currentUser == null) return false;
        int separator = currentUser.indexOf('@');
        return separator > 0 && expectedUsername.equals(currentUser.substring(0, separator));
    }

    private static void requirePinnedConnectionProperties() {
        RunDescriptor run = descriptor();
        if (!Integer.toString(run.mysqlPort()).equals(System.getenv("QF_EXECUTION_MYSQL_TEST_PORT"))
                || !Integer.toString(run.mysqlPort()).equals(System.getenv("QF_QUICK_MYSQL_TEST_PORT")))
            throw new IllegalStateException("Both test-only MySQL port environment variables must match the pinned instance");
    }

    private static Credentials credentialsFor(String roleKind) {
        String suffix = switch (roleKind) {
            case "execution" , "execution-api" -> "EXECUTION_API";
            case "execution-worker" -> "EXECUTION_WORKER";
            case "quick", "quick-api" -> "QUICK_API";
            default -> throw new IllegalArgumentException("Unknown V76 writer role kind");
        };
        String prefix = "QF_V76_" + suffix;
        String username = System.getenv(prefix + "_USER");
        String password = System.getenv(prefix + "_PASSWORD");
        if (username == null || !username.matches("c_v76_[A-Za-z0-9_]{1,40}")
                || "root".equalsIgnoreCase(username) || password == null || password.length() < 32)
            throw new IllegalStateException("Explicit synthetic non-root V76 writer credentials are missing or malformed: " + suffix);
        return new Credentials(username, password);
    }

    private static Path readPinnedPathProperty(String pathProperty, String what) {
        Path path = Path.of(requiredProperty(pathProperty)).toAbsolutePath().normalize();
        RunDescriptor run = descriptor();
        if (!path.equals(run.createdReceiptPath())) throw new IllegalStateException(what + " path must be the exact same-run file");
        return path;
    }

    private static byte[] readPinnedFile(Path path, String expectedSha, String what) {
        try {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !path.toRealPath().equals(path))
                throw new IllegalStateException(what + " is absent, aliased, or not a regular file");
            byte[] bytes = Files.readAllBytes(path);
            requireSha(expectedSha, sha256(bytes), what);
            return bytes;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to verify " + what, e);
        }
    }

    private static String jdbcUrl(RunDescriptor run, String schema) {
        requireKnownSchema(run, schema);
        return "jdbc:mysql://127.0.0.1:" + run.mysqlPort() + "/" + schema
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true";
    }

    private static void requireKnownSchema(RunDescriptor run, String schema) {
        if (!run.schemas().contains(schema) || !schema.matches("qf_summit_[0-9]{8}_[0-9a-f]{8}_(execution|quick)"))
            throw new IllegalArgumentException("Schema is outside this run's exact synthetic allowlist");
    }

    private static boolean containsExactly(JsonNode array, List<String> expected) {
        java.util.HashSet<String> values = new java.util.HashSet<>();
        for (JsonNode node : array) {
            if (!node.isTextual() || !values.add(node.asText())) return false;
        }
        return values.size() == expected.size() && values.containsAll(expected);
    }

    private static void requireIdentifier(String value) {
        if (!value.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || "qingfeng_music".equalsIgnoreCase(value))
            throw new IllegalStateException("Unsafe or production schema name in V76 descriptor");
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Required explicit V76 property is missing: " + name);
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw new IllegalStateException("V76 descriptor/receipt field is missing: " + field);
        return value.asText();
    }

    private static int integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalStateException("V76 descriptor/receipt integer is missing: " + field);
        return value.asInt();
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
    }

    private static void requireSha(String expected, String actual, String what) {
        requireHexSha(expected, what + " SHA");
        if (!MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                actual.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new IllegalStateException(what + " SHA-256 does not match its independent pin");
    }

    private static void requireHexSha(String value, String what) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IllegalStateException(what + " is not a lowercase SHA-256 pin");
    }
}
