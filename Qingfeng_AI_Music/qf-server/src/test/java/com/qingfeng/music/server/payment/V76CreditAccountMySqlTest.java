package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** MySQL credit tests against only this run's activated fenced V76 execution schema. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
class V76CreditAccountMySqlTest extends CreditAccountMySqlTest {
    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "execution");
    }
}
