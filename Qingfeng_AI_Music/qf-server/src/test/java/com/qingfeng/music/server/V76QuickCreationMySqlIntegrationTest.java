package com.qingfeng.music.server;

import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.junit.jupiter.api.Assertions.*;

/** Quick-creation inherited cases on a separate active V76 schema; no repeated Flyway DDL. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
class V76QuickCreationMySqlIntegrationTest extends QuickCreationMySqlIntegrationTest {
    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "quick");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ja", "ko", "es", "custom:Português brasileiro", "custom:巴西葡萄牙语"})
    @Override
    void selectedLanguageSurvivesQuickQueueAndLyricRegeneration(String language) {
        var flow = service.start(owner, work.id(), work.version(), java.util.UUID.randomUUID().toString(), language);
        assertTrue(service.runOnce());
        var result = service.get(owner, work.id(), flow.id());
        var base = lyrics.get(owner, work.id(), result.revisionId());
        assertEquals("QUEUED", result.status());
        assertEquals(language, writer.receivedLanguage);
        assertEquals(language, base.language());

        var offlineComposer = new com.qingfeng.music.lyrics.application.LyricsCompositionService(works, lyrics,
                new com.qingfeng.music.infrastructure.persistence.lyrics.MyBatisLyricsRepository(lyricsMapper),
                writer, requests, true);
        var regenerated = offlineComposer.composeCustom(owner, work.id(),
                works.get(owner, work.id()).version(), java.util.UUID.randomUUID().toString(),
                base.language(), "", base.id(), null, false);
        assertEquals(language, writer.receivedLanguage);
        assertEquals(language, lyrics.get(owner, work.id(), regenerated.id()).language());
    }
}
