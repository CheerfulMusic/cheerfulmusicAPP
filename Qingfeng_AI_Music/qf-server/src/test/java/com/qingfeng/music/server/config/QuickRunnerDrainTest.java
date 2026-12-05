package com.qingfeng.music.server.config;

import com.qingfeng.music.creation.QuickCreationService;
import com.qingfeng.music.events.DurableEvents;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Scheduler-only regressions; the business service still owns leases, billing and provider admission. */
class QuickRunnerDrainTest {
    private static DurableEvents.Event event() { return new DurableEvents.Event("event", "music.quick", "flow", "flow"); }

    @Test void emptyScanStopsAfterOneAttempt() {
        var service=mock(QuickCreationService.class);
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,4,1000,()->0L)) {
            assertFalse(runner.drain());
            verify(service,times(1)).runOnce();
        }
    }

    @Test void oneBatchNeverExceedsSixteenCompleteCalls() {
        var service=mock(QuickCreationService.class);when(service.runOnce()).thenReturn(true);
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,4,1000,()->0L)) {
            assertTrue(runner.drain());
            verify(service,times(16)).runOnce();
        }
    }

    @Test void elapsedBudgetYieldsBetweenCalls() {
        var clock=new AtomicLong();var service=mock(QuickCreationService.class);
        when(service.runOnce()).thenAnswer(call->{clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(25));return true;});
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,4,1000,clock::get)) {
            assertTrue(runner.drain());
            verify(service,times(2)).runOnce();
        }
    }

    @Test void periodicScanDrainsAndContinuesBeyondOneBatchWithoutNewEvents() throws Exception {
        var remaining=new AtomicInteger(40);var finished=new CountDownLatch(40);var service=mock(QuickCreationService.class);
        when(service.runOnce()).thenAnswer(call->{
            if(remaining.getAndDecrement()<=0)return false;
            finished.countDown();return true;
        });
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,1,60_000,()->0L)) {
            runner.start();
            assertTrue(finished.await(5,TimeUnit.SECONDS),"one tick and its bounded continuations must drain 40 ready records");
        }
        assertEquals(0,finished.getCount());
    }

    @Test void eventArrivingDuringFinalEmptyCallIsNotLost() throws Exception {
        var service=mock(QuickCreationService.class);var calls=new AtomicInteger();var idle=new CountDownLatch(1);var followup=new CountDownLatch(1);
        var ref=new AtomicReference<QuickCreationConfiguration.QuickRunner>();
        when(service.runOnce()).thenAnswer(call->{
            int number=calls.incrementAndGet();
            if(number==1)idle.countDown();
            if(number==2)ref.get().handle(event());
            if(number==3)followup.countDown();
            return false;
        });
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,1,60_000)) {
            ref.set(runner);runner.start();assertTrue(idle.await(5,TimeUnit.SECONDS));
            runner.handle(event());
            assertTrue(followup.await(5,TimeUnit.SECONDS),"event concurrent with an empty final call must schedule another drain");
        }
        assertEquals(3,calls.get());
    }

    @Test void manyEventsDuringOneDrainCoalesceIntoOneFollowup() throws Exception {
        var service=mock(QuickCreationService.class);var calls=new AtomicInteger();
        var idle=new CountDownLatch(1);var held=new CountDownLatch(1);var release=new CountDownLatch(1);var followup=new CountDownLatch(1);
        when(service.runOnce()).thenAnswer(call->{
            int number=calls.incrementAndGet();
            if(number==1)idle.countDown();
            if(number==2){held.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));}
            if(number==3)followup.countDown();
            return false;
        });
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,1,60_000)) {
            runner.start();assertTrue(idle.await(5,TimeUnit.SECONDS));runner.handle(event());
            assertTrue(held.await(5,TimeUnit.SECONDS));
            for(int i=0;i<1000;i++)runner.handle(event());
            release.countDown();assertTrue(followup.await(5,TimeUnit.SECONDS));
        } finally {release.countDown();}
        assertEquals(3,calls.get(),"fold notifications instead of queueing one runnable per event");
    }

    @Test void serviceCallsNeverExceedConfiguredFourWorkers() throws Exception {
        var service=mock(QuickCreationService.class);var active=new AtomicInteger();var peak=new AtomicInteger();var first=new AtomicInteger();
        var occupied=new CountDownLatch(4);var release=new CountDownLatch(1);
        when(service.runOnce()).thenAnswer(call->{
            int current=active.incrementAndGet();peak.accumulateAndGet(current,Math::max);
            try {
                if(first.incrementAndGet()<=4){occupied.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));}
                return false;
            } finally {active.decrementAndGet();}
        });
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,4,60_000)) {
            runner.start();assertTrue(occupied.await(5,TimeUnit.SECONDS));
            for(int i=0;i<1000;i++)runner.handle(event());
            assertEquals(4,peak.get());release.countDown();
        } finally {release.countDown();}
        assertTrue(peak.get()<=4);assertEquals(0,active.get());
    }

    @Test void closePreventsNewEventsOrStartupAfterClose() {
        var service=mock(QuickCreationService.class);
        var runner=new QuickCreationConfiguration.QuickRunner(service,4,1000);
        runner.close();runner.handle(event());runner.start();
        assertFalse(runner.drain());verifyNoInteractions(service);
    }

    @Test void oneServiceFailureStopsBatchWithoutBusyRetry() {
        var service=mock(QuickCreationService.class);when(service.runOnce()).thenThrow(new IllegalStateException("synthetic"));
        try(var runner=new QuickCreationConfiguration.QuickRunner(service,4,1000)) {
            assertFalse(runner.drain());verify(service,times(1)).runOnce();
        }
    }
}
