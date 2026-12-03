package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.generation.application.AudioCandidates;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.GenerationService;
import com.qingfeng.music.generation.application.GenerationWorker;
import com.qingfeng.music.generation.application.port.AudioDownloader;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.infrastructure.persistence.credits.EnvironmentCreditsPricing;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcLyricFreeAllowance;
import com.qingfeng.music.infrastructure.persistence.generation.ExecutionMapper;
import com.qingfeng.music.infrastructure.persistence.generation.MyBatisExecutionRepository;
import com.qingfeng.music.infrastructure.persistence.generation.MyBatisTaskRepository;
import com.qingfeng.music.infrastructure.persistence.generation.TaskMapper;
import com.qingfeng.music.infrastructure.persistence.media.MediaMapper;
import com.qingfeng.music.infrastructure.persistence.media.MyBatisMediaRepository;
import com.qingfeng.music.infrastructure.persistence.usage.JdbcUsageBudget;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.server.summit.SummitCertificates;
import com.qingfeng.music.server.summit.SummitRewards;
import com.qingfeng.music.usage.UsageBudget;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Offline regression for durable audio followed by a rolled-back completion transaction. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:archive-completion-recovery;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "qingfeng.media.directory=./target/test-archive-completion-audio"
})
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GenerationArchiveCompletionRecoveryTest {
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired TaskMapper tasks;
    @Autowired ExecutionMapper executions;
    @Autowired AudioCandidates candidates;
    @Autowired MediaService media;
    @Autowired MediaFileStore files;
    @Autowired MediaMapper mediaMapper;
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager manager;

    @BeforeAll
    void summitSchema() {
        db.execute("CREATE TABLE IF NOT EXISTS summit_participant(creator_id VARCHAR(36) PRIMARY KEY,checked_in_at TIMESTAMP(6))");
        db.execute("CREATE TABLE IF NOT EXISTS summit_work(work_id VARCHAR(36) PRIMARY KEY,published_asset_id VARCHAR(36))");
        db.execute("CREATE TABLE IF NOT EXISTS artist_profile(creator_id VARCHAR(36) PRIMARY KEY,stage_name VARCHAR(255))");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V66__summit_panda_rewards.sql"),
                new ClassPathResource("db/migration/V74__summit_panda_inventory.sql"),
                new ClassPathResource("db/migration/V73__summit_creator_certificates.sql"))
                .execute(db.getDataSource());
    }

    @Test
    void exhaustedCompletionRecoversTheSameTwoAssetsWithoutAnotherChargeOrReward() throws Exception {
        var f = failedAfterBothTracks();
        var originalAssets = assetIds(f);
        assertEquals(2, originalAssets.size());
        assertEquals(0, count("SELECT COUNT(*) FROM summit_reward WHERE creator_id=?", f.owner));
        assertEquals(0, count("SELECT COUNT(*) FROM summit_creator_certificate WHERE creator_id=?", f.owner));

        f.failCompletion.set(false);
        f.api.retryArchive(f.owner, f.work, f.task);
        assertThrows(DomainException.class, () -> f.api.retryArchive(f.owner, f.work, f.task));
        try (var worker = worker(f)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertFalse(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }

        assertCompleted(f, originalAssets);
        assertThrows(DomainException.class, () -> f.api.retryArchive(f.owner, f.work, f.task));
        assertCompleted(f, originalAssets);
    }

    @Test
    void recoveryPreservesAnEarlierSongsCertificateAndAward() throws Exception {
        var f = failedAfterBothTracks(true);
        var originalAssets = assetIds(f);
        assertEarlierAwardUnchanged(f);

        f.failCompletion.set(false);
        f.api.retryArchive(f.owner, f.work, f.task);
        try (var worker = worker(f)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertFalse(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }

        assertCompleted(f, originalAssets);
        assertEarlierAwardUnchanged(f);
        assertThrows(DomainException.class, () -> f.api.retryArchive(f.owner, f.work, f.task));
        assertEarlierAwardUnchanged(f);
    }

    @Test
    void concurrentRecoveryAndWorkersCommitCompletionOnlyOnce() throws Exception {
        var f = failedAfterBothTracks();
        var originalAssets = assetIds(f);
        var pool = Executors.newFixedThreadPool(2);
        f.failCompletion.set(false);
        try {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> retry = () -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                try {
                    f.api.retryArchive(f.owner, f.work, f.task);
                    return true;
                } catch (DomainException conflict) {
                    assertEquals("ARCHIVE_RETRY_CONFLICT", conflict.code());
                    return false;
                }
            };
            var first = pool.submit(retry);
            var second = pool.submit(retry);
            start.countDown();
            assertNotEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));

            f.completionEntered = new CountDownLatch(1);
            f.finishCompletion = new CountDownLatch(1);
            try (var firstWorker = worker(f); var secondWorker = worker(f)) {
                var completing = pool.submit(() -> firstWorker.runOnce(ExecutionRepository.Phase.ARCHIVE));
                try {
                    assertTrue(f.completionEntered.await(10, TimeUnit.SECONDS));
                    assertFalse(secondWorker.runOnce(ExecutionRepository.Phase.ARCHIVE));
                } finally {
                    f.finishCompletion.countDown();
                }
                assertTrue(completing.get(15, TimeUnit.SECONDS));
            }
            assertCompleted(f, originalAssets);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void anotherOwnerCannotRecoverOrChargeTheOriginalTask() {
        var f = failedAfterBothTracks();
        var before = assetIds(f);
        String other = identity.create().creatorId();
        assertThrows(DomainException.class, () -> f.api.retryArchive(other, f.work, f.task));
        assertEquals(GenerationStatus.FAILED, status(f));
        assertEquals(before, assetIds(f));
        assertOriginalPurchase(f);
    }

    @Test
    void missingRegisteredAudioCannotBeDeclaredComplete() throws Exception {
        var f = failedAfterBothTracks();
        String primary = media.existingCandidate(f.task, "primary").orElseThrow();
        String key = db.queryForObject("SELECT storage_key FROM media_asset WHERE id=?", String.class, primary);
        files.discard(key);
        assertTrue(media.existingCandidate(f.task, "primary").isEmpty());
        f.failCompletion.set(false);
        f.api.retryArchive(f.owner, f.work, f.task);
        try (var worker = new GenerationWorker(f.repository, f.provider,
                url -> { throw new IOException("Original source unavailable in the offline fixture"); },
                media, f.clock, Duration.ofMinutes(2), 5).withCandidates(candidates)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }
        assertEquals(GenerationStatus.SAVING, status(f));
        assertNull(task(f).assetId());
        assertEquals(0, count("SELECT COUNT(*) FROM summit_reward WHERE creator_id=?", f.owner));
        assertOriginalPurchase(f);
    }

    private Fixture failedAfterBothTracks() {
        return failedAfterBothTracks(false);
    }

    private Fixture failedAfterBothTracks(boolean earlierAward) {
        var f = new Fixture();
        f.files = spy(files);
        f.media = new MediaService(works, new MyBatisMediaRepository(mediaMapper, manager), f.files, 1024L * 1024 * 1024);
        f.owner = identity.create().creatorId();
        var work = works.create(f.owner, new WorkApi.Draft("朋友", "毕业", "故事", "祝福", "民谣", "歌曲"));
        f.work = work.id();
        var revision = lyrics.save(f.owner, f.work, 0, "Offline archive recovery", "[Verse] Test lyrics");
        lyrics.confirm(f.owner, f.work, revision.id());
        db.update("INSERT INTO summit_participant VALUES (?,?)", f.owner, Timestamp.from(f.clock.instant()));
        db.update("INSERT INTO summit_work VALUES (?,NULL)", f.work);

        var tx = new TransactionTemplate(manager);
        f.ledger = new JdbcCreditsLedger(db, tx);
        f.ledger.credit(f.owner, 10, "archive-recovery-seed:" + f.owner);
        var limits = Map.of(UsageBudget.Kind.MUSIC, new JdbcUsageBudget.Limits(100, 1000, 10, 100));
        var pricing = new EnvironmentCreditsPricing(new MockEnvironment().withProperty("qingfeng.credits.music-cost", "5"));
        var budget = new JdbcUsageBudget(db, tx, limits, f.clock, ZoneOffset.UTC).withCredits(f.ledger, null, pricing);
        var env = new MockEnvironment().withProperty("qingfeng.summit.new-york.rewards.enabled", "true")
                .withProperty("qingfeng.summit.new-york.rewards.opens-at", newYork(f.clock.instant().minus(Duration.ofDays(1))))
                .withProperty("qingfeng.summit.new-york.rewards.closes-at", newYork(f.clock.instant().plus(Duration.ofDays(1))))
                .withProperty("qingfeng.summit.new-york.rewards.claim-closes-at", newYork(f.clock.instant().plus(Duration.ofDays(2))));
        var certificates = new SummitCertificates(db, manager, env);
        var rewards = new SummitRewards(db, manager, env);
        f.repository = new MyBatisExecutionRepository(executions).withCredits(db, tx, f.ledger)
                .withLyricFreeAllowance(new JdbcLyricFreeAllowance(db, f.clock, ZoneOffset.UTC))
                .withCompletedMusic(id -> {
                    f.completions.incrementAndGet();
                    awaitCompletion(f);
                    if (certificates.issueForFirstSong(id)) rewards.musicCompleted(id);
                    if (f.failCompletion.get()) throw new BadSqlGrammarException("Offline completion failure",
                            "completion fixture", new SQLException("Synthetic permission denial", "42000", 1142));
                });
        f.api = new GenerationService(works, lyrics, f.provider, new MyBatisTaskRepository(tasks),
                f.repository, true, budget).withArchive(f.media);
        f.task = tx.execute(ignored -> f.api.submit(f.owner, f.work, revision.id(), UUID.randomUUID().toString())).id();
        if (earlierAward) seedEarlierAward(f);
        f.initialIssued = count("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026'");
        f.clock.now = task(f).createdAt().plusSeconds(6);
        try (var worker = worker(f)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
            f.clock.advance(11);
            assertTrue(worker.runOnce(ExecutionRepository.Phase.QUERY));
            assertEquals(GenerationStatus.SAVING, status(f));
            for (int attempt = 0; attempt < 5; attempt++) {
                assertTrue(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
                f.clock.advance(301);
            }
        }
        assertEquals(GenerationStatus.FAILED, status(f));
        assertEquals("AUDIO_ARCHIVE_FAILED", task(f).errorCode());
        assertNull(task(f).assetId());
        assertEquals(2, assetIds(f).size());
        assertEquals(5, f.completions.get());
        assertEquals(f.initialIssued, count("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026'"));
        assertEquals(0, count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='LYRIC_GRANT' AND work_id=? AND request_key=?", f.work, f.task));
        assertOriginalPurchase(f);
        clearInvocations(f.files);
        return f;
    }

    private GenerationWorker worker(Fixture f) {
        AudioDownloader downloader = url -> {
            f.downloads.incrementAndGet();
            return new ByteArrayInputStream(wav(url.endsWith("alternate.wav") ? 2 : 1));
        };
        return new GenerationWorker(f.repository, f.provider, downloader, f.media, f.clock, Duration.ofMinutes(2), 5)
                .withCandidates(candidates);
    }

    private void assertCompleted(Fixture f, List<String> originalAssets) throws IOException {
        assertEquals(GenerationStatus.SUCCEEDED, status(f));
        assertEquals(originalAssets, assetIds(f));
        assertEquals(media.existingCandidate(f.task, "primary").orElseThrow(), task(f).assetId());
        for (var row : candidates.get(f.task)) {
            String asset = media.existingCandidate(f.task, row.key()).orElseThrow();
            try (var input = media.open(f.owner, f.work, asset).source().open()) {
                byte[] actual = input.readAllBytes();
                assertArrayEquals(wav(row.key().equals("primary") ? 1 : 2), actual);
                try (var decoded = javax.sound.sampled.AudioSystem.getAudioInputStream(new ByteArrayInputStream(actual))) {
                    assertEquals(8000, decoded.getFormat().getSampleRate());
                    assertEquals(1, decoded.getFormat().getChannels());
                    assertEquals(4, decoded.readAllBytes().length);
                } catch (javax.sound.sampled.UnsupportedAudioFileException error) {
                    throw new AssertionError("The recovered recording must decode", error);
                }
            }
        }
        assertEquals(1, count("SELECT COUNT(*) FROM summit_creator_certificate WHERE creator_id=?", f.owner));
        assertEquals(f.earlierAward == null ? 1 : 0,
                count("SELECT COUNT(*) FROM summit_reward WHERE creator_id=? AND task_id=?", f.owner, f.task));
        assertEquals(1, count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='LYRIC_GRANT' AND work_id=? AND request_key=?", f.work, f.task));
        assertEquals(6, f.completions.get());
        assertEquals(f.initialIssued + (f.earlierAward == null ? 1 : 0),
                count("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026'"));
        verify(f.files, never()).save(any(java.io.InputStream.class));
        verify(f.files, never()).save(any(java.io.InputStream.class), any());
        verify(f.files, never()).stageRepair(anyString(), any(java.io.InputStream.class));
        verify(f.files, never()).restore(anyString(), any(MediaFileStore.Saved.class));
        verify(f.files, never()).discard(anyString());
        assertOriginalPurchase(f);
    }

    /** Existing awards are historical fixture rows; the recovered task still charges via the real ledger. */
    private void seedEarlierAward(Fixture f) {
        var previousWork = works.create(f.owner, new WorkApi.Draft("朋友", "毕业", "故事", "祝福", "民谣", "歌曲"));
        String previousTask = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO summit_creator_certificate(id,creator_id,work_id,song_title,creator_name,issued_at)
                VALUES(?,?,?,'Previous song','Offline creator',?)
                """, UUID.randomUUID().toString(), f.owner, previousWork.id(), Timestamp.from(f.clock.instant()));
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(ignored -> {
            int issued = count("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026' FOR UPDATE");
            db.update("UPDATE summit_reward_campaign SET issued=issued+1 WHERE id='new-york-2026'");
            db.update("""
                    INSERT INTO summit_reward(id,creator_id,work_id,task_id,song_title,serial_no,awarded_at)
                    VALUES(?,?,?,?,'Previous song',?,?)
                    """, UUID.randomUUID().toString(), f.owner, previousWork.id(), previousTask,
                    issued + 1, Timestamp.from(f.clock.instant()));
        });
        f.earlierAward = earlierAward(f);
    }

    private Map<String, Object> earlierAward(Fixture f) {
        return db.queryForMap("""
                SELECT c.id certificate_id,c.work_id certificate_work,r.id reward_id,r.work_id reward_work,
                       r.task_id reward_task,r.serial_no,s.issued
                FROM summit_creator_certificate c JOIN summit_reward r ON r.creator_id=c.creator_id
                JOIN summit_reward_campaign s ON s.id='new-york-2026' WHERE c.creator_id=?
                """, f.owner);
    }

    private void assertEarlierAwardUnchanged(Fixture f) {
        assertEquals(f.earlierAward, earlierAward(f));
        assertNotEquals(f.work, f.earlierAward.get("certificate_work"));
        assertNotEquals(f.task, f.earlierAward.get("reward_task"));
    }

    private void assertOriginalPurchase(Fixture f) {
        assertEquals(1, f.provider.submissions.get());
        assertEquals(1, f.provider.queries.get());
        assertEquals(2, f.downloads.get());
        assertEquals(5L, f.ledger.balance(f.owner));
        assertEquals(1, count("SELECT COUNT(*) FROM credit_ledger WHERE owner_id=? AND entry_type='DEBIT'", f.owner));
        assertEquals(-5L, db.queryForObject("SELECT SUM(amount) FROM credit_ledger WHERE owner_id=? AND entry_type='DEBIT'", Long.class, f.owner));
        assertEquals(0, count("SELECT COUNT(*) FROM credit_ledger WHERE owner_id=? AND entry_type='REFUND'", f.owner));
        assertEquals(1, count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='MUSIC' AND work_id=?", f.work));
    }

    private List<String> assetIds(Fixture f) {
        return db.queryForList("SELECT id FROM media_asset WHERE generation_task_id=? ORDER BY id", String.class, f.task);
    }

    private GenerationApi.Task task(Fixture f) { return f.api.list(f.owner, f.work).get(0); }
    private GenerationStatus status(Fixture f) { return task(f).status(); }
    private int count(String sql, Object... args) { return db.queryForObject(sql, Integer.class, args); }
    private static String newYork(Instant time) { return LocalDateTime.ofInstant(time, ZoneId.of("America/New_York")).toString(); }

    private static void awaitCompletion(Fixture f) {
        if (f.completionEntered == null) return;
        f.completionEntered.countDown();
        try {
            if (!f.finishCompletion.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Completion fixture timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static byte[] wav(int sample) {
        return ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(40)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(4).putInt(sample).array();
    }

    private static final class Time extends Clock {
        private volatile Instant now = Instant.now().plusSeconds(10);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        private void advance(long seconds) { now = now.plusSeconds(seconds); }
    }

    private static final class Provider implements MusicProvider {
        private final String name = "archive-recovery-" + UUID.randomUUID();
        private final AtomicInteger submissions = new AtomicInteger();
        private final AtomicInteger queries = new AtomicInteger();
        @Override public String name() { return name; }
        @Override public boolean isConfigured() { return true; }
        @Override public Submission submit(Request request, String key) {
            submissions.incrementAndGet();
            return new Submission("offline-task-" + key);
        }
        @Override public Result query(String id) {
            queries.incrementAndGet();
            var tracks = List.of(new AudioInfo("primary-recording", 1, "https://audio.test/primary.wav"),
                    new AudioInfo("alternate-recording", 1, "https://audio.test/alternate.wav"));
            return new Result(id, GenerationStatus.SAVING, tracks.get(0).audioUrl(), null, tracks);
        }
    }

    private static final class Fixture {
        private String owner;
        private String work;
        private String task;
        private final Time clock = new Time();
        private final Provider provider = new Provider();
        private final AtomicBoolean failCompletion = new AtomicBoolean(true);
        private final AtomicInteger downloads = new AtomicInteger();
        private final AtomicInteger completions = new AtomicInteger();
        private CountDownLatch completionEntered;
        private CountDownLatch finishCompletion;
        private JdbcCreditsLedger ledger;
        private MediaFileStore files;
        private MediaService media;
        private Map<String, Object> earlierAward;
        private int initialIssued;
        private MyBatisExecutionRepository repository;
        private GenerationApi api;
    }
}
