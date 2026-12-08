package com.qingfeng.music.server.security;

import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class NativeLoginRateLimiterTest {
    private static final LoginTrafficPolicy SUMMIT=new LoginTrafficPolicy(12000,6000,3000,1200,2400,1800,3000);
    private static final class Time extends Clock {
        long now=1_000_000;
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return Instant.ofEpochMilli(now);}
    }
    @Test void thousandDifferentAttendeesOnOneVenueIpDoNotBlockEachOther() {
        var limiter=new NativeLoginRateLimiter(SUMMIT,new Time());
        for(int i=0;i<1000;i++) limiter.acquire("203.0.113.1","attendee-"+i+"@example.test",true);
        for(int i=0;i<1000;i++) limiter.acquire("203.0.113.1","attendee-"+i+"@example.test",false);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->limiter.acquire("203.0.113.2","ATTENDEE-0@example.test",true));
    }
    @Test void rejectedRetriesDoNotSpendAnotherAttendeesGlobalOrIpBudget() {
        var policy=new LoginTrafficPolicy(180,60,600,3,60,3,3);
        var time=new Time();var limiter=new NativeLoginRateLimiter(policy,time);
        limiter.acquire("venue","one@example.test",true);
        for(int i=0;i<50;i++) assertEquals(60,assertThrows(NativeLoginRateLimiter.Limited.class,
                ()->limiter.acquire("venue","ONE@example.test",true)).retryAfter());
        limiter.acquire("venue","two@example.test",true);
        limiter.acquire("venue","three@example.test",true);
        assertEquals(3600,assertThrows(NativeLoginRateLimiter.Limited.class,
                ()->limiter.acquire("different-ip","four@example.test",true)).retryAfter());
        time.now+=3_600_000;limiter.acquire("venue","four@example.test",true);
    }
    @Test void dailySendingBudgetCapsSuccessiveHoursAcrossIpAddresses() {
        var time=new Time();
        var limiter=new NativeLoginRateLimiter(new LoginTrafficPolicy(180,60,600,20,60,2,2,3),time);
        limiter.acquire("first-ip","one@example.test",true);
        limiter.acquire("first-ip","two@example.test",true);
        time.now+=3_600_000;
        limiter.acquire("second-ip","three@example.test",true);
        assertEquals(82_800,assertThrows(NativeLoginRateLimiter.Limited.class,
                ()->limiter.acquire("third-ip","four@example.test",true)).retryAfter());
        limiter.acquire("third-ip","four@example.test",false);
        time.now+=82_800_000;
        limiter.acquire("third-ip","four@example.test",true);
    }

    @Test void recipientHourlyAndVerificationCapsRemainIndependentOfTheVenueBudget() {
        var time=new Time();var limiter=new NativeLoginRateLimiter(SUMMIT,time);
        for(int i=0;i<5;i++){limiter.acquire("venue","one@example.test",true);time.now+=61_000;}
        assertTrue(assertThrows(NativeLoginRateLimiter.Limited.class,()->limiter.acquire("venue","one@example.test",true)).retryAfter()>3000);
        for(int i=0;i<15;i++) limiter.acquire("venue","one@example.test",false);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->limiter.acquire("different-ip","one@example.test",false));
        limiter.acquire("venue","two@example.test",false);
    }
    @Test void parallelRequestsForTheSameRecipientReserveOnlyOnce()throws Exception {
        var limiter=new NativeLoginRateLimiter(SUMMIT,Clock.systemUTC());var accepted=new AtomicInteger();
        var pool=Executors.newFixedThreadPool(16);
        try {
            var jobs=new java.util.ArrayList<Future<?>>();
            for(int i=0;i<100;i++) jobs.add(pool.submit(()->{try{limiter.acquire("venue","one@example.test",true);accepted.incrementAndGet();}catch(NativeLoginRateLimiter.Limited expected){}}));
            for(var job:jobs)job.get(5,TimeUnit.SECONDS);
            assertEquals(1,accepted.get());
        } finally {pool.shutdownNow();}
    }
    @Test void defaultsStayConservativeAndInvalidConfigurationFailsStartup() {
        assertEquals(LoginTrafficPolicy.defaults(),LoginTrafficPolicy.from(new MockEnvironment()));
        assertEquals(3000,LoginTrafficPolicy.from(new MockEnvironment().withProperty("qingfeng.auth.rate-limit.send-global-per-hour","3000")).sendGlobalPerHour());
        assertThrows(IllegalArgumentException.class,()->LoginTrafficPolicy.from(new MockEnvironment().withProperty("qingfeng.auth.rate-limit.send-ip-per-minute","0")));
        assertThrows(IllegalArgumentException.class,()->LoginTrafficPolicy.from(new MockEnvironment().withProperty("qingfeng.auth.rate-limit.send-global-per-hour","10001")));
    }
}
