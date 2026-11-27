package com.qingfeng.music.server;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "qingfeng.tracing.enabled=true", "qingfeng.tracing.viewer-enabled=true",
        "qingfeng.invite-gate.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:trace_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class TraceHttpIntegrationTest {
    @Value("${local.server.port}") int port;
    @Autowired ConfigurableEnvironment environment;
    private final ObjectMapper json = new ObjectMapper();
    private HttpResponse<String> call(HttpClient http, String method, String path, String csrf, String consent) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (csrf != null) builder.header("X-XSRF-TOKEN", csrf);
        if (consent != null) builder.header("X-QF-Diagnostic-Consent", consent);
        if (method.equals("POST")) builder.header("Content-Type", "application/json");
        return http.send(builder.method(method, method.equals("POST") ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
    @Test void consentRequestSqlInspectAndRevoke() throws Exception {
        var http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String csrf = json.readTree(call(http, "GET", "/api/public/csrf", null, null).body()).path("token").asText();
        var session = call(http, "POST", "/api/public/session", csrf, null);
        assertEquals(200, session.statusCode(), session.body());
        String id = json.readTree(session.body()).path("creatorId").asText();
        assertFalse(id.isBlank());
        assertEquals(403, call(http, "GET", "/api/app/analytics/traces", null, null).statusCode());
        environment.getPropertySources().addFirst(new MapPropertySource("trace-test-viewer", Map.of("qingfeng.tracing.viewer-creator-ids", id)));
        assertEquals(403, call(http, "POST", "/api/app/analytics/trace-consent", null, null).statusCode());
        var grant = call(http, "POST", "/api/app/analytics/trace-consent", csrf, null);
        assertEquals(200, grant.statusCode(), grant.body());
        String token = json.readTree(grant.body()).path("token").asText();
        assertFalse(token.isBlank());
        var target = call(http, "GET", "/api/app/works", null, token);
        assertEquals(200, target.statusCode(), target.body());
        var list = call(http, "GET", "/api/app/analytics/traces", null, null);
        assertEquals(200, list.statusCode(), list.body());
        var entries = json.readTree(list.body()).path("traces");
        assertTrue(entries.isArray() && entries.size() > 0, list.body());
        String traceId = entries.get(0).path("traceId").asText();
        var detail = call(http, "GET", "/api/app/analytics/traces/" + traceId, null, null);
        assertEquals(200, detail.statusCode(), detail.body());
        assertTrue(detail.body().contains("SQL"), detail.body());
        assertEquals(200, call(http, "DELETE", "/api/app/analytics/trace-consent", csrf, null).statusCode());
        assertTrue(call(http, "GET", "/api/app/analytics/trace-consent", null, token).body().contains("false"));
        assertEquals(404, call(http, "GET", "/api/app/analytics/traces/" + traceId, null, null).statusCode());
        call(http, "GET", "/api/app/works", null, token);
        assertEquals(0, json.readTree(call(http, "GET", "/api/app/analytics/traces", null, null).body()).path("total").asInt());
    }
}
