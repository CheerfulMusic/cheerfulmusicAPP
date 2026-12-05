package com.qingfeng.music.server.config;

import com.qingfeng.music.credits.*;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcQuickCreationRepository;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoundedCreationAdmissionConfigurationTest {
    JdbcTemplate db;
    DataSourceTransactionManager manager;
    @BeforeEach void setup() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:bounded_config_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
    }
    @AfterEach void close() {db.execute("SHUTDOWN");}
    MockEnvironment environment() {
        var env=new MockEnvironment().withProperty("qingfeng.usage.zone","Asia/Shanghai");
        for (String kind:List.of("music","lyrics","cover","timing")) {
            String prefix="qingfeng.usage."+kind+".";
            env.withProperty(prefix+"daily-per-creator","-1").withProperty(prefix+"daily-global","-1")
                    .withProperty(prefix+"concurrent-per-creator","1").withProperty(prefix+"concurrent-global","600");
        }
        return env;
    }
    void budget(MockEnvironment env) {
        new UsageConfiguration().usageBudget(db,manager,env,mock(CreditsLedger.class),mock(CreditConsumptions.class),
                mock(CreditsPricing.class),mock(LyricFreeAllowance.class));
    }
    void quick(MockEnvironment env) {
        assertInstanceOf(JdbcQuickCreationRepository.class,new QuickCreationConfiguration().quickCreationRepository(db,manager,
                new DefaultListableBeanFactory().getBeanProvider(com.qingfeng.music.server.observability.DiagnosticAuthorizations.class),Optional.empty(),env));
    }
    @Test void flagIsOptInAndDoesNotRequireOrInterpretTheNewQuickLimitWhenAbsent() {
        var env=environment().withProperty("qingfeng.usage.music.concurrent-global","-1");
        assertDoesNotThrow(()->budget(env));assertDoesNotThrow(()->quick(env));
        env.withProperty("qingfeng.creation.quick.max-pending","not-a-limit");
        assertDoesNotThrow(()->quick(env));
    }
    @Test void explicitFalseKeepsLegacyConfiguration() {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","false")
                .withProperty("qingfeng.usage.music.concurrent-global","0");
        assertDoesNotThrow(()->budget(env));assertDoesNotThrow(()->quick(env));
    }
    @Test void strictPolicyRequiresAnExplicitQuickStageLimit() {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true");
        assertTrue(assertThrows(IllegalStateException.class,()->quick(env)).getMessage().contains("qingfeng.creation.quick.max-pending"));
    }
    @ParameterizedTest @ValueSource(strings={"-1","0"})
    void strictPolicyRejectsNonPositiveQuickLimit(String maximum) {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true")
                .withProperty("qingfeng.creation.quick.max-pending",maximum);
        assertTrue(assertThrows(IllegalStateException.class,()->quick(env)).getMessage().contains("max-pending"));
    }
    @ParameterizedTest @ValueSource(strings={"-1","0"})
    void strictPolicyRejectsUnboundedOrDisabledMusicGlobalLimit(String maximum) {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true")
                .withProperty("qingfeng.usage.music.concurrent-global",maximum);
        assertTrue(assertThrows(IllegalStateException.class,()->budget(env)).getMessage().contains("positive global limit"));
    }
    @Test void strictPolicyRejectsPermitsBeforeAnyPermitResetOrGrant() {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true")
                .withProperty("qingfeng.usage.music.permits-enabled","true");
        assertTrue(assertThrows(IllegalStateException.class,()->budget(env)).getMessage().contains("permits-enabled=false"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC'",Integer.class));
    }
    @Test void separatePositiveStageLimitsAreAcceptedWithoutStartingAnyScheduler() {
        var env=environment().withProperty("qingfeng.generation.kie-first-overflow-enabled","true")
                .withProperty("qingfeng.creation.quick.max-pending","600");
        assertDoesNotThrow(()->budget(env));assertDoesNotThrow(()->quick(env));
    }
}
