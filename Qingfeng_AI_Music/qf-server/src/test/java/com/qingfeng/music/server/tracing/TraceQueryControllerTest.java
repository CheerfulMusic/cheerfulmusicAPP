package com.qingfeng.music.server.tracing;

import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.TraceQueryController;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;

class TraceQueryControllerTest {
    private static final Instant NOW = Instant.parse("2026-11-29T08:00:00Z");
    private final TraceStore store = new TraceStore(true, 10, Clock.fixed(NOW, ZoneOffset.UTC));
    private final MockEnvironment env = new MockEnvironment();
    private final TraceQueryController api = new TraceQueryController(store, env);
    private void login(String id) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new CreatorPrincipal(id), null, List.of()));
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    @Test void accessRequiresExplicitDedicatedWhitelistAndNoCache() {
        login("viewer");
        assertEquals(403, api.list(1, 20, "", "", null, 0, null, null).getStatusCode().value());
        env.setProperty("qingfeng.tracing.viewer-enabled", "true");
        assertEquals(403, api.list(1, 20, "", "", null, 0, null, null).getStatusCode().value());
        env.setProperty("qingfeng.tracing.viewer-creator-ids", "viewer");
        var response = api.list(1, 20, "", "", null, 0, null, null);
        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getHeaders().getCacheControl().contains("no-store"));
    }
    @Test void consentTokenIsBoundToPrincipalAndRevoked() {
        login("user");
        var response = api.grant();
        String token = (String) response.getBody().get("token");
        assertEquals(true, api.consent(token).getBody().get("authorized"));
        login("other");
        assertEquals(false, api.consent(token).getBody().get("authorized"));
        login("user");
        assertEquals(true, api.withdraw().getBody().get("deleted"));
        assertEquals(false, api.consent(token).getBody().get("authorized"));
        assertEquals(false, api.consent(null).getBody().get("authorized"));
    }
    @Test void unavailableStoreNeverClaimsConsentSucceeded() {
        login("user");
        var disabled = new TraceQueryController(new TraceStore(false, 10), env);
        assertEquals(503, disabled.grant().getStatusCode().value());
    }
    @Test void validatesListFiltersAndTraceId() {
        login("viewer");
        env.setProperty("qingfeng.tracing.viewer-enabled", "true");
        env.setProperty("qingfeng.tracing.viewer-creator-ids", "viewer");
        assertEquals(400, api.list(1, 101, "", "", null, 0, null, null).getStatusCode().value());
        assertEquals(400, api.list(1, 20, "", "", null, 0, "bad", null).getStatusCode().value());
        assertEquals(400, api.detail("../invalid").getStatusCode().value());
        assertEquals(404, api.detail("missing").getStatusCode().value());
    }
    @Test void listsAndFiltersConsentedRequestsThenDeletesThem() {
        login("user");
        String token = (String) api.grant().getBody().get("token");
        long generation = store.authorize("user", token);
        store.add(new TraceRecord("trace-1", "user", "GET", "/api/items", 200,
                Instant.parse("2026-11-28T12:00:00Z"), 70, List.of()), generation);
        store.add(new TraceRecord("trace-2", "user", "POST", "/api/orders", 500,
                Instant.parse("2026-11-29T01:00:00Z"), 100, List.of()), generation);
        login("viewer");
        env.setProperty("qingfeng.tracing.viewer-enabled", "true");
        env.setProperty("qingfeng.tracing.viewer-creator-ids", "viewer");
        var filtered = api.list(1, 20, "user", "orders", 500, 100, "2026-11-29", "2026-11-29");
        assertEquals(1, filtered.getBody().get("total"));
        assertEquals(200, api.detail("trace-2").getStatusCode().value());
        login("user"); api.withdraw();
        login("viewer");
        assertEquals(0, api.list(1, 20, "", "", null, 0, null, null).getBody().get("total"));
        assertEquals(404, api.detail("trace-2").getStatusCode().value());
    }
    @Test void asyncChildrenAppearOnlyInTheirParentDetail() {
        login("user"); String token=(String) api.grant().getBody().get("token"); long generation=store.authorize("user",token);
        store.add(new TraceRecord("root", "user", "POST", "/api/items", 200, NOW, 30, List.of()), generation);
        store.add(new TraceRecord("child", "user", "ASYNC", "quick-creation/advance", 0, NOW, 50, List.of(), "root"), generation);
        login("viewer"); env.setProperty("qingfeng.tracing.viewer-enabled", "true"); env.setProperty("qingfeng.tracing.viewer-creator-ids", "viewer");
        assertEquals(1, api.list(1,20,"","",null,0,null,null).getBody().get("total"));
        assertEquals(1, ((List<?>)api.detail("root").getBody().get("children")).size());
    }
}
