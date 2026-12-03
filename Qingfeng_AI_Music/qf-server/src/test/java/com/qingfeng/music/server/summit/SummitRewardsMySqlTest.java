package com.qingfeng.music.server.summit;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitRewardsMySqlTest extends SummitRewardsTest {
    @Test
    void workerFinishesAudioAndIssuesFirstSongRewardsWithoutUpdatePrivilegeOnGiftRows() {
        var adminCertificates = migrateCertificates();
        var song = song("worker-retry", true, "SAVING", "GENERATED");
        var rootSource = (DriverManagerDataSource) db.getDataSource();
        var schema = db.queryForObject("SELECT DATABASE()", String.class);
        var user = "sr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        var grantee = " TO '" + user + "'@'127.0.0.1'";
        db.execute("CREATE USER '" + user + "'@'127.0.0.1' IDENTIFIED BY 'isolated-only'");
        for (var table : new String[]{"artist_profile", "generation_task", "media_asset", "music_work",
                "summit_participant", "summit_work", "summit_reward", "summit_reward_campaign"})
            db.execute("GRANT SELECT ON " + schema + "." + table + grantee);
        db.execute("GRANT UPDATE (status) ON " + schema + ".generation_task" + grantee);
        db.execute("GRANT UPDATE (issued) ON " + schema + ".summit_reward_campaign" + grantee);
        db.execute("GRANT INSERT (id,creator_id,work_id,task_id,song_title,serial_no,awarded_at) ON "
                + schema + ".summit_reward" + grantee);
        db.execute("GRANT SELECT (creator_id,id), UPDATE (creator_id),"
                + " INSERT (id,creator_id,work_id,song_title,creator_name,issued_at) ON "
                + schema + ".summit_creator_certificate" + grantee);

        var workerSource = new DriverManagerDataSource(rootSource.getUrl(), user, "isolated-only");
        var worker = new JdbcTemplate(workerSource);
        var workerTx = new TransactionTemplate(new DataSourceTransactionManager(workerSource));
        var now = Clock.fixed(Instant.parse("2026-12-09T16:00:00Z"), ZoneOffset.UTC);
        var certificates = new SummitCertificates(worker, workerTx, now, true);
        var rewards = new SummitRewards(worker, workerTx, now, true,
                "2026-12-09T00:00:00", "2026-12-10T00:00:00", "2026-12-11T00:00:00");

        var denied = assertThrows(DataAccessException.class, () -> worker.queryForList(
                "SELECT id FROM summit_reward WHERE creator_id=? FOR UPDATE", song.owner()));
        assertEquals(1142, ((SQLException) denied.getMostSpecificCause()).getErrorCode());

        workerTx.executeWithoutResult(tx -> {
            assertEquals(1, worker.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?", song.task()));
            assertTrue(certificates.issueForFirstSong(song.task()));
            rewards.musicCompleted(song.task());
        });
        rewards.musicCompleted(song.task());
        assertEquals("SUCCEEDED", db.queryForObject("SELECT status FROM generation_task WHERE id=?", String.class, song.task()));
        assertEquals(song.work(), adminCertificates.status(song.owner(), song.work()).workId());
        assertEquals("NYC-001", rewards.status(song.owner(), song.work()).badgeNumber());
        assertEquals(1, rewards.overview().issued());
    }

    @Override
    protected DataSource source() {
        String expected = System.getProperty("qf.summit.rewards.mysql-uuid", "");
        if (expected.isBlank()) throw new IllegalStateException("An isolated MySQL UUID is required");
        String address = "jdbc:mysql://127.0.0.1:57266/";
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var admin = new JdbcTemplate(new DriverManagerDataSource(address + options, "root", ""));
        if (!expected.equals(admin.queryForObject("SELECT @@server_uuid", String.class)))
            throw new IllegalStateException("MySQL does not match the isolated acceptance instance");
        String schema = "summit_rewards_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        return new DriverManagerDataSource(address + schema + options, "root", "");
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
