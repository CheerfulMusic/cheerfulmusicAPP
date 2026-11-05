package com.qingfeng.music.server.invite;

import java.net.*;
import java.net.http.*;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "qingfeng.invite-gate.enabled=true", "qingfeng.invite-gate.codes=QF-TEST-INVITATION-2026",
    "qingfeng.invite-gate.signing-key=test-only-private-signing-key-with-more-than-32-characters", "qingfeng.invite-gate.attempts-per-minute=100"
})
@ActiveProfiles("test")
class InviteGateIntegrationTest {
    @Value("${local.server.port}") int port;
    record Browser(HttpClient http, CookieManager cookies, String csrf) {}
    private HttpResponse<String> send(HttpClient client, String method, String path, String body, String csrf) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (csrf != null) builder.header("X-XSRF-TOKEN", csrf);
        if (body != null) builder.header("Content-Type", "application/json");
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    private String field(String json, String key) {
        var matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        assertTrue(matcher.find(), json); return matcher.group(1);
    }
    private Browser browser() throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        var http = HttpClient.newBuilder().cookieHandler(cookies).build();
        var response = send(http, "GET", "/api/public/invite/status", null, null);
        assertEquals(200, response.statusCode()); assertTrue(response.body().contains("\"admitted\":false"));
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
        assertFalse(response.body().contains("QF-TEST-INVITATION")); assertFalse(response.body().contains("signing-key"));
        return new Browser(http, cookies, field(response.body(), "csrfToken"));
    }
    private HttpResponse<String> enter(Browser browser) throws Exception { return send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\" qf-test-invitation-2026 \"}", browser.csrf()); }

    @Test void noInvitationBlocksAccountRecoveryGoogleGiftAndDirectMediaRequests() throws Exception {
        var browser = browser();
        for (String path : List.of("/api/public/system/info", "/api/public/csrf", "/api/public/auth/google/status", "/api/app/works", "/api/public/gifts/some-token", "/media/sample-love-v2.mp3")) {
            var response = send(browser.http(), "GET", path, null, null);
            assertEquals(403, response.statusCode(), path); assertTrue(response.body().contains("INVITE_REQUIRED"), response.body());
        }
        for (String path : List.of("/api/public/session", "/api/public/session/recover", "/api/public/auth/google/start")) {
            var response = send(browser.http(), "POST", path, "{}", browser.csrf());
            assertEquals(403, response.statusCode(), path); assertTrue(response.body().contains("INVITE_REQUIRED"));
        }
        assertEquals(200, send(browser.http(), "GET", "/actuator/health", null, null).statusCode());
        var callback = send(browser.http(), "GET", "/api/public/auth/google/callback?code=not-real&state=not-real", null, null);
        assertEquals(302, callback.statusCode()); assertEquals("/account", callback.headers().firstValue("location").orElseThrow());
    }
    @Test void invitationRequiresCsrfAndWrongCodeNeverCreatesAdmission() throws Exception {
        var browser = browser();
        assertEquals(403, send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\"QF-TEST-INVITATION-2026\"}", null).statusCode());
        var wrong = send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\"incorrect\"}", browser.csrf());
        assertEquals(403, wrong.statusCode()); assertTrue(wrong.body().contains("INVITE_INVALID"));
        assertFalse(wrong.headers().allValues("set-cookie").stream().anyMatch(cookie -> cookie.startsWith(InviteGateService.COOKIE + "=")));
        assertTrue(send(browser.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":false"));
    }
    @Test void admittedBrowserRemainsAdmittedAndStillNeedsItsOwnCreatorSession() throws Exception {
        var browser = browser(); var entered = enter(browser); assertEquals(200, entered.statusCode(), entered.body());
        String cookie = entered.headers().allValues("set-cookie").stream().filter(value -> value.startsWith(InviteGateService.COOKIE + "=")).findFirst().orElseThrow();
        assertTrue(cookie.contains("HttpOnly")); assertTrue(cookie.contains("SameSite=Lax")); assertTrue(cookie.contains("Path=/"));
        assertTrue(send(browser.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":true"));
        assertEquals(200, send(browser.http(), "GET", "/api/public/system/info", null, null).statusCode());
        assertEquals(401, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
        assertEquals(200, send(browser.http(), "POST", "/api/public/session", "{}", browser.csrf()).statusCode());
        assertEquals(200, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
        var another = browser(); assertTrue(send(another.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":false"));
        String creatorCookie = browser.cookies().getCookieStore().getCookies().stream().filter(value -> value.getName().equals("QF_SESSION")).findFirst().orElseThrow().getValue();
        var forged = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/app/works")).header("Cookie", "QF_SESSION=" + creatorCookie).build();
        var denied = HttpClient.newHttpClient().send(forged, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, denied.statusCode()); assertTrue(denied.body().contains("INVITE_REQUIRED"));
        browser.cookies().getCookieStore().getCookies().stream().filter(value -> value.getName().equals(InviteGateService.COOKIE)).forEach(value -> value.setValue("forged"));
        assertEquals(403, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
    }
    @Test void providerWebhooksAreNotMistakenForInteractiveVisitors() throws Exception {
        for (String path : List.of("/api/public/payments/airwallex/webhook", "/api/public/paypal/webhook"))
            assertFalse(send(HttpClient.newHttpClient(), "POST", path, "{}", null).body().contains("INVITE_REQUIRED"));
    }
}
