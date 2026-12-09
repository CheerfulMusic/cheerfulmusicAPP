package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.creation.QuickCreationRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.context.ApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:kie_failover_profile;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.generation.provider=kie-suno",
    "qingfeng.generation.kie-first-overflow-enabled=true",
    "qingfeng.generation.kie-first-overflow-intake-enabled=true",
    "qingfeng.usage.music.permits-enabled=false",
    "qingfeng.creation.quick.max-pending=305",
    "qingfeng.generation.kie-max-in-flight-per-account=100",
    "qingfeng.generation.ace-max-in-flight=5",
    "qingfeng.generation.max-in-flight=305",
    "qingfeng.providers.kie.api-key=fixture-primary",
    "qingfeng.providers.kie.music.extra-accounts=b,c",
    "qingfeng.providers.kie.music.accounts.b.api-key=fixture-b",
    "qingfeng.providers.kie.music.accounts.c.api-key=fixture-c",
    "qingfeng.providers.kie.rate-limit.creates-per-ten-seconds=38",
    "ACE_API_KEY=fixture-ace",
    "qingfeng.generation.scheduler-enabled=false",
    "qingfeng.quick.scheduler-enabled=false",
    "qingfeng.cover.ai.scheduler-enabled=false",
    "qingfeng.cover.automatic.scheduler-enabled=false",
    "qingfeng.avatar.ai.scheduler-enabled=false",
    "qingfeng.lyrics.preparation.scheduler-enabled=false",
    "qingfeng.payment.inbox.scheduler-enabled=false",
    "qingfeng.video.enabled=false",
    "qingfeng.ai.capacity.enabled=false"
})
@ActiveProfiles("test")
class MusicFailoverProfileIntegrationTest {
    @Autowired MusicProvider provider;
    @Autowired ApplicationContext context;
    @Test void routingProfileBootsWithThreeKieAccountsAceFallbackAndBoundedQuickQueue() {
        var accounts=MusicAccounts.of(provider);
        assertEquals("kie-suno",provider.name());
        assertEquals(new MusicAccounts.FirstDispatch(List.of("kie-suno","kie-suno:b","kie-suno:c"),100,5),accounts.firstDispatch());
        assertTrue(accounts.provider("ace-music").isConfigured());
        assertNotNull(context.getBean(QuickCreationRepository.class));
        assertTrue(MusicAccounts.isSuno(accounts.unassignedValidator().name()));
    }
}
