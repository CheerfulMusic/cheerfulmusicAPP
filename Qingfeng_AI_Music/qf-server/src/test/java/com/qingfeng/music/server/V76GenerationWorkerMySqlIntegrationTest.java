package com.qingfeng.music.server;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Same worker integration cases, pointed only at this run's activated fenced V76 schema. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
class V76GenerationWorkerMySqlIntegrationTest extends GenerationWorkerMySqlIntegrationTest {
    @Override
    Fixture fixture() {
        Provider provider = new Provider();
        provider.name = "kie-suno:v76-" + java.util.UUID.randomUUID();
        return fixture(provider, new Time());
    }

    @Override
    CreditsLedger reviewFixtureLedger() {
        return new JdbcFencedCreditsLedger(super.reviewFixtureLedger(),jdbc,transactions);
    }

    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "execution-worker");
    }
}
