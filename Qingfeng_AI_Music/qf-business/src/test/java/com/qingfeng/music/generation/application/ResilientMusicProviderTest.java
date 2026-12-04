package com.qingfeng.music.generation.application;

import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.application.port.MusicProvider.*;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.common.exception.DomainException;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResilientMusicProviderTest {
    static class Time extends Clock {Instant now=Instant.parse("2026-11-06T00:00:00Z");public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return now;}}
    static class Fake implements MusicProvider {
        int submits,queries;RuntimeException failure;
        public String name(){return "offline";}public boolean isConfigured(){return true;}
        public Submission submit(Request r,String key){submits++;if(failure!=null)throw failure;return new Submission("accepted");}
        public Result query(String id){queries++;return new Result(id,GenerationStatus.RUNNING,null);}
    }
    Request request=new Request("title","lyrics","folk");
    @Test void balanceAndAuthenticationProblemsStopNewSubmissionsButNotQueries(){
        var fake=new Fake();var time=new Time();var guarded=new ResilientMusicProvider(fake,time);fake.failure=new Rejected("PROVIDER_BALANCE_LOW");
        assertThrows(Rejected.class,()->guarded.submit(request,"1"));assertThrows(DomainException.class,guarded::checkAdmission);
        assertThrows(NotSubmitted.class,()->guarded.submit(request,"2"));assertEquals(1,fake.submits);
        guarded.query("original");assertEquals(1,fake.queries);
        time.now=time.now.plusSeconds(601);fake.failure=null;guarded.checkAdmission();assertEquals("accepted",guarded.submit(request,"3").providerTaskId());
    }
    @Test void ambiguousCallsAreNeverRetriedAndRepeatedFailuresOpenTheCircuit(){
        var fake=new Fake();var guarded=new ResilientMusicProvider(fake,new Time());fake.failure=new IllegalStateException("ambiguous");
        for(int n=0;n<3;n++)assertThrows(IllegalStateException.class,()->guarded.submit(request,"same"));
        assertEquals(3,fake.submits);assertThrows(DomainException.class,guarded::checkAdmission);
    }
    @Test void oneInvalidInputDoesNotBlockOtherUsers(){
        var fake=new Fake();var guarded=new ResilientMusicProvider(fake,new Time());fake.failure=new Rejected("PROVIDER_INPUT_REJECTED");
        assertThrows(Rejected.class,()->guarded.submit(request,"1"));guarded.checkAdmission();fake.failure=null;guarded.submit(request,"2");assertEquals(2,fake.submits);
    }
    @Test void referenceSubmissionSharesAdmissionAndPreservesTheInput(){
        var clip=java.net.URI.create("https://storage.example/reference.mp3");
        var fake=new Fake(){
            @Override public boolean supportsAudioReference(){return true;}
            @Override public Submission submitWithReference(Request r,String key,java.net.URI url,double weight){
                assertSame(clip,url);
                assertEquals(.30,weight);
                return submit(r,key);
            }
        };
        var guarded=new ResilientMusicProvider(fake,new Time());
        assertTrue(guarded.supportsAudioReference());
        assertEquals("accepted",guarded.submitWithReference(request,"first",clip,.30).providerTaskId());
        fake.failure=new Rejected("PROVIDER_RATE_LIMITED");
        assertThrows(Rejected.class,()->guarded.submitWithReference(request,"second",clip,.30));
        assertThrows(NotSubmitted.class,()->guarded.submitWithReference(request,"second",clip,.30));
        assertEquals(2,fake.submits);
    }

    @Test void lateSuccessDoesNotReopenAnAccountThatHasBeenRateLimited() throws Exception {
        var clock = new Time();
        var provider = new HeldSubmission(null);
        var guarded = new ResilientMusicProvider(provider, clock);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var earlier = executor.submit(() -> guarded.submit(request, "held"));
            assertTrue(provider.started.await(5, TimeUnit.SECONDS));
            provider.failure = new Rejected("PROVIDER_RATE_LIMITED");
            assertThrows(Rejected.class, () -> guarded.submit(request, "limited"));
            provider.release.countDown();
            assertEquals("held-accepted", earlier.get(5, TimeUnit.SECONDS).providerTaskId());

            assertThrows(DomainException.class, guarded::checkAdmission);
            assertThrows(NotSubmitted.class, () -> guarded.submit(request, "still-blocked"));
            assertEquals(1, provider.submits);
            assertEquals(GenerationStatus.RUNNING, guarded.query("held-accepted").status());

            clock.now = clock.now.plusSeconds(60);
            provider.failure = null;
            assertEquals("accepted", guarded.submit(request, "after-cooldown").providerTaskId());
        } finally {
            provider.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void lateRateLimitDoesNotShortenAnAuthenticationCooldown() throws Exception {
        var clock = new Time();
        var provider = new HeldSubmission(new Rejected("PROVIDER_RATE_LIMITED"));
        var guarded = new ResilientMusicProvider(provider, clock);
        var reportedCooldowns = new ArrayList<Integer>();
        guarded.onCooldown(reportedCooldowns::add);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var earlier = executor.submit(() -> guarded.submit(request, "held"));
            assertTrue(provider.started.await(5, TimeUnit.SECONDS));
            provider.failure = new Rejected("PROVIDER_AUTH_FAILED");
            assertThrows(Rejected.class, () -> guarded.submit(request, "auth-failed"));

            clock.now = clock.now.plusSeconds(1);
            provider.release.countDown();
            var rejected = assertThrows(ExecutionException.class, () -> earlier.get(5, TimeUnit.SECONDS));
            assertEquals("PROVIDER_RATE_LIMITED", assertInstanceOf(Rejected.class, rejected.getCause()).code());

            clock.now = clock.now.plusSeconds(60);
            assertThrows(DomainException.class, guarded::checkAdmission);
            assertEquals(List.of(600), reportedCooldowns);

            clock.now = clock.now.plusSeconds(539);
            provider.failure = null;
            assertEquals("accepted", guarded.submit(request, "after-cooldown").providerTaskId());
        } finally {
            provider.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static class HeldSubmission extends Fake {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final Rejected rejection;

        HeldSubmission(Rejected rejection) {
            this.rejection = rejection;
        }

        @Override public Submission submit(Request request, String key) {
            if (!"held".equals(key)) return super.submit(request, key);
            started.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            if (rejection != null) throw rejection;
            return new Submission("held-accepted");
        }
    }
}
