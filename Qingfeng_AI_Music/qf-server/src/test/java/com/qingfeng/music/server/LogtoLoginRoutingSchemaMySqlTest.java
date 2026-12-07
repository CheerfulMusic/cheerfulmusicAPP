package com.qingfeng.music.server;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import static org.junit.jupiter.api.Assertions.*;

/** Runs only on a separately started, identity-checked local MySQL fixture. */
@EnabledIfEnvironmentVariable(named="QF_LOGTO_SCHEMA_MYSQL_TEST", matches="true")
class LogtoLoginRoutingSchemaMySqlTest {
    private static final String URL="jdbc:mysql://127.0.0.1:57487/?allowPublicKeyRetrieval=true&useSSL=false";

    @BeforeAll static void verifyFixture() throws Exception {
        String expectedUuid=System.getenv("QF_LOGTO_SCHEMA_MYSQL_UUID");
        String expectedDirectory=System.getenv("QF_LOGTO_SCHEMA_MYSQL_DATADIR");
        assertNotNull(expectedUuid,"A dedicated local fixture UUID is required");
        assertNotNull(expectedDirectory,"A dedicated local data directory is required");
        try(var connection=connect(); var statement=connection.createStatement();
            var row=statement.executeQuery("SELECT @@server_uuid,@@port,@@datadir")) {
            assertTrue(row.next());
            assertEquals(expectedUuid,row.getString(1));
            assertEquals(57487,row.getInt(2));
            assertEquals(Path.of(expectedDirectory).toRealPath(),Path.of(row.getString(3)).toRealPath());
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"utf8mb4_unicode_ci","utf8mb4_0900_ai_ci","ascii_bin"})
    void followsTheReferencedColumnAndPreservesExistingRoutes(String collation) throws Exception {
        String database="qf_logto_schema_"+UUID.randomUUID().toString().replace("-","");
        try(var connection=connect(); var statement=connection.createStatement()) {
            statement.execute("CREATE DATABASE "+database+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            try {
                statement.execute("USE "+database);
                String charset=collation.startsWith("ascii")?"ascii":"utf8mb4";
                // Column-level collation differs from both the table and database defaults.
                statement.execute("CREATE TABLE creator(id VARCHAR(36) CHARACTER SET "+charset+" COLLATE "+collation+
                    " PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci");
                install(connection);
                try(var row=statement.executeQuery("SELECT CHARACTER_SET_NAME,COLLATION_NAME FROM information_schema.columns "+
                        "WHERE table_schema=DATABASE() AND table_name='logto_login_route' AND column_name='creator_id'")) {
                    assertTrue(row.next());
                    assertEquals(charset,row.getString(1));
                    assertEquals(collation,row.getString(2));
                }
                statement.executeUpdate("INSERT INTO creator VALUES('known-creator')");
                String columns="(locator_hash,issuer,subject_hash,canonical_hash,creator_id)";
                statement.executeUpdate("INSERT INTO logto_login_route"+columns+" VALUES('"+"a".repeat(64)+
                    "','https://local.example.test/oidc','"+"b".repeat(64)+"','"+"c".repeat(64)+"','known-creator')");
                SQLException missingOwner=assertThrows(SQLException.class,()->statement.executeUpdate(
                    "INSERT INTO logto_login_route"+columns+" VALUES('"+"d".repeat(64)+
                    "','https://local.example.test/oidc','"+"e".repeat(64)+"','"+"f".repeat(64)+"','missing-creator')"));
                assertEquals(1452,missingOwner.getErrorCode());
                install(connection);
                try(var row=statement.executeQuery("SELECT COUNT(*) FROM logto_login_route WHERE creator_id='known-creator'")) {
                    assertTrue(row.next());assertEquals(1,row.getInt(1));
                }
            } finally { statement.execute("DROP DATABASE "+database); }
        }
    }

    private static Connection connect() throws SQLException { return DriverManager.getConnection(URL,"root",""); }
    private static void install(Connection connection) {
        ScriptUtils.executeSqlScript(connection,new FileSystemResource("../deploy/logto/login-routing-schema.mysql.sql"));
    }
}
