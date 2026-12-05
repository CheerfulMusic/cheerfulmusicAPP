package com.qingfeng.music.server.invite;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:public_without_invite;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.invite-gate.enabled=true"
})
@ActiveProfiles("test")
class InviteGateDisabledIntegrationTest {
    @Value("${local.server.port}") int port;

    @Test void retiredDeploymentSettingsCannotGateOrdinaryAccess() throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        var http = HttpClient.newBuilder().cookieHandler(cookies).build();
        var response = HttpResponse.BodyHandlers.ofString();
        var status = http.send(request("/api/public/invite/status").build(), response);
        assertEquals(200, status.statusCode(), status.body());
        var invitation = new ObjectMapper().readTree(status.body());
        assertFalse(invitation.path("enabled").asBoolean(true));
        assertTrue(invitation.path("admitted").asBoolean());
        String csrf = invitation.path("csrfToken").asText();
        assertFalse(csrf.isBlank());

        assertEquals(200, http.send(request("/api/public/system/info").build(), response).statusCode());
        assertEquals(200, http.send(request("/api/public/auth/native/status").build(), response).statusCode());
        assertEquals(401, http.send(request("/api/app/works").build(), response).statusCode());

        var sessionWithoutCsrf = http.send(request("/api/public/session")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), response);
        assertEquals(403, sessionWithoutCsrf.statusCode());
        var session = http.send(request("/api/public/session").header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), response);
        assertEquals(200, session.statusCode(), session.body());
        assertTrue(new ObjectMapper().readTree(session.body()).path("creatorId").isString());
        assertFalse(cookies.getCookieStore().getCookies().stream()
                .anyMatch(cookie -> cookie.getName().equals(InviteGateService.COOKIE)));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }
}
