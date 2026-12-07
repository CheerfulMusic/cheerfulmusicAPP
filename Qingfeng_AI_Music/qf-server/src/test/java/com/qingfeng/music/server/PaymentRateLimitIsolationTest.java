package com.qingfeng.music.server;

import com.qingfeng.music.server.security.ApiRateLimitFilter;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class PaymentRateLimitIsolationTest {
    private static int admit(ApiRateLimitFilter filter, String path, String sourceIp) throws Exception {
        var request = new MockHttpServletRequest("POST", path);
        request.setRemoteAddr(sourceIp);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (q, s) -> ((jakarta.servlet.http.HttpServletResponse) s).setStatus(204));
        return response.getStatus();
    }

    @Test void locallyVerifiedChannelsSpendQuotaOnlyAfterVerification() throws Exception {
        var filter = new ApiRateLimitFilter(Clock.systemUTC(), null, 1);
        String stripe = "/api/public/stripe/webhook";
        String airwallex = "/api/public/payments/airwallex/webhook";
        assertEquals(204, admit(filter, stripe, "192.0.2.10"));
        assertEquals(204, admit(filter, airwallex, "192.0.2.10"));
        assertEquals(204, admitVerified(filter, stripe));
        assertEquals(429, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> admitVerified(filter, stripe)).getStatusCode().value());
        assertEquals(204, admitVerified(filter, airwallex));
    }

    private static int admitVerified(ApiRateLimitFilter filter, String path) throws Exception {
        var request = new MockHttpServletRequest("POST", path);
        request.setRemoteAddr("192.0.2.10");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (q, s) -> {
            ApiRateLimitFilter.admitVerifiedWebhook((jakarta.servlet.http.HttpServletRequest) q);
            ((jakarta.servlet.http.HttpServletResponse) s).setStatus(204);
        });
        return response.getStatus();
    }

    @Test void paypalLimitsUnverifiedRemoteCallsBySource() throws Exception {
        var filter = new ApiRateLimitFilter(Clock.systemUTC(), null, 1);
        String paypal = "/api/public/paypal/webhook";
        assertEquals(204, admit(filter, paypal, "192.0.2.10"));
        assertEquals(429, admit(filter, paypal, "192.0.2.10"));
        assertEquals(204, admit(filter, paypal, "192.0.2.11"));
    }

    @Test void ordinaryWritesDoNotUseThePaymentBucket() throws Exception {
        var filter = new ApiRateLimitFilter(Clock.systemUTC(), null, 1);
        for (int i = 0; i < 60; i++) assertTrue(filter.allow("write:192.0.2.10", 60));
        assertEquals(429, admit(filter, "/api/app/works", "192.0.2.10"));
        assertEquals(204, admit(filter, "/api/public/stripe/webhook", "192.0.2.10"));
    }

    @Test void sharedRateStoreOutageDoesNotCallApplication()throws Exception{
        var filter=new ApiRateLimitFilter(Clock.systemUTC(),(key,limit)->{throw new IllegalStateException("offline");});var response=new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST","/api/public/paypal/webhook"),response,(q,s)->fail("unprotected request"));assertEquals(503,response.getStatus());
    }
}
