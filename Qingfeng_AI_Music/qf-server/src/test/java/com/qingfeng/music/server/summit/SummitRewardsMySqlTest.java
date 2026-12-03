package com.qingfeng.music.server.summit;

import com.qingfeng.music.server.artist.ArtistProfileService;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitRewardsMySqlTest extends SummitRewardsTest {
    @Test
    void publicBadgeResolvesPublishedArtistsAcrossDifferentCreatorIdCollations() {
        var certificates = migrateCertificates();
        db.execute("ALTER TABLE summit_creator_certificate MODIFY creator_id VARCHAR(36) COLLATE utf8mb4_unicode_ci NOT NULL");
        var song = song(UUID.randomUUID().toString(), true, "SUCCEEDED", "GENERATED");
        String artist = UUID.randomUUID().toString();
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES (?,?,?,'',TRUE)",
                song.owner(), artist, "Original name");
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null);
        var publicPage = new SummitCertificatePublicController(certificates, profiles);

        assertNull(publicPage.certificate(artist).getBody().certificate());
        assertTrue(certificates.issueForFirstSong(song.task()));
        db.update("UPDATE artist_profile SET stage_name=? WHERE creator_id=?", "Public name", song.owner());
        assertEquals("Public name", publicPage.certificate(artist).getBody().certificate().creatorName());
    }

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

    @Test
    void restrictedWorkerSeesAwardCommittedAfterItsSnapshot() {
        var prepared = song("restricted-award-creator", true, "SUCCEEDED", "GENERATED");
        var admin = db;
        var fixture = (DriverManagerDataSource) db.getDataSource();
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

    static String isolatedMysqlAddress() {
        int port = Integer.getInteger("qf.summit.rewards.mysql-port", 57266);
        if (port != 57266 && port != 57346) throw new IllegalStateException("An isolated fixture port is required");
        return "jdbc:mysql://127.0.0.1:" + port + "/";
    }

    @Override
    protected DataSource source() {
        String expected = System.getProperty("qf.summit.rewards.mysql-uuid", "");
        if (expected.isBlank()) throw new IllegalStateException("An isolated MySQL UUID is required");
        String address = isolatedMysqlAddress();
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
