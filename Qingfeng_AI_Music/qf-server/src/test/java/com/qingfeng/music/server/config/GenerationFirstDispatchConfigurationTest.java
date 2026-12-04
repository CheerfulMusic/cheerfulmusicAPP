package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GenerationFirstDispatchConfigurationTest {
    @Test void defaultRoutingRemainsSelectableAndIntakeRequiresBothExplicitSwitches() {
        var registry = registry(true);
        var env = environment();
        assertNull(accounts(env,registry).firstDispatch());
        assertEquals(MusicAccounts.ACE,accounts(env,registry).select("task"));
        env.setProperty("qingfeng.generation.kie-first-overflow-intake-enabled","true");
        assertThrows(IllegalArgumentException.class,() -> accounts(env,registry));
        env.setProperty("qingfeng.generation.kie-first-overflow-enabled","true");
        assertEquals(new MusicAccounts.FirstDispatch(List.of("kie-suno","kie-suno:b","kie-suno:c"),100,5),
                accounts(env,registry).firstDispatch());
        env.setProperty("qingfeng.usage.music.permits-enabled","true");
        assertThrows(IllegalArgumentException.class,() -> accounts(env,registry));
    }

    @Test void drainingAccountKeepsItsRouteWithoutQualifyingForNewAssignment() {
        var env = environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true");
        var accounts = accounts(env,registry(false));
        assertEquals(List.of("kie-suno","kie-suno:b","kie-suno:c"),accounts.firstDispatch().kieQueues());
        assertTrue(accounts.provider("kie-suno:c").isConfigured());
        assertEquals(Set.of("kie-suno","kie-suno:b",MusicAccounts.ACE),accounts.eligibleForFirstDispatch(Set.of()));
    }

    @Test void configuredWorkersHonorTheExtraAccountAliasIndependentlyOfPrimary() {
        var registry = registry(true);
        when(registry.isCooling("kie-suno:b")).thenReturn(true);
        var configured = accounts(environment(),registry);
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                () -> configured.provider("kie-suno:b").checkAdmission());
        assertDoesNotThrow(() -> configured.provider("kie-suno").checkAdmission());
        assertDoesNotThrow(() -> configured.provider("kie-suno:c").checkAdmission());
    }

    @Test void insufficientAccountsOrOutOfContractOverridesFailStartup() {
        var env = environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true");
        var incomplete = registry(true);
        var onlyTwo = incomplete.all().subList(0,2);
        when(incomplete.all()).thenReturn(onlyTwo);
        assertThrows(IllegalArgumentException.class,() -> accounts(env,incomplete));
        env.setProperty("qingfeng.generation.kie-max-in-flight-per-account","101");
        assertThrows(IllegalArgumentException.class,() -> accounts(env,registry(true)));
        env.setProperty("qingfeng.generation.kie-max-in-flight-per-account","100");
        env.setProperty("qingfeng.generation.ace-max-in-flight","6");
        assertThrows(IllegalArgumentException.class,() -> accounts(env,registry(true)));
        env.setProperty("qingfeng.generation.ace-max-in-flight","0");
        assertEquals(0,accounts(env,registry(true)).firstDispatch().aceLimit());
    }

    private static MockEnvironment environment() {
        return new MockEnvironment().withProperty("qingfeng.generation.provider",MusicAccounts.ACE)
                .withProperty("qingfeng.generation.ace-max-in-flight","5").withProperty("ACE_API_KEY","fixture-ace");
    }

    private static KieMusicAccounts registry(boolean thirdAccepts) {
        var registry = mock(KieMusicAccounts.class);
        var limiter = mock(KieRequestLimiter.class);
        when(registry.all()).thenReturn(List.of(
                new KieMusicAccounts.Account("kie-suno","fixture-primary",limiter,true),
                new KieMusicAccounts.Account("kie-suno:b","fixture-b",limiter,true),
                new KieMusicAccounts.Account("kie-suno:c","fixture-c",limiter,thirdAccepts)));
        return registry;
    }

    private static MusicAccounts accounts(MockEnvironment env,KieMusicAccounts registry) {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("registry",registry);
        return MusicAccounts.of(new ProviderConfiguration().musicProvider(env,new ProviderAudioUrls(),
                beans.getBeanProvider(KieMusicAccounts.class)));
    }
}
