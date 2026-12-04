package com.qingfeng.music.generation.application;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GenerationSubmissionDrainTest {
    @SuppressWarnings("unchecked")
    private static java.util.concurrent.ScheduledThreadPoolExecutor submitPool(GenerationDispatcher runner) throws Exception {
        var field = GenerationDispatcher.class.getDeclaredField("pools");
        field.setAccessible(true);
        return ((java.util.List<java.util.concurrent.ScheduledThreadPoolExecutor>) field.get(runner)).get(0);
    }

    @Test void fullBatchYieldsToAlreadyQueuedWork() throws Exception {
        var first = new CountDownLatch(1); var release = new CountDownLatch(1);
        var ninth = new CountDownLatch(1); var calls = new AtomicInteger();
        var callsAtQueuedWork = new AtomicInteger(-1);
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 1, 0, 0, phase -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                first.countDown();
                try { if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            if (n == 9) ninth.countDown();
            return n < 9;
        }, true)) {
            runner.start(); assertTrue(first.await(3, TimeUnit.SECONDS));
            submitPool(runner).execute(() -> callsAtQueuedWork.set(calls.get()));
            release.countDown(); assertTrue(ninth.await(3, TimeUnit.SECONDS));
        } finally { release.countDown(); }
        assertEquals(8, callsAtQueuedWork.get());
    }

    @Test void shutdownDuringFirstCallPreventsAnotherClaim() throws Exception {
        var first = new CountDownLatch(1); var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var runner = new GenerationDispatcher(Duration.ofSeconds(60), 1, 0, 0, phase -> {
            calls.incrementAndGet(); first.countDown();
            try { if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            return true;
        }, true)) {
            runner.start(); assertTrue(first.await(3, TimeUnit.SECONDS));
            var pool = submitPool(runner);
            pool.shutdown(); // Same executor state set by close(), observed before releasing the active call.
            release.countDown(); assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
        } finally { release.countDown(); }
        assertEquals(1, calls.get());
    }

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
