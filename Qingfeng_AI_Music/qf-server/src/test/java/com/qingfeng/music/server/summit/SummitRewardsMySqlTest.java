package com.qingfeng.music.server.summit;

import java.util.UUID;
import java.util.List;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitRewardsMySqlTest extends SummitRewardsTest {
    private DriverManagerDataSource fixture;

    @Test
    void restrictedWorkerSeesAwardCommittedAfterItsSnapshot() {
        var prepared = song("restricted-award-creator", true, "SUCCEEDED", "GENERATED");
        var admin = new JdbcTemplate(fixture);
        String schema = admin.queryForObject("SELECT DATABASE()", String.class);
        String user = "reward_" + UUID.randomUUID().toString().substring(0, 8);
        String password = UUID.randomUUID().toString();
        String account = "'" + user + "'@'127.0.0.1'";
        admin.execute("CREATE USER " + account + " IDENTIFIED BY '" + password + "'");
        try {
            for (String table : List.of("generation_task", "music_work", "summit_work", "summit_participant", "media_asset")) {
                admin.execute("GRANT SELECT ON " + schema + "." + table + " TO " + account);
            }
            admin.execute("GRANT SELECT, UPDATE (issued) ON " + schema + ".summit_reward_campaign TO " + account);
            admin.execute("GRANT SELECT, INSERT ON " + schema + ".summit_reward TO " + account);
            var writer = new DriverManagerDataSource(fixture.getUrl(), user, password);
            var db = new JdbcTemplate(writer);
            var manager = new DataSourceTransactionManager(writer);
            var outer = new TransactionTemplate(manager);
            outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var newer = new TransactionTemplate(manager);
            newer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            var clock = Clock.fixed(Instant.parse("2026-12-09T17:00:00Z"), ZoneOffset.UTC);
            var awards = new SummitRewards(db, outer, clock, true,
                    "2026-12-09T00:00:00", "2026-12-10T00:00:00", "2026-12-11T00:00:00");
            var denied = assertThrows(DataAccessException.class, () ->
                    db.queryForList("SELECT id FROM summit_reward WHERE creator_id=? FOR UPDATE", prepared.owner()));
            assertEquals(1142, ((SQLException) denied.getMostSpecificCause()).getErrorCode());
            outer.executeWithoutResult(tx -> {
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM summit_reward", Integer.class));
                newer.executeWithoutResult(other -> awards.musicCompleted(prepared.task()));
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM summit_reward", Integer.class));
                awards.musicCompleted(prepared.task());
            });
            assertEquals(1, admin.queryForObject("SELECT COUNT(*) FROM summit_reward", Integer.class));
            assertEquals(1, admin.queryForObject("SELECT issued FROM summit_reward_campaign", Integer.class));
        } finally {
            admin.execute("DROP USER " + account);
        }
    }

    @Override
    protected DataSource source() {
        String expected = System.getProperty("qf.summit.rewards.mysql-uuid", "");
        if (expected.isBlank()) throw new IllegalStateException("An isolated MySQL UUID is required");
        int port = Integer.getInteger("qf.summit.rewards.mysql-port", 57266);
        if (port < 49152 || port > 65535) throw new IllegalArgumentException("Expected an isolated high port");
        String address = "jdbc:mysql://127.0.0.1:" + port + "/";
        String options = "?allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        String password = System.getenv().getOrDefault("QF_ISOLATED_REWARDS_MYSQL_PASSWORD", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(address + options, "root", password));
        if (!expected.equals(admin.queryForObject("SELECT @@server_uuid", String.class)))
            throw new IllegalStateException("MySQL does not match the isolated acceptance instance");
        String schema = "summit_rewards_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        fixture = new DriverManagerDataSource(address + schema + options, "root", password);
        return fixture;
    }

    @Override
    protected void initializeSchema(DataSource source) {
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("44").load().migrate();
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V62__summit_check_in.sql"),
                new ClassPathResource("db/migration/V66__summit_panda_rewards.sql"),
                new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V7__employee_rbac.sql"),
                new ClassPathResource("db/operations/V8__employee_passwords.sql"),
                new ClassPathResource("db/operations/V9__summit_reward_permission.sql")).execute(source);
    }
}
