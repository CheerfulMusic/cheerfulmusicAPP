package com.qingfeng.music.generation.application;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GenerationSubmissionDrainTest {
    @Test void readySubmissionsContinueAcrossBatchesWithoutWaitingForScanInterval() throws Exception {
        var calls = new AtomicInteger();
        var completed = new CountDownLatch(24);
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 1, 0, 0, phase -> {
            assertEquals(ExecutionRepository.Phase.SUBMIT, phase);
            if (calls.incrementAndGet() > 24) return false;
            completed.countDown();
            return true;
        }, true)) {
            runner.start();
            assertTrue(completed.await(3, TimeUnit.SECONDS));
        }
        assertTrue(calls.get() <= 25);
    }

    @Test void emptyQueueUsesBackoffInsteadOfSpinning() throws Exception {
        var first = new CountDownLatch(1);
        var unexpected = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 1, 0, 0, phase -> {
            if (calls.incrementAndGet() == 1) first.countDown(); else unexpected.countDown();
            return false;
        }, true)) {
            runner.start();
            assertTrue(first.await(3, TimeUnit.SECONDS));
            assertFalse(unexpected.await(150, TimeUnit.MILLISECONDS));
        }
        assertEquals(1, calls.get());
    }

    @Test void legacyConstructorKeepsItsOriginalSuccessfulScanDelay() throws Exception {
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 1, 0, 0, phase -> {
            if (calls.incrementAndGet() == 1) first.countDown(); else second.countDown();
            return true;
        })) {
            runner.start();
            assertTrue(first.await(3, TimeUnit.SECONDS));
            assertFalse(second.await(150, TimeUnit.MILLISECONDS));
        }
        assertEquals(1, calls.get());
    }

    @Test void queryPhaseDoesNotOptIntoSubmissionDraining() throws Exception {
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 0, 1, 0, phase -> {
            assertEquals(ExecutionRepository.Phase.QUERY, phase);
            if (calls.incrementAndGet() == 1) first.countDown(); else second.countDown();
            return true;
        }, true)) {
            runner.start();
            assertTrue(first.await(3, TimeUnit.SECONDS));
            assertFalse(second.await(150, TimeUnit.MILLISECONDS));
        }
        assertEquals(1, calls.get());
    }
}
