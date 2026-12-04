package com.qingfeng.music.server;

import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** V76-only wrapper: preserve immutable ledger rows and keep each test owner-scoped. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
class V76CreditLockOrderMySqlTest extends CreditLockOrderMySqlTest {
    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "execution");
    }

    @BeforeEach
    @Override
    void reset() {
        lyricsWriter.calls.set(0);
        lyricsWriter.failure = null;
        rewriter.calls.set(0);
        rewriter.failure = null;
    }
}
