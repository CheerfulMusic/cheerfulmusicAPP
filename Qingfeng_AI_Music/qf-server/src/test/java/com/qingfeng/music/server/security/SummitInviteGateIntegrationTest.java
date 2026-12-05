package com.qingfeng.music.server.security;

import com.qingfeng.music.server.invite.LegacyInviteGateTestConfiguration;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:summit_invite_gate;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.invite-gate.codes=QF-SUMMIT-FIXTURE",
        "qingfeng.invite-gate.signing-key=summit-fixture-admission-signing-key-more-than-32-characters",
        "qingfeng.auth.logto.email-enabled=true",
        "qingfeng.summit.new-york.opens-at=2020-01-01T00:00:00",
        "qingfeng.summit.new-york.closes-at=2099-01-01T00:00:00"
})
@ActiveProfiles("test")
@Import({NativeAuthenticationIntegrationTest.Fixture.class, LegacyInviteGateTestConfiguration.class})
class SummitInviteGateIntegrationTest {
    private static final String QR_KEY = "summit-fixture-qr-key-for-isolated-integration-testing";
    private static final String INVITE_STATUS = "/api/public/invite/status";
    private static final String SCAN = "/api/public/summit/scan";
    private static final String CHECK_IN = "/api/app/summit/check-in";
    private static final String NATIVE_AUTH = "/api/public/auth/native";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate db;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("qingfeng.auth.logto.issuer", NativeAuthenticationIntegrationTest::issuer);
        registry.add("qingfeng.summit.new-york.qr-key", () -> QR_KEY);
    }

    @Test
    void onlyVerifiedScanAndSignedInParticipantCanPassInviteGate() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V62__summit_check_in.sql"))
                .execute(db.getDataSource());
        URI base = URI.create("http://127.0.0.1:" + port);
        var jar = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        var client = HttpClient.newBuilder().cookieHandler(jar).build();
        var initial = ok(get(client, base, INVITE_STATUS));
        assertTrue(initial.path("enabled").asBoolean());
        assertFalse(initial.path("admitted").asBoolean());
        var directory = get(client, base, "/api/public/summit/artists?preview=true");
        assertEquals(200, directory.statusCode(), directory.body());
        assertEquals("no-store", directory.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(8, JSON.readTree(directory.body()).path("pageSize").asInt());
        assertEquals(400, get(client, base, "/api/public/summit/artists?page=0").statusCode());
        assertEquals(400, get(client, base, "/api/public/summit/artists?page=100001").statusCode());
        String csrf = ok(get(client, base, "/api/public/csrf")).path("token").asText();
        assertFalse(csrf.isBlank());
        publicLoginKeepsCreationGated(client, base);
        assertEquals(403, post(client, base, SCAN, Map.of("key", QR_KEY), null).statusCode());
        var rejected = post(client, base, SCAN, Map.of("key", "wrong"), csrf);
        assertEquals("SUMMIT_INVALID_QR", JSON.readTree(rejected.body()).path("code").asText());
        publicLoginKeepsCreationGated(client, base);

        var fakeTicket = new HttpCookie("QF_SUMMIT_SCAN", "a".repeat(43));
        fakeTicket.setPath("/api");
        jar.getCookieStore().add(base, fakeTicket);
        publicLoginKeepsCreationGated(client, base);
        jar.getCookieStore().remove(base, fakeTicket);

        assertTrue(ok(post(client, base, SCAN, Map.of("key", QR_KEY), csrf)).path("accepted").asBoolean());
        assertFalse(ok(get(client, base, INVITE_STATUS)).path("admitted").asBoolean());
        assertTrue(ok(get(client, base, NATIVE_AUTH + "/status")).path("emailCodeEnabled").asBoolean());
        csrf = ok(get(client, base, "/api/public/csrf")).path("token").asText();
        requiresInvite(get(client, base, "/api/public/system/info"));
        requiresInvite(get(client, base, "/api/app/works"));

        ok(post(client, base, "/api/public/session", Map.of(), csrf));
        var anonymousCheckIn = post(client, base, CHECK_IN, Map.of(), csrf);
        assertEquals("SUMMIT_LOGIN_REQUIRED", JSON.readTree(anonymousCheckIn.body()).path("code").asText());
        String email = "summit-" + UUID.randomUUID() + "@example.test";
        ok(post(client, base, NATIVE_AUTH + "/code",
                Map.of("channel", "email", "identifier", email, "purpose", "sign-in"), csrf));
        assertTrue(ok(post(client, base, NATIVE_AUTH + "/email/sign-in",
                Map.of("email", email, "code", "123456"), csrf)).path("authenticated").asBoolean());
        requiresInvite(get(client, base, "/api/app/works"));
        assertTrue(ok(post(client, base, CHECK_IN, Map.of(), csrf)).path("qualified").asBoolean());
        assertTrue(ok(get(client, base, INVITE_STATUS)).path("admitted").asBoolean());
        assertTrue(jar.getCookieStore().getCookies().stream().noneMatch(c -> c.getName().equals("QF_BETA_ACCESS")));

        String work = UUID.randomUUID().toString();
        assertEquals(work, ok(post(client, base, "/api/app/summit/work",
                Map.of("requestId", work, "chinese", true), csrf)).path("id").asText());
        assertEquals("纽约 AI 峰会", ok(get(client, base, "/api/app/works/" + work)).path("occasion").asText());
        assertEquals(200, post(client, base, "/api/public/session/logout", Map.of(), csrf).statusCode());
        assertFalse(ok(get(client, base, INVITE_STATUS)).path("admitted").asBoolean());
        requiresInvite(get(client, base, "/api/app/works/" + work));
    }

    private void publicLoginKeepsCreationGated(HttpClient client, URI base) throws Exception {
        String token = ok(get(client, base, "/api/public/csrf")).path("token").asText();
        assertFalse(token.isBlank());
        assertFalse(ok(get(client, base, NATIVE_AUTH + "/status")).path("authenticated").asBoolean());
        ok(post(client, base, "/api/public/session", Map.of(), token));
        requiresInvite(get(client, base, "/api/app/works"));
    }

    private HttpResponse<String> get(HttpClient client, URI base, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(HttpClient client, URI base, String path, Map<String, ?> body, String csrf)
            throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json");
        if (csrf != null) request.header("X-XSRF-TOKEN", csrf);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private void requiresInvite(HttpResponse<String> response) throws Exception {
        assertEquals(403, response.statusCode(), response.body());
        assertEquals("INVITE_REQUIRED", JSON.readTree(response.body()).path("code").asText());
    }
}
