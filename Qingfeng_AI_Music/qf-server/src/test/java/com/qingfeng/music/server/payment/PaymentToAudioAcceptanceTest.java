package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditReferences;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.GenerationWorker;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:payment_to_audio;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.credits.enabled=true", "qingfeng.credits.music-cost=5", "qingfeng.generation.enabled=true" })
@ActiveProfiles("test")
@Import(PaymentToAudioAcceptanceTest.ProviderFixture.class)
class PaymentToAudioAcceptanceTest {
    @Autowired PaymentService payments;
    @Autowired CreditsLedger credits;
    @Autowired IdentityApi identities;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired GenerationApi generations;
    @Autowired ExecutionRepository executions;
    @Autowired MusicProvider provider;
    @Autowired MediaService media;
    @Autowired JdbcTemplate db;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProviderFixture {
        @Primary @Bean MusicProvider offlineMusicProvider() {
            var provider = mock(MusicProvider.class, CALLS_REAL_METHODS);
            when(provider.name()).thenReturn("payment-trace-fixture");
            when(provider.isConfigured()).thenReturn(true);
            return provider;
        }
    }

    @Test void replayedPaymentAndGenerationLeadToOneChargedTaskAndOneReadableAsset() throws Exception {
        String owner = identities.create().creatorId();
        String order = UUID.randomUUID().toString();
        String link = "fixture-" + order;
        var amount = new BigDecimal("5.00");
        db.update("""
                INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,provider_link_id,status,created_at)
                VALUES (?,?,?,?,'GBP',20,?,'PENDING',CURRENT_TIMESTAMP)
                """, order, owner, "offline-test", amount, link);
        var paid = new PaymentGateway.Snapshot(link, order, "PAID", false, "GBP", amount, "fixture-intent");
        payments.settle(order, link, paid);
        payments.settle(order, link, paid);
        assertEquals("PAID", db.queryForObject("SELECT status FROM payment_order WHERE id=?", String.class, order));
        assertPosting(owner, "CREDIT", "payment:" + order, 20);

        var work = works.create(owner, new WorkApi.Draft("朋友", "", "合成验收故事", "", "民谣", "验收歌曲"));
        var revision = lyrics.save(owner, work.id(), work.version(), "验收歌曲", "[副歌]一起向前");
        lyrics.confirm(owner, work.id(), revision.id());
        String request = UUID.randomUUID().toString();
        var task = generations.submit(owner, work.id(), revision.id(), request);
        assertEquals(task.id(), generations.submit(owner, work.id(), revision.id(), request).id());
        assertPosting(owner, "DEBIT", CreditReferences.of("MUSIC", work.id(), request), -5);
        assertEquals(15, credits.balance(owner));

        String providerId = "fixture-" + task.id();
        String source = "https://fixture.invalid/audio.wav";
        when(provider.submit(any(), eq(task.id()))).thenReturn(new MusicProvider.Submission(providerId));
        when(provider.query(providerId)).thenReturn(new MusicProvider.Result(providerId, GenerationStatus.SAVING, source));
        byte[] audio = HexFormat.of().parseHex("524946462800000057415645666d74201000000001000100401f0000803e000002001000646174610400000000000000");
        Instant eligible = task.createdAt().plusSeconds(15);
        assertTrue(worker(eligible, source, audio).runOnce());
        assertTrue(worker(eligible.plusSeconds(30), source, audio).runOnce());
        assertTrue(worker(eligible.plusSeconds(31), source, audio).runOnce());
        verify(provider, times(1)).submit(any(), eq(task.id()));
        var completed = generations.list(owner, work.id());
        assertEquals(1, completed.size());
        assertEquals(GenerationStatus.SUCCEEDED, completed.get(0).status());
        assertEquals(providerId, db.queryForObject("SELECT provider_task_id FROM generation_task WHERE id=? AND request_key=?",
                String.class, task.id(), request));
        var assets = media.list(owner, work.id());
        assertEquals(1, assets.size());
        var asset = assets.get(0);
        assertEquals(completed.get(0).assetId(), asset.id());
        assertEquals(task.id(), asset.generationTaskId());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(audio)), asset.sha256());
        try (var stream = media.open(owner, work.id(), asset.id()).source().open()) {
            assertArrayEquals(audio, stream.readAllBytes());
        }
    }

    private GenerationWorker worker(Instant now, String source, byte[] audio) {
        return new GenerationWorker(executions, provider, url -> {
            assertEquals(source, url);
            return new ByteArrayInputStream(audio);
        }, media, Clock.fixed(now, ZoneOffset.UTC), Duration.ofMinutes(2), 2);
    }

    private void assertPosting(String owner, String type, String reference, long amount) {
        var postings = db.queryForList("SELECT amount FROM credit_ledger WHERE owner_id=? AND entry_type=? AND reference_id=?",
                Long.class, owner, type, reference);
        assertEquals(java.util.List.of(amount), postings);
    }
}
