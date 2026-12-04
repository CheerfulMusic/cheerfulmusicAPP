package com.qingfeng.music.server.security;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisApiRateGateFailureTest {
    private static final String PATH = "/api/public/auth/native/code";

    private static StringRedisTemplate redis(AtomicReference<Long> reply, AtomicInteger calls) {
        return mock(StringRedisTemplate.class, invocation -> {
            if (invocation.getMethod().getName().equals("execute")) {
                calls.incrementAndGet();
                return reply.get();
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
        });
    }

    private static MockHttpServletResponse request(ApiRateLimitFilter filter) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", PATH), response,
                (request, result) -> fail("Unconfirmed admission must not reach the application"));
        return response;
    }

    @Test void onlyOneAllowsAndZeroRejectsAsAConfirmedLimit() {
        var reply = new AtomicReference<>(1L);
        var calls = new AtomicInteger();
        var gate = new RedisApiRateGate(redis(reply, calls));
        assertTrue(gate.allow("fixture", 2));
        reply.set(0L);
        assertFalse(gate.allow("fixture", 2));
        assertEquals(2, calls.get());
    }

    @ParameterizedTest @NullSource @ValueSource(longs = {-1, 2, Long.MAX_VALUE})
    void anUnknownDecisionIsUnavailableRatherThanAConfirmedLimit(Long value) throws Exception {
        var calls = new AtomicInteger();
        var gate = new RedisApiRateGate(redis(new AtomicReference<>(value), calls));
        var response = request(new ApiRateLimitFilter(Clock.systemUTC(), gate));
        assertEquals(503, response.getStatus());
        assertEquals("30", response.getHeader("Retry-After"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertTrue(response.getContentAsString().contains("RATE_LIMIT_UNAVAILABLE"));
        assertFalse(response.getContentAsString().contains("fixture"));
        assertEquals(1, calls.get(), "Do not retry an unconfirmed reservation");
    }

    @Test void aConnectionTimeoutFailsClosedWithoutLeakingOrCachingItsDiagnostic() throws Exception {
        var redis = mock(StringRedisTemplate.class, invocation -> {
            if (invocation.getMethod().getName().equals("execute"))
                throw new RedisConnectionFailureException("fixture-private-address-and-key");
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        var response = request(new ApiRateLimitFilter(Clock.systemUTC(), new RedisApiRateGate(redis)));
        assertEquals(503, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertFalse(response.getContentAsString().contains("fixture-private"));
        assertFalse(response.getContentAsString().contains("RATE_LIMITED\""));
    }

    @Test void aConfirmedLimitKeepsItsOriginalProtocolAndRecoveryRequiresANewRequest() throws Exception {
        var reply = new AtomicReference<>(0L);
        var calls = new AtomicInteger();
        var filter = new ApiRateLimitFilter(Clock.systemUTC(), new RedisApiRateGate(redis(reply, calls)));
        var denied = request(filter);
        assertEquals(429, denied.getStatus());
        assertEquals("60", denied.getHeader("Retry-After"));
        assertEquals("no-store", denied.getHeader("Cache-Control"));
        assertTrue(denied.getContentAsString().contains("RATE_LIMITED"));
        reply.set(null);
        assertEquals(503, request(filter).getStatus());
        assertEquals(2, calls.get());
        reply.set(1L);
        var recovered = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", PATH), recovered,
                (request, result) -> ((jakarta.servlet.http.HttpServletResponse) result).setStatus(204));
        assertEquals(204, recovered.getStatus());
        assertEquals(3, calls.get());
    }
}
