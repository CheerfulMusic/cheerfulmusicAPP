package com.qingfeng.music.server.invite;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InviteGateServiceTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";
    private static final String CODE = "BETA-TEST-2026";
    private static final Instant NOW = Instant.parse("2026-11-06T00:00:00Z");

    private static InviteGateSettings settings() {
        return new InviteGateSettings(true, List.of(CODE), KEY, Duration.ofDays(7), 10, false);
    }

    @Test void signedBrowserTicketSurvivesANodeChangeButNeverGrantsAdmission() {
        var policy = new InviteGateSettings(true, List.of(CODE), KEY, Duration.ofDays(7), 2, false, 5);
        var nodeA = new InviteGateService(policy, Clock.fixed(NOW, ZoneOffset.UTC));
        var nodeB = new InviteGateService(policy, Clock.fixed(NOW, ZoneOffset.UTC));
        String ticket = nodeA.issueBrowserTicket();
        String browser = nodeA.browserId(ticket);
        assertNotNull(browser);
        assertEquals(browser, nodeB.browserId(ticket));
        var slowerNode = new InviteGateService(policy, Clock.fixed(NOW.minusSeconds(5), ZoneOffset.UTC));
        String access = nodeA.admit(CODE);
        assertEquals(browser, slowerNode.browserId(ticket));
        assertTrue(slowerNode.expiresAt(access) > 0);
        var outOfSync = new InviteGateService(policy, Clock.fixed(NOW.minusSeconds(6), ZoneOffset.UTC));
        assertNull(outOfSync.browserId(ticket));
        assertEquals(0, outOfSync.expiresAt(access));
        assertEquals(0, nodeB.expiresAt(ticket));
        assertNull(nodeB.browserId(nodeA.admit(CODE)));
        assertNull(nodeB.browserId("invalid"));
        assertNull(nodeB.browserId(ticket.substring(0, ticket.lastIndexOf('.') + 1) + "AA"));
        var later = new InviteGateService(policy, Clock.fixed(NOW.plus(InviteGateService.BROWSER_TTL), ZoneOffset.UTC));
        assertNull(later.browserId(ticket));
    }

    @Test void separateBrowserBudgetsKeepTheVenueCeilingAndBoundCookielessClients() {
        var policy = new InviteGateSettings(true, List.of(CODE), KEY, Duration.ofDays(7), 2, false, 5);
        var gate = new InviteGateService(policy, Clock.fixed(NOW, ZoneOffset.UTC));
        String a = gate.browserId(gate.issueBrowserTicket());
        String b = gate.browserId(gate.issueBrowserTicket());
        String ip = "venue";
        assertNull(gate.admit(ip, a, "wrong"));
        assertNull(gate.admit(ip, a, "wrong"));
        assertThrows(InviteGateService.RateLimited.class, () -> gate.admit(ip, a, CODE));
        assertNotNull(gate.admit(ip, b, CODE));
        assertNull(gate.admit(ip, "wrong"));
        assertNull(gate.admit(ip, "wrong"));
        assertThrows(InviteGateService.RateLimited.class, () -> gate.admit(ip, CODE));
        assertNotNull(gate.admit(ip, b, CODE));
        assertNull(gate.admit(ip, b, "wrong"));
        assertThrows(InviteGateService.RateLimited.class, () -> gate.admit(ip, b, CODE));
        assertNotNull(gate.admit("another venue", b, CODE));
    }

    private static MockHttpServletRequest requestWith(String value) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(InviteGateService.COOKIE, value));
        return request;
    }

    @Test
    void enabledGateRequiresCodesKeyAndSaneLimits() {
        assertThrows(IllegalArgumentException.class,
                () -> new InviteGateSettings(true, List.of(), KEY, Duration.ofDays(7), 10, false));
        assertThrows(IllegalArgumentException.class,
                () -> new InviteGateSettings(true, List.of(CODE), "short", Duration.ofDays(7), 10, false));
        assertThrows(IllegalArgumentException.class,
                () -> new InviteGateSettings(true, List.of(CODE), KEY, Duration.ofDays(31), 10, false));
        assertThrows(IllegalArgumentException.class,
                () -> new InviteGateSettings(true, List.of(CODE), KEY, Duration.ofDays(7), 0, false));
        assertEquals(1, settings().codes().size());
    }

    @Test
    void signsAndVerifiesOnlyConfiguredCodes() {
        var service = new InviteGateService(settings(), Clock.fixed(NOW, ZoneOffset.UTC));
        assertNull(service.admit("wrong-code"));
        String cookie = service.admit("  " + CODE + "  ");
        assertNotNull(cookie);
        assertTrue(cookie.startsWith("v1."));
        assertEquals(NOW.plus(Duration.ofDays(7)).getEpochSecond(), service.expiresAt(requestWith(cookie)));
    }

    @Test
    void rejectsTamperedAndExpiredCookies() {
        var issued = new InviteGateService(settings(), Clock.fixed(NOW, ZoneOffset.UTC));
        String cookie = issued.admit(CODE);
        assertNotNull(cookie);
        assertEquals(0, issued.expiresAt(requestWith(cookie.substring(0, cookie.length() - 2) + "xx")));
        assertEquals(0, issued.expiresAt(requestWith("v1.123.not-a-signature")));

        var later = new InviteGateService(settings(), Clock.fixed(NOW.plus(Duration.ofDays(8)), ZoneOffset.UTC));
        assertEquals(0, later.expiresAt(requestWith(cookie)));
    }

    @Test
    void disabledGateNeverIssuesOrAcceptsAccess() {
        var service = new InviteGateService(
                new InviteGateSettings(false, List.of(), "", Duration.ofDays(7), 10, false),
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertNull(service.admit(CODE));
        assertEquals(0, service.expiresAt(requestWith("v1.anything")));
    }

    @Test
    void limitsAttemptsPerRemoteAddress() {
        var service = new InviteGateService(settings(), Clock.fixed(NOW, ZoneOffset.UTC));
        for (int attempt = 0; attempt < 10; attempt++) assertTrue(service.allowAttempt("10.0.0.1"));
        assertFalse(service.allowAttempt("10.0.0.1"));
        assertTrue(service.allowAttempt("10.0.0.2"));
    }
}
