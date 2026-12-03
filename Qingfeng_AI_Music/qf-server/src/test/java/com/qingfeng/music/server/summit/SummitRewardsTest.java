package com.qingfeng.music.server.summit;

import com.qingfeng.music.common.exception.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class SummitRewardsTest {
    private JdbcTemplate db;
    private TransactionTemplate transactions;
    private SummitRewards rewards;
    private final EventClock clock = new EventClock();
    private record Song(String owner, String work, String task, String asset) {}

    @BeforeEach
    void database() {
        var source = source();
        initializeSchema(source);
        migrateInventory(source);
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE IF NOT EXISTS artist_profile(creator_id VARCHAR(36) PRIMARY KEY,public_id VARCHAR(36),stage_name VARCHAR(255),tagline VARCHAR(120))");
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        rewards = service(true);
    }

    protected javax.sql.DataSource source() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:rewards-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=30000");
        return source;
    }

    protected void initializeSchema(javax.sql.DataSource source) {
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__creator_and_work.sql"),
                new ClassPathResource("db/migration/V2__lyrics_media_and_sharing.sql"),
                new ClassPathResource("db/migration/V3__generation_snapshot.sql"),
                new ClassPathResource("db/migration/V4__durable_execution_and_recovery.sql"),
                new ClassPathResource("db/migration/V62__summit_check_in.sql"),
                new ClassPathResource("db/migration/V66__summit_panda_rewards.sql")).execute(source);
    }

    private SummitRewards service(boolean enabled) {
        return new SummitRewards(db, transactions, clock, enabled,
                "2026-12-09T00:00:00", "2026-12-10T00:00:00", "2026-12-11T00:00:00");
    }

    private static void migrateInventory(javax.sql.DataSource source) {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V74__summit_panda_inventory.sql")).execute(source);
    }

    private Song song(String owner, boolean summit, String status, String origin) {
        if (db.queryForObject("SELECT COUNT(*) FROM creator WHERE id=?", Integer.class, owner) == 0) {
            db.update("INSERT INTO creator(id,created_at) VALUES (?,?)", owner, Timestamp.from(clock.now));
            if (summit) db.update("INSERT INTO summit_participant VALUES (?,?)", owner, Timestamp.from(clock.now));
        }
        String work = UUID.randomUUID().toString(), revision = UUID.randomUUID().toString();
        String task = UUID.randomUUID().toString(), asset = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
                VALUES (?,?,'','纽约 AI 峰会','','','','A song',0,?,?)
                """, work, owner, Timestamp.from(clock.now), Timestamp.from(clock.now));
        db.update("INSERT INTO lyric_revision(id,work_id,work_version,title,lyrics,source,confirmed,created_at) VALUES (?,?,0,'A song','Test lyric','MANUAL',TRUE,?)",
                revision, work, Timestamp.from(clock.now));
        db.update("""
                INSERT INTO media_asset(id,work_id,storage_key,origin,content_type,byte_size,sha256,created_at,generation_task_id)
                VALUES (?,?,'isolated',?,'audio/mpeg',1,?,?,?)
                """, asset, work, origin, "a".repeat(64), Timestamp.from(clock.now), task);
        db.update("""
                INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,created_at,asset_id)
                VALUES (?,?,?,0,?,'A song','Test lyric','','fixture',?,?,?)
                """, task, work, revision, UUID.randomUUID().toString(), status, Timestamp.from(clock.now), asset);
        if (summit) db.update("INSERT INTO summit_work(work_id) VALUES (?)", work);
        return new Song(owner, work, task, asset);
    }

    @Test
    void awards110AndRejects111WithoutAllocatingForFailuresImportsOrOrdinaryWork() {
        var certificates = migrateCertificates();
        for (int index = 1; index <= 111; index++) {
            var song = song("creator-" + index, true, "SUCCEEDED", "GENERATED");
            assertTrue(complete(certificates, song));
            assertNotNull(certificates.status(song.owner(), song.work()));
            var state = rewards.status(song.owner(), song.work());
            assertEquals(index <= 110 ? "AWARDED" : "SOLD_OUT", state.state());
            if (index <= 110) {
                assertEquals("NYC-" + String.format("%03d", index), state.badgeNumber());
            } else {
                assertNull(state.badgeNumber());
                assertCode("SUMMIT_REWARD_MISSING", () -> rewards.issueCode(song.owner()));
            }
            assertFalse(complete(certificates, song));
        }
        var snapshot = rewards.overview();
        assertEquals(110, snapshot.capacity());
        assertEquals(110, snapshot.issued());
        assertEquals(0, snapshot.remaining());
        assertEquals(110, snapshot.pending());
        assertEquals(111, db.queryForObject("SELECT COUNT(*) FROM summit_reward", Integer.class));
        assertEquals(110, db.queryForObject("SELECT issued FROM summit_reward_campaign", Integer.class));
        var ordinary = song("ordinary", false, "SUCCEEDED", "GENERATED");
        rewards.musicCompleted(ordinary.task());
        assertEquals("HIDDEN", rewards.status(ordinary.owner(), ordinary.work()).state());
        var failed = song("failed", true, "FAILED", "GENERATED");
        var imported = song("imported", true, "SUCCEEDED", "IMPORTED");
        for (var entry : List.of(failed, imported)) {
            rewards.musicCompleted(entry.task());
            assertEquals("PENDING", rewards.status(entry.owner(), entry.work()).state());
        }
    }

    @Test
    void stockMigrationPreservesExistingClaimsAndEnforcesTheNewLimit() {
        var source = source();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V66__summit_panda_rewards.sql")).execute(source);
        var legacy = new JdbcTemplate(source);
        legacy.update("UPDATE summit_reward_campaign SET issued=1");
        legacy.update("""
                INSERT INTO summit_reward(id,creator_id,work_id,task_id,song_title,serial_no,awarded_at,
                                          claimed_at,claimed_by,claim_request)
                VALUES ('reward','owner','work','task','First song',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'staff','pickup')
                """);
        migrateInventory(source);
        assertEquals(110, legacy.queryForObject("SELECT voucher_capacity FROM summit_reward_campaign", Integer.class));
        assertEquals(1, legacy.queryForObject("SELECT issued FROM summit_reward_campaign", Integer.class));
        assertEquals("pickup", legacy.queryForObject("SELECT claim_request FROM summit_reward WHERE serial_no=1", String.class));
        var overStock = assertThrows(DataAccessException.class, () -> legacy.update("UPDATE summit_reward_campaign SET issued=111"));
        assertTrue(overStock.getMostSpecificCause().getMessage().toLowerCase(java.util.Locale.ROOT).contains("ck_summit_panda_inventory"));
        var overSerial = assertThrows(DataAccessException.class, () -> legacy.update("UPDATE summit_reward SET serial_no=111"));
        assertTrue(overSerial.getMostSpecificCause().getMessage().toLowerCase(java.util.Locale.ROOT).contains("ck_summit_panda_serial"));
    }

    @Test
    void concurrentCompletionsAndRepeatedSongsNeverExceed110() throws Exception {
        var tasks = new ArrayList<Callable<Void>>();
        for (int index = 0; index < 160; index++) {
            var song = song("parallel-" + index, true, "SUCCEEDED", "GENERATED");
            tasks.add(() -> { rewards.musicCompleted(song.task()); rewards.musicCompleted(song.task()); return null; });
        }
        var sameOwner = song("parallel-0", true, "SUCCEEDED", "GENERATED");
        for (int index = 0; index < 20; index++)
            tasks.add(() -> { rewards.musicCompleted(sameOwner.task()); return null; });
        parallel(tasks);
        assertEquals(110, rewards.overview().issued());
        assertEquals(160, db.queryForObject("SELECT COUNT(*) FROM summit_reward", Integer.class));
        assertEquals(110, db.queryForObject("SELECT COUNT(DISTINCT serial_no) FROM summit_reward", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM summit_reward WHERE creator_id='parallel-0'", Integer.class));
    }

    @Test
    void audioAndAwardRollbackTogetherAndRecoverWithoutDuplicateOrMissedPlace() {
        var song = song("rollback", true, "SAVING", "GENERATED");
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(tx -> {
            db.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?", song.task());
            rewards.musicCompleted(song.task());
            throw new IllegalStateException("connection result rejected");
        }));
        assertEquals(0, rewards.overview().issued());
        assertEquals("SAVING", db.queryForObject("SELECT status FROM generation_task WHERE id=?", String.class, song.task()));
        transactions.executeWithoutResult(tx -> {
            db.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?", song.task());
            rewards.musicCompleted(song.task());
        });
        var recovered = service(true);
        assertEquals("NYC-001", recovered.status(song.owner(), null).badgeNumber());
        recovered.musicCompleted(song.task());
        assertEquals(1, recovered.overview().issued());
    }

    @Test
    void rotatingExpiringCodesPreservesEntitlementAndOneTimeCelebration() {
        var song = song("code-owner", true, "SUCCEEDED", "GENERATED");
        rewards.musicCompleted(song.task());
        assertTrue(rewards.acknowledge(song.owner()));
        assertFalse(rewards.acknowledge(song.owner()));
        assertTrue(rewards.status(song.owner(), song.work()).acknowledged());
        assertEquals("HIDDEN", rewards.status("stranger", song.work()).state());
        assertCode("SUMMIT_REWARD_MISSING", () -> rewards.issueCode("stranger"));
        var first = rewards.issueCode(song.owner());
        var second = rewards.issueCode(song.owner());
        assertNotEquals(first.code(), second.code());
        assertCode("SUMMIT_CODE_INVALID", () -> rewards.inspect("staff", first.code()));
        clock.now = second.expiresAt();
        assertCode("SUMMIT_CODE_INVALID", () -> rewards.inspect("staff", second.code()));
        assertEquals("AWARDED", rewards.status(song.owner(), null).state());
        assertEquals(1, rewards.overview().issued());
        var fresh = rewards.issueCode(song.owner());
        assertEquals("NYC-001", rewards.inspect("staff", fresh.code()).badgeNumber());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM summit_reward_code", Integer.class));
    }

    @Test
    void simultaneousRedemptionHasOneWinnerAndRetryReturnsOnlyItsOwnReceipt() throws Exception {
        var song = song("pickup", true, "SUCCEEDED", "GENERATED");
        rewards.musicCompleted(song.task());
        var code = rewards.issueCode(song.owner());
        String id = rewards.status(song.owner(), null).id();
        var requests = new ArrayList<String>();
        var calls = new ArrayList<Callable<String>>();
        for (int index = 0; index < 16; index++) {
            String staff = "staff-" + index, request = UUID.randomUUID().toString();
            requests.add(request);
            calls.add(() -> {
                try { rewards.redeem(staff, id, code.code(), request); return staff; }
                catch (DomainException error) { assertEquals("SUMMIT_REWARD_CLAIMED", error.code()); return ""; }
            });
        }
        List<String> results = parallel(calls);
        var winners = results.stream().filter(result -> !result.isEmpty()).toList();
        assertEquals(1, winners.size());
        String winner = winners.get(0);
        String request = requests.get(Integer.parseInt(winner.substring(6)));
        clock.now = code.expiresAt().plusSeconds(10);
        assertEquals("CLAIMED", rewards.redeem(winner, id, code.code(), request).state());
        assertCode("SUMMIT_REWARD_CLAIMED", () -> rewards.redeem("other-staff", id, code.code(), request));
        assertEquals("CLAIMED", rewards.inspect("staff", code.code()).state());
        assertCode("SUMMIT_REWARD_CLAIMED", () -> rewards.issueCode(song.owner()));
        assertEquals(1, rewards.overview().claimed());
        assertEquals(0, rewards.overview().pending());
        assertEquals(109, rewards.overview().remaining());
    }

    @Test
    void independentWindowsDisabledFeatureAndPersistentStaffLimit() {
        var song = song("window", true, "SUCCEEDED", "GENERATED");
        service(false).musicCompleted(song.task());
        assertEquals("HIDDEN", service(false).status(song.owner(), null).state());
        clock.now = Instant.parse("2026-12-09T04:59:59Z");
        rewards.musicCompleted(song.task());
        assertEquals(0, rewards.overview().issued());
        clock.now = Instant.parse("2026-12-09T05:00:00Z");
        rewards.musicCompleted(song.task());
        for (int index = 0; index < 60; index++)
            assertCode("SUMMIT_CODE_INVALID", () -> rewards.inspect("limited", "wrong"));
        assertCode("SUMMIT_REWARD_RATE_LIMITED", () -> service(true).inspect("limited", "000000"));
        clock.now = clock.now.plusSeconds(60);
        assertCode("SUMMIT_CODE_INVALID", () -> rewards.inspect("limited", "wrong"));
        clock.now = Instant.parse("2026-12-10T05:00:00Z");
        var later = song("later", true, "SUCCEEDED", "GENERATED");
        rewards.musicCompleted(later.task());
        assertEquals("CLOSED", rewards.status(later.owner(), later.work()).state());
        assertNotNull(rewards.issueCode(song.owner()));
        clock.now = Instant.parse("2026-12-11T05:00:00Z");
        assertCode("SUMMIT_PICKUP_CLOSED", () -> rewards.issueCode(song.owner()));
        assertFalse(rewards.status(song.owner(), null).claimOpen());
        assertEquals("AWARDED", rewards.status(song.owner(), null).state());
    }

    private SummitCertificates migrateCertificates() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V73__summit_creator_certificates.sql"))
                .execute(db.getDataSource());
        return new SummitCertificates(db, transactions, clock, true);
    }

    private boolean complete(SummitCertificates certificates, Song song) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            boolean first = certificates.issueForFirstSong(song.task());
            if (first) rewards.musicCompleted(song.task());
            return first;
        }));
    }

    @Test
    void everyoneGetsCertificateIndependentOf110AndGiftDeadline() throws Exception {
        var certificates = migrateCertificates();
        var calls = new ArrayList<Callable<Boolean>>();
        for (int index = 0; index < 130; index++) {
            var song = song("certificate-" + index, true, "SUCCEEDED", "GENERATED");
            calls.add(() -> complete(certificates, song));
        }
        for (int index = 0; index < 16; index++) {
            var repeat = song("certificate-0", true, "SUCCEEDED", "GENERATED");
            calls.add(() -> complete(certificates, repeat));
        }
        assertEquals(130, parallel(calls).stream().filter(Boolean::booleanValue).count());
        assertEquals(130, db.queryForObject("SELECT COUNT(*) FROM summit_creator_certificate", Integer.class));
        assertEquals(110, rewards.overview().issued());

        clock.now = Instant.parse("2026-12-12T05:00:00Z");
        var late = song("late-certificate", true, "SUCCEEDED", "GENERATED");
        assertTrue(complete(certificates, late));
        assertNotNull(certificates.status(late.owner(), late.work()));
        assertEquals("CLOSED", rewards.status(late.owner(), late.work()).state());
        for (var invalid : List.of(song("ordinary", false, "SUCCEEDED", "GENERATED"),
                song("failed", true, "FAILED", "GENERATED"), song("imported", true, "SUCCEEDED", "IMPORTED"))) {
            assertFalse(complete(certificates, invalid));
            assertNull(certificates.status(invalid.owner(), null));
        }
        assertNull(certificates.status("stranger", late.work()));
    }

    @Test
    void certificateSurvivesRedemptionAndSnapshotsFirstSongWithAtomicRollback() {
        var certificates = migrateCertificates();
        var song = song("certificate-owner", true, "SUCCEEDED", "GENERATED");
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline) VALUES (?,?,?,'')",
                song.owner(), UUID.randomUUID().toString(), "Alex Morgan");
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(tx -> {
            complete(certificates, song);
            throw new IllegalStateException();
        }));
        assertNull(certificates.status(song.owner(), null));
        assertEquals(0, rewards.overview().issued());
        assertTrue(complete(certificates, song));
        var first = certificates.status(song.owner(), null);
        assertEquals("Alex Morgan", first.creatorName());
        assertTrue(certificates.acknowledge(song.owner()));
        assertFalse(certificates.acknowledge(song.owner()));
        var code = rewards.issueCode(song.owner());
        rewards.redeem("staff", rewards.status(song.owner(), null).id(), code.code(), UUID.randomUUID().toString());
        var second = song(song.owner(), true, "SUCCEEDED", "GENERATED");
        db.update("UPDATE generation_task SET title='Another song' WHERE id=?", second.task());
        db.update("UPDATE artist_profile SET stage_name='New name' WHERE creator_id=?", song.owner());
        assertFalse(complete(certificates, second));
        var afterEvent = new SummitCertificates(db, transactions, clock, false);
        assertFalse(afterEvent.issueForFirstSong(second.task()));
        var saved = afterEvent.status(song.owner(), null);
        assertEquals(first.id(), saved.id());
        assertEquals(first.songTitle(), saved.songTitle());
        assertEquals(first.creatorName(), saved.creatorName());
        assertTrue(saved.acknowledged());
        assertEquals("CLAIMED", rewards.status(song.owner(), null).state());
    }

    @Test
    void migrationRecoversFirstArchivedSongAndExistingRedeemedVoucherWithoutIssuingGifts() {
        var previous = song("returning", true, "SUCCEEDED", "GENERATED");
        db.update("UPDATE generation_task SET title='The first song' WHERE id=?", previous.task());
        clock.now = clock.now.plusSeconds(10);
        song(previous.owner(), true, "SUCCEEDED", "GENERATED");
        var ordinary = song("ordinary", false, "SUCCEEDED", "GENERATED");
        var claimed = song("already-claimed", true, "SUCCEEDED", "GENERATED");
        rewards.musicCompleted(claimed.task());
        var voucher = rewards.status(claimed.owner(), null);
        var code = rewards.issueCode(claimed.owner());
        rewards.redeem("staff", voucher.id(), code.code(), UUID.randomUUID().toString());
        db.update("DELETE FROM summit_work WHERE work_id=?", claimed.work());

        var certificates = migrateCertificates();
        var recovered = certificates.status(previous.owner(), null);
        assertEquals(previous.work(), recovered.workId());
        assertEquals("The first song", recovered.songTitle());
        assertTrue(recovered.creatorName().startsWith("NYC Creator "));
        assertEquals(claimed.work(), certificates.status(claimed.owner(), null).workId());
        assertNull(certificates.status(ordinary.owner(), null));
        assertFalse(complete(certificates, previous));
        assertEquals("CLAIMED", rewards.status(claimed.owner(), null).state());
        assertEquals(1, rewards.overview().issued());
    }

    private static <T> List<T> parallel(List<Callable<T>> tasks) throws Exception {
        var pool = Executors.newFixedThreadPool(16);
        try {
            var results = new ArrayList<T>();
            for (var future : pool.invokeAll(tasks)) results.add(future.get(30, TimeUnit.SECONDS));
            return results;
        } finally { pool.shutdownNow(); }
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable call) {
        assertEquals(code, assertThrows(DomainException.class, call).code());
    }

    private static final class EventClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-09T15:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
