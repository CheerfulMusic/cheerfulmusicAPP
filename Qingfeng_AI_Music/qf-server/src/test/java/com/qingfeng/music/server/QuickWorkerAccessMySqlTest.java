package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcQuickCreationRepository;
import com.qingfeng.music.infrastructure.persistence.usage.JdbcUsageBudget;
import com.qingfeng.music.usage.UsageBudget.Kind;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Reproduces the production worker's session privileges and legacy/queue collations. */
@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT", matches="57[0-9]{3}")
class QuickWorkerAccessMySqlTest {
    private JdbcTemplate admin;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private String schema;
    private String account;
    private final String owner = UUID.randomUUID().toString();
    private final String work = UUID.randomUUID().toString();

    @BeforeEach void open() {
        int port = Integer.parseInt(System.getenv("QF_QUICK_MYSQL_TEST_PORT"));
        assertEquals(57346, port);
        String base = "jdbc:mysql://127.0.0.1:" + port + "/";
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        admin = new JdbcTemplate(new DriverManagerDataSource(base + options, "root", ""));
        assertEquals("8.0.46", admin.queryForObject("SELECT VERSION()", String.class));
        assertNotEquals("32d266cb-ee34-11f1-8307-00163e0e799a",
                admin.queryForObject("SELECT @@server_uuid", String.class));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        schema = "quick_worker_" + suffix;
        account = "'qw_" + suffix.substring(0, 20) + "'@'127.0.0.1'";
        admin.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        admin = new JdbcTemplate(new DriverManagerDataSource(base + schema + options, "root", ""));
        admin.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        admin.execute("CREATE TABLE creator_session(token_hash VARCHAR(64) PRIMARY KEY, creator_id VARCHAR(36), expires_at TIMESTAMP(6), INDEX(creator_id))");
        admin.execute("CREATE TABLE music_work(id VARCHAR(36) PRIMARY KEY, owner_id VARCHAR(36), deleted_at TIMESTAMP(6))");
        admin.execute("CREATE TABLE model_usage_lock(kind VARCHAR(16) PRIMARY KEY)");
        admin.execute("CREATE TABLE model_usage_reservation(kind VARCHAR(16),work_id VARCHAR(36),request_key VARCHAR(36),owner_id VARCHAR(36),usage_day DATE,created_at TIMESTAMP(6),PRIMARY KEY(kind,work_id,request_key))");
        admin.execute("CREATE TABLE quick_creation(id VARCHAR(36) PRIMARY KEY,work_id VARCHAR(36),lyrics_key VARCHAR(36),status VARCHAR(32),next_attempt_at TIMESTAMP(6),lease_token VARCHAR(36),lease_until TIMESTAMP(6))");
        admin.execute("CREATE TABLE ai_capacity_job(lane VARCHAR(16),scope_id VARCHAR(36),request_key VARCHAR(36),state VARCHAR(32),INDEX(lane,scope_id,request_key)) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        admin.execute("CREATE USER " + account + " IDENTIFIED BY 'isolated-worker-only'");
        for (String table : List.of("creator", "model_usage_lock", "quick_creation"))
            admin.execute("GRANT SELECT,UPDATE ON " + schema + "." + table + " TO " + account);
        for (String table : List.of("creator_session", "music_work", "ai_capacity_job"))
            admin.execute("GRANT SELECT ON " + schema + "." + table + " TO " + account);
        admin.execute("GRANT SELECT,INSERT ON " + schema + ".model_usage_reservation TO " + account);
        var source = new DriverManagerDataSource(base + schema + options,
                "qw_" + suffix.substring(0, 20), "isolated-worker-only");
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        admin.update("INSERT INTO creator VALUES(?)", owner);
        admin.update("INSERT INTO creator_session VALUES('session',?,TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(6)))", owner);
        admin.update("INSERT INTO music_work VALUES(?,?,NULL)", work, owner);
        admin.execute("INSERT INTO model_usage_lock VALUES('LYRICS'),('MUSIC')");
    }

    @AfterEach void close() {
        if (admin != null && account != null) admin.execute("DROP USER IF EXISTS " + account);
        if (admin != null && schema != null) admin.execute("DROP DATABASE IF EXISTS " + schema);
    }

    private JdbcUsageBudget budget() {
        var unlimited = new JdbcUsageBudget.Limits(-1, -1, -1, -1);
        return new JdbcUsageBudget(db, tx, Map.of(Kind.LYRICS, unlimited, Kind.MUSIC, unlimited),
                Clock.systemUTC(), ZoneOffset.UTC);
    }

    @Test void selectOnlySessionAccountReservesLyricsAndMusicExactlyOnce() {
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> tx.executeWithoutResult(status -> db.queryForList(
                        "SELECT token_hash FROM creator_session WHERE creator_id=? FOR UPDATE", owner)));
        var budget = budget();
        for (Kind kind : List.of(Kind.LYRICS, Kind.MUSIC)) {
            String key = UUID.randomUUID().toString();
            budget.reserve(owner, work, key, kind);
            budget.reserve(owner, work, key, kind);
        }
        assertEquals(2, admin.queryForObject("SELECT COUNT(*) FROM model_usage_reservation", Integer.class));
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> db.update("UPDATE creator_session SET expires_at=CURRENT_TIMESTAMP WHERE creator_id=?", owner));
    }

    @Test void expiredSessionCannotReserveQueuedLyrics() {
        admin.update("UPDATE creator_session SET expires_at=TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP)");
        var error = assertThrows(DomainException.class, () -> budget().reserveQueued(owner, work,
                UUID.randomUUID().toString(), Kind.LYRICS));
        assertEquals("CREATOR_SESSION_CHANGED", error.code());
        assertEquals(0, admin.queryForObject("SELECT COUNT(*) FROM model_usage_reservation", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings={"RUNNING", "SUCCEEDED", "FAILED"})
    void legacyWorkflowFindsItsQueueJobAndSchedulesOneFencedFollowUp(String state) {
        String flow = UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        String key = UUID.randomUUID().toString();
        admin.update("INSERT INTO quick_creation VALUES(?,?,?,'WRITING',CURRENT_TIMESTAMP(6),?,TIMESTAMPADD(MINUTE,3,CURRENT_TIMESTAMP(6)))",
                flow, work, key, token);
        admin.update("INSERT INTO ai_capacity_job VALUES('LYRICS',?,?,?)", work, key, state);
        var signals = new ArrayList<Instant>();
        var repository = new JdbcQuickCreationRepository(db, tx, ignored -> {},
                (stage, id, occurrence, due) -> signals.add(due));
        Instant before = Instant.now();
        repository.release(flow, "stale-lease");
        assertTrue(signals.isEmpty());
        repository.release(flow, token);
        repository.release(flow, token);
        assertEquals(1, signals.size());
        Instant due = admin.queryForObject("SELECT next_attempt_at FROM quick_creation WHERE id=?",
                Timestamp.class, flow).toInstant();
        assertEquals(due, signals.get(0));
        if (state.equals("RUNNING")) assertTrue(due.isAfter(before.plusSeconds(25)));
        else assertTrue(due.isBefore(Instant.now().plusSeconds(2)));
        assertNull(admin.queryForObject("SELECT lease_token FROM quick_creation WHERE id=?", String.class, flow));
    }
}
