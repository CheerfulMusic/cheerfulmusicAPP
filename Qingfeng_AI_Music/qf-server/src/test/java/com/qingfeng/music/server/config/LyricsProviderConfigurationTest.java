package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.infrastructure.provider.QwenLyricsWriter;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.lyrics.application.FallbackLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.server.web.publicapi.SystemInfoController;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class LyricsProviderConfigurationTest {
    @Test void photoCapabilityRequiresTheInternationalKeyAndNeverBorrowsDomesticCredentials() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.photo.enabled", "true")
            .withProperty("qingfeng.providers.ark.api-key", "offline-domestic-key")
            .withProperty("qingfeng.lyrics.photo.qwen-api-key", "offline-qwen-key")
            .withProperty("qingfeng.lyrics.photo.gemini-primary-enabled", "true")
            .withProperty("OPENAI_API_KEY", "offline-openai-key");
        assertFalse(LyricsCompositionConfiguration.photoLyricsConfigured(env));
        assertThrows(IllegalArgumentException.class, () -> new LyricsCompositionConfiguration().photoLyricsWriter(env));
        env.setProperty("BYTEPLUS_API_KEY", "offline-international-key");
        assertTrue(LyricsCompositionConfiguration.photoLyricsConfigured(env));
        env.setProperty("qingfeng.lyrics.photo.enabled", "false");
        assertFalse(LyricsCompositionConfiguration.photoLyricsConfigured(env));
    }

    @Test void photoMiniIsIndependentOfTheTextProModelAndLegacyPhotoFlags() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.photo.enabled", "true")
            .withProperty("qingfeng.providers.byteplus.api-key", "offline-international-key")
            .withProperty("qingfeng.providers.byteplus.model", "seed-2-0-pro-260328")
            .withProperty("qingfeng.providers.ark.api-key", "offline-domestic-key")
            .withProperty("qingfeng.lyrics.photo.doubao-model", "domestic-model")
            .withProperty("qingfeng.lyrics.photo.gemini-primary-enabled", "true")
            .withProperty("qingfeng.lyrics.photo.qwen-api-key", "");
        var writer = new LyricsCompositionConfiguration().photoLyricsWriter(env);
        assertInstanceOf(com.qingfeng.music.infrastructure.provider.ChatPhotoLyricsWriter.class, writer);
        assertEquals("BYTEPLUS", org.springframework.test.util.ReflectionTestUtils.getField(writer, "source"));
        assertEquals("seed-2-0-mini-260428", org.springframework.test.util.ReflectionTestUtils.getField(writer, "model"));
        assertEquals(java.net.URI.create("https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions"),
            org.springframework.test.util.ReflectionTestUtils.getField(writer, "endpoint"));
        assertEquals("offline-international-key", org.springframework.test.util.ReflectionTestUtils.getField(writer, "key"));
    }
    private final LyricsCompositionConfiguration config = new LyricsCompositionConfiguration();
    private LyricsWriter customWriter(MockEnvironment env) {
        return config.customLyricsWriter(env, config.lyricsWriter(env));
    }

    @Test void explicitOpenAiUsesItsOwnKeyAndInspirationKeepsItsQwenConfiguration() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "OpenAI")
            .withProperty("qingfeng.providers.openai.api-key", "offline-openai-key")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key")
            .withProperty("qingfeng.providers.qwen.model", "offline-qwen-model");
        assertTrue(assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env)).isConfigured());
        assertTrue(config.inspirationRewriter(env).isConfigured());
        assertEquals("offline-qwen-model", RewriteProviderSettings.settings(env).model());
    }

    @Test void enablesGeminiIndependentlyForEachCreationEntry() {
        var env = new MockEnvironment()
            .withProperty("qingfeng.ai.capacity.enabled", "true")
            .withProperty("qingfeng.ai.capacity.text.gemini.rpm", "5")
            .withProperty("qingfeng.ai.capacity.text.gemini.tpm", "50000")
            .withProperty("qingfeng.ai.capacity.text.gemini.daily-requests", "30")
            .withProperty("GEMINI_API_KEY", "offline-gemini-key")
            .withProperty("qingfeng.lyrics.photo.qwen-api-key", "")
            .withProperty("qingfeng.lyrics.photo.enabled", "true");
        var standard = config.lyricsWriter(env);
        assertSame(standard, config.quickLyricsWriter(env, standard));
        assertEquals("OPENAI", customWriter(env).source());
        assertFalse(LyricsCompositionConfiguration.photoLyricsConfigured(env));

        env.setProperty("qingfeng.lyrics.quick.gemini-primary-enabled", "true");
        assertEquals("GEMINI", config.quickLyricsWriter(env, standard).source());
        assertEquals("OPENAI", customWriter(env).source());
        assertEquals("OPENAI", config.lyricsWriter(env).source());

        env.setProperty("qingfeng.lyrics.custom.gemini-primary-enabled", "true");
        assertEquals("GEMINI", customWriter(env).source());
        assertFalse(LyricsCompositionConfiguration.photoLyricsConfigured(env));

        env.setProperty("qingfeng.lyrics.photo.gemini-primary-enabled", "true");
        assertFalse(LyricsCompositionConfiguration.photoLyricsConfigured(env));
        env.setProperty("BYTEPLUS_API_KEY", "offline-byteplus-key");
        assertTrue(LyricsCompositionConfiguration.photoLyricsConfigured(env));
        assertNotNull(config.photoLyricsWriter(env));

        env.setProperty("qingfeng.lyrics.quick.gemini-primary-enabled", "false");
        assertSame(standard, config.quickLyricsWriter(env, standard));
        assertEquals("GEMINI", customWriter(env).source());
    }

    @Test void localGeminiRequiresLoopbackAndDisabledSharedWorkers() {
        var env = new MockEnvironment()
            .withProperty("qingfeng.lyrics.local-execution-enabled", "true")
            .withProperty("qingfeng.lyrics.quick.gemini-primary-enabled", "true")
            .withProperty("qingfeng.ai.capacity.text.gemini.rpm", "5")
            .withProperty("qingfeng.ai.capacity.text.gemini.tpm", "50000")
            .withProperty("qingfeng.ai.capacity.text.gemini.daily-requests", "30")
            .withProperty("qingfeng.providers.gemini.api-key", "offline-gemini-key");
        var standard = config.lyricsWriter(env);
        assertThrows(IllegalArgumentException.class, () -> config.quickLyricsWriter(env, standard));

        env.setProperty("server.address", "127.0.0.1");
        assertThrows(IllegalArgumentException.class, () -> config.quickLyricsWriter(env, standard));
        env.setProperty("qingfeng.quick.scheduler-enabled", "false");
        assertEquals("GEMINI", config.quickLyricsWriter(env, standard).source());

        env.setProperty("qingfeng.ai.capacity.enabled", "true");
        assertThrows(IllegalArgumentException.class, () -> config.quickLyricsWriter(env, standard));
        env.setProperty("qingfeng.ai.capacity.enabled", "false");
        env.setProperty("qingfeng.agent.legacy-pending.enabled", "true");
        assertThrows(IllegalArgumentException.class, () -> config.quickLyricsWriter(env, standard));
    }

    @Test void reportsPartialRewriteCapabilityFromTheQwenConfiguration() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.enabled", "true")
            .withProperty("qingfeng.lyrics.qwen-fallback-enabled", "false")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key");
        env.setActiveProfiles("test");
        var system = new SystemInfoController(org.mockito.Mockito.mock(MusicProvider.class), env,
            config.lyricsWriter(env), customWriter(env), config.lyricsWriter(env));
        assertFalse(system.info().capabilities().lyricsGeneration());
        assertTrue(system.info().capabilities().customLyricsGeneration());
        assertTrue(system.info().capabilities().lyricSelectionRewrite());
        env.setProperty("qingfeng.lyrics.enabled", "false");
        assertFalse(system.info().capabilities().lyricSelectionRewrite());
    }

    @Test void openAiEnvironmentKeyDoesNotBorrowQwenCredentials() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "openai").withProperty("OPENAI_API_KEY", "offline-key");
        assertTrue(config.lyricsWriter(env).isConfigured());
        env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "openai")
            .withProperty("qingfeng.lyrics.qwen-fallback-enabled", "false")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-key");
        assertInstanceOf(OpenAiLyricsWriter.class, config.lyricsWriter(env));
        assertFalse(config.lyricsWriter(env).isConfigured());
    }
    @Test void defaultUsesOpenAiAndExplicitQwenRoute() {
        assertEquals("OPENAI", config.lyricsWriter(new MockEnvironment()).source());
        assertTrue(config.lyricsWriter(new MockEnvironment().withProperty("qingfeng.lyrics.provider", "qwen")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-key")).isConfigured());
    }

    @Test void seedLyricsUseSol61ForNewWorkAndRetainSol62ForRecovery() {
        var env=new MockEnvironment().withProperty("qingfeng.lyrics.seed-fallback-enabled","true")
            .withProperty("qingfeng.providers.openai.model","gpt-6.2-sol")
            .withProperty("OPENAI_API_KEY","offline-openai")
            .withProperty("BYTEPLUS_API_KEY","offline-byteplus");
        var staged=config.summitLyrics(org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class),
            org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class),env,
            org.mockito.Mockito.mock(com.qingfeng.music.server.ai.AiTextQuota.class));
        var primary=(com.qingfeng.music.server.ai.SummitLyrics.Route)
            org.springframework.test.util.ReflectionTestUtils.getField(staged,"primary");
        assertEquals("gpt-6.1-sol",primary.model());
        var draining=(java.util.List<?>)org.springframework.test.util.ReflectionTestUtils.getField(staged,"drainingRoutes");
        assertEquals(1,draining.size());
        assertEquals("gpt-6.2-sol",((com.qingfeng.music.server.ai.SummitLyrics.Route)draining.get(0)).model());
    }
    @Test void seedFallbackUsesItsOwnCredentialsAndOneRouteForFullTextEntries() {
        var env = new MockEnvironment()
            .withProperty("qingfeng.lyrics.seed-fallback-enabled", "true")
            .withProperty("qingfeng.lyrics.quick.gemini-primary-enabled", "true")
            .withProperty("qingfeng.lyrics.custom.gemini-primary-enabled", "true")
            .withProperty("OPENAI_API_KEY", "offline-openai")
            .withProperty("ARK_API_KEY", "offline-domestic-ark");
        assertThrows(IllegalArgumentException.class, () -> config.lyricsWriter(env));

        env.setProperty("BYTEPLUS_API_KEY", "offline-byteplus");
        var route = assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env));
        assertEquals("OPENAI", route.source());
        assertSame(route, config.quickLyricsWriter(env, route));
        assertSame(route, config.customLyricsWriter(env, route));

        env.setProperty("qingfeng.lyrics.seed-primary-timeout-ms", "81000");
        assertThrows(IllegalArgumentException.class, () -> config.lyricsWriter(env));
    }
    @Test void customCreationUsesOpenAiWithQwenBackupIndependentOfSharedConfiguration() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "qwen")
            .withProperty("qingfeng.lyrics.qwen-fallback-enabled", "false");
        var custom = assertInstanceOf(FallbackLyricsWriter.class, customWriter(env));
        assertEquals("OPENAI", custom.source());
        env.withProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key");
        assertTrue(customWriter(env).isConfigured());
        assertTrue(customWriter(new MockEnvironment()
            .withProperty("OPENAI_API_KEY", "offline-openai-key")).isConfigured());
        assertInstanceOf(QwenLyricsWriter.class, config.lyricsWriter(env));
    }
    @Test void enablingFallbackCanUseQwenWhenTheOpenAiKeyIsMissing() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "openai")
            .withProperty("qingfeng.lyrics.qwen-fallback-enabled", "true")
            .withProperty("qingfeng.providers.openai.proxy-url", "http://127.0.0.1:7890")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-key");
        assertTrue(assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env)).isConfigured());
    }
    @Test void quickAndAgentLyricsUseConfiguredQwenBackupByDefault() {
        var env = new MockEnvironment()
            .withProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key");
        assertTrue(assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env)).isConfigured());
        env.setProperty("qingfeng.providers.openai.api-key", "offline-openai-key");
        assertTrue(assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env)).isConfigured());
    }
    @Test void explicitFallbackOptOutKeepsTheOpenAiRoute() {
        var env = new MockEnvironment()
            .withProperty("qingfeng.providers.openai.api-key", "offline-openai-key");
        assertEquals("OPENAI", config.lyricsWriter(env).source());
        env.setProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key");
        env.setProperty("qingfeng.lyrics.qwen-fallback-enabled", "false");
        assertInstanceOf(OpenAiLyricsWriter.class, config.lyricsWriter(env));
    }
    @Test void packagedDefaultsAlsoEnableFallback() throws Exception {
        var loader = new org.springframework.boot.env.YamlPropertySourceLoader();
        var sources = loader.load("application", new org.springframework.core.io.ClassPathResource("application.yml"));
        var env = new MockEnvironment();
        sources.forEach(source -> env.getPropertySources().addLast(source));
        env.setProperty("qingfeng.providers.qwen.api-key", "offline-qwen-key");
        assertTrue(env.getProperty("qingfeng.lyrics.qwen-fallback-enabled", Boolean.class));
        assertInstanceOf(FallbackLyricsWriter.class, config.lyricsWriter(env));
        env.setProperty("qingfeng.lyrics.qwen-fallback-enabled", "false");
        assertInstanceOf(OpenAiLyricsWriter.class, config.lyricsWriter(env));
    }
    @Test void legacyProviderNameCannotRouteToOldEndpoint() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "deepseek")
            .withProperty("qingfeng.providers.qwen.api-key", "offline-key");
        assertThrows(IllegalArgumentException.class, () -> config.lyricsWriter(env));
    }
    @Test void invalidProxyConfigurationDoesNotEchoCredentials() {
        var env = new MockEnvironment().withProperty("qingfeng.lyrics.provider", "openai")
            .withProperty("qingfeng.providers.openai.proxy-url", "http://user:secret@localhost:7890");
        var error = assertThrows(IllegalArgumentException.class, () -> config.lyricsWriter(env));
        assertFalse(error.getMessage().contains("secret"));
    }
    @Test void misspelledProviderFailsAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> config.lyricsWriter(
            new MockEnvironment().withProperty("qingfeng.lyrics.provider", "gpt-misspelled")));
    }
}
