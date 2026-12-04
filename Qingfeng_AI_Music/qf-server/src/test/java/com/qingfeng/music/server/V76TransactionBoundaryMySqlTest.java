package com.qingfeng.music.server;

import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Keep V76 ledger rows intact; the deliberately stale invalid row case runs last. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class V76TransactionBoundaryMySqlTest extends TransactionBoundaryMySqlTest {
    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "execution");
    }

    @BeforeEach
    @Override
    void reset() {
        // The superclass cleanup globally deletes credit_ledger and is incompatible with V76.
        // Every inherited case creates fresh random owners, work ids and request references.
    }

    @Test @Order(1) @Override void cancelVersusWorkerFailedSameQueuedTaskNoDeadlock() throws Exception {
        super.cancelVersusWorkerFailedSameQueuedTaskNoDeadlock();
    }

    @Test @Order(2) @Override void reserveVersusCancelMusicNoDeadlock() throws Exception {
        super.reserveVersusCancelMusicNoDeadlock();
    }

    @Test @Order(3) @Override void reapStaleIsIdempotentAndAtomic() {
        super.reapStaleIsIdempotentAndAtomic();
    }

    @Test @Order(4) @Override void reapStaleSingleFailureDoesNotBlockOthers() {
        super.reapStaleSingleFailureDoesNotBlockOthers();
    }
}
