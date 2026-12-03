package com.qingfeng.music.server.operations;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class OperationsSessionPolicyTest {
    private final TestClock clock = new TestClock();
    private final OperationsSessionPolicy policy = new OperationsSessionPolicy(clock, Duration.ofHours(8), Duration.ofHours(24));
    private final MockHttpSession session = new MockHttpSession();

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private void login() throws Exception {
        var authentication = UsernamePasswordAuthenticationToken.authenticated("staff", "", List.of());
        SecurityContextHolder.getContext().setAuthentication(authentication);
        var request = new MockHttpServletRequest();
        request.setSession(session);
        var response = new MockHttpServletResponse();
        policy.loginSuccess().onAuthenticationSuccess(request, response, authentication);
        assertEquals("/", response.getRedirectedUrl());
        assertEquals(8 * 3600, session.getMaxInactiveInterval());
    }

    private MockHttpServletResponse call(String verb, String path) throws Exception {
        var request = new MockHttpServletRequest(verb, path);
        request.setServletPath(path);
        request.setSession(session);
        var response = new MockHttpServletResponse();
        policy.filter().doFilter(request, response, (req, res) -> res.getWriter().write("allowed"));
        return response;
    }

    @Test void remainsLoggedInWellPastThePreviousThirtyMinuteDefault() throws Exception {
        login();
        clock.advance(Duration.ofHours(7));
        assertEquals(200, call("GET", "/api/admin/session").getStatus());
    }

    @Test void statusAndMediaPollingCannotExtendEightHoursOfInactivity() throws Exception {
        login();
        for (int hour = 1; hour < 8; hour++) {
            clock.advance(Duration.ofHours(1));
            assertEquals(200, call("GET", "/api/admin/session").getStatus());
            assertEquals(200, call("GET", "/api/admin/catalog/uploads/id/audio").getStatus());
        }
        clock.advance(Duration.ofHours(1));
        var response = call("GET", "/api/admin/session");
        assertEquals(401, response.getStatus());
        assertTrue(session.isInvalid());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test void actualEditingRenewsTheIdleWindowButCanNeverExceedTwentyFourHours() throws Exception {
        login();
        for (int hour = 1; hour <= 23; hour++) {
            clock.advance(Duration.ofHours(1));
            assertEquals(200, call("POST", "/api/admin/session/activity").getStatus());
        }
        clock.advance(Duration.ofHours(1));
        assertEquals(401, call("POST", "/api/admin/session/activity").getStatus());
    }

    @Test void savingAnEditAlsoRenewsAndAnExpiredSessionCannotBeRevived() throws Exception {
        login();
        clock.advance(Duration.ofHours(7));
        assertEquals(200, call("PUT", "/api/admin/placements/discover.featured").getStatus());
        clock.advance(Duration.ofHours(7));
        assertEquals(200, call("GET", "/api/admin/session").getStatus());
        clock.advance(Duration.ofHours(1));
        assertEquals(401, call("POST", "/api/admin/session/activity").getStatus());
    }

    @Test void loginEntryRemainsAccessibleWithAnExpiredCookie() throws Exception {
        login();
        clock.advance(Duration.ofDays(1));
        assertEquals(200, call("GET", "/api/admin/auth/entry").getStatus());
    }

    @Test void concurrentLogoutDoesNotReviveTheAuthentication() throws Exception {
        login();
        session.invalidate();
        assertEquals(401, call("POST", "/api/admin/session/activity").getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    static final class TestClock extends Clock {
        private Instant time = Instant.now();
        void advance(Duration duration) { time = time.plus(duration); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return time; }
    }
}
