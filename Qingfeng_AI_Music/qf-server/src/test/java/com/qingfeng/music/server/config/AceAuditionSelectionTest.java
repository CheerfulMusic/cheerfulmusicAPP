package com.qingfeng.music.server.config;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AceAuditionSelectionTest {
    @Test void profileSelectsAceForNewTasksAndRequiresServerKey() throws Exception {
        var env = new MockEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application-ace-audition.properties")));
        var config = new ProviderConfiguration();
        var noKie = new DefaultListableBeanFactory().getBeanProvider(KieMusicAccounts.class);
        assertFalse(config.musicProvider(env,new ProviderAudioUrls(),noKie).isConfigured());
        env.setProperty("ACE_API_KEY","test-only");
        var provider = config.musicProvider(env,new ProviderAudioUrls(),noKie);
        assertTrue(provider.isConfigured());
        assertEquals("ace-music",MusicAccounts.of(provider).select("new-task"));
        assertFalse(provider.supportsAudioReference());
        assertThrows(DomainException.class, () -> provider.validate(new MusicProvider.Request("title","a".repeat(5001),"folk")));
    }

    @Test void switchingTheDefaultKeepsExistingQueuesAndSourceSpecificOperations() {
        var registry = mock(KieMusicAccounts.class);
        var limiter = mock(KieRequestLimiter.class);
        when(registry.all()).thenReturn(java.util.List.of(
            new KieMusicAccounts.Account("kie-suno","first-test-key",limiter,true),
            new KieMusicAccounts.Account("kie-suno:second","second-test-key",limiter,false)));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("musicAccounts",registry);
        var env = new MockEnvironment().withProperty("ACE_API_KEY","test-only");
        var config = new ProviderConfiguration();
        for (String selected : java.util.List.of("ace-music","kie-suno")) {
            env.setProperty("qingfeng.generation.provider",selected);
            var provider = config.musicProvider(env,new ProviderAudioUrls(),beans.getBeanProvider(KieMusicAccounts.class));
            var routes = MusicAccounts.of(provider);
            assertEquals(java.util.Set.of("ace-music","kie-suno","kie-suno:second"),java.util.Set.copyOf(routes.queues()));
            for(int i=0;i<24;i++) assertEquals(selected,routes.select("song-"+i));
            assertEquals("kie-suno",routes.selectWithAudioReference("explicit-reference"));
            assertTrue(routes.provider("kie-suno-vocal-adjustment:second").supportsSectionEditing());
            assertTrue(routes.provider("ace-music").isConfigured());
            assertThrows(DomainException.class,()->routes.checkSourceAdmission("kie-suno:second"));
        }
    }

    @Test void onlyAceResultEndpointCanAuthorizeAnAudioRedirect() {
        assertTrue(ProviderAudioUrls.isAceDownload(URI.create("https://api.acemusic.ai/v1/dl/token")));
        assertFalse(ProviderAudioUrls.isAceDownload(URI.create("https://api.acemusic.ai.example/v1/dl/token")));
        assertFalse(ProviderAudioUrls.isAceDownload(URI.create("https://api.acemusic.ai/v1/dl/../tasks")));
        assertFalse(ProviderAudioUrls.isAceDownload(URI.create("https://api.acemusic.ai/v1/tasks/token")));
    }
}
