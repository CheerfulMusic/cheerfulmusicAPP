package com.qingfeng.music.server;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.preview.DistributionLocalAcceptanceConfiguration;
import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:release_acceptance_source_contract;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.distribution.enabled=false", "qingfeng.distribution.preview-enabled=false",
        "qingfeng.stripe.enabled=false", "qingfeng.paypal.enabled=false",
        "qingfeng.payment.inbox.scheduler-enabled=false", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import(DistributionLocalAcceptanceConfiguration.class)
class DistributionLocalAcceptanceHttpTest {
    private static final String ROOT = "/api/app/distribution-acceptance";
    private final ObjectMapper json = new ObjectMapper();
    @Autowired JdbcTemplate main;
    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @MockitoSpyBean MediaFileStore mediaFiles;
    @Value("${local.server.port}") int port;

    @Test void normalStartupEnablesAcceptanceOnlyWhenRequestedOnLoopback() {
        try (var application = new GenericApplicationContext()) {
            var environment = new MockEnvironment().withProperty("server.address", "127.0.0.1")
                    .withProperty("qingfeng.distribution.enabled", "true");
            environment.setDefaultProfiles("mysql");
            application.setEnvironment(environment);
            LocalReleaseAcceptance.configure(application);
            assertEquals(0, application.getBeanDefinitionCount());

            environment.setProperty(LocalReleaseAcceptance.ENABLED, "true");
            environment.setProperty("server.address", "0.0.0.0");
            assertThrows(IllegalStateException.class, () -> LocalReleaseAcceptance.configure(application));

            environment.setProperty("server.address", "127.0.0.1");
            LocalReleaseAcceptance.configure(application);
            assertEquals(DistributionLocalAcceptanceConfiguration.class.getName(),
                    application.getBeanDefinition(application.getBeanDefinitionNames()[0]).getBeanClassName());
            assertEquals("false", environment.getProperty("qingfeng.distribution.enabled"));
            assertEquals("false", environment.getProperty("spring.flyway.enabled"));
        }
    }

    @Test void settlesAndSubmitsOwnedRecordingWithoutWritingReleaseDataToTheAccountDatabase() throws Exception {
        var owner = signIn();
        var other = signIn();
        assertTrue(ok(send(owner, "GET", ROOT + "/status", null)).path("localAcceptance").asBoolean());
        assertEquals(401, send(new Browser(client(), "", ""), "GET", ROOT + "/status", null).statusCode());
        assertEquals(404, send(owner, "GET", "/api/app/distribution/catalog", null).statusCode());

        var work = works.create(owner.id(), new WorkApi.Draft("", "", "", "", "", "录音验收"));
        var asset = media.importAudio(owner.id(), work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        main.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        org.mockito.Mockito.clearInvocations(mediaFiles);
        assertTrue(send(owner, "GET", ROOT + "/songs", null).body().contains(asset.id()));
        assertFalse(send(other, "GET", ROOT + "/songs", null).body().contains(asset.id()));
        var options = ok(send(owner, "GET", ROOT + "/payment-options?platforms=spotify,qq", null)).path("options");
        assertEquals(4, options.size());
        var cent = ok(send(owner, "GET", ROOT + "/payment-options?platforms=apple", null)).path("options");
        assertEquals(1, cent.get(1).path("amountMinor").asInt());
        for (var option : options) {
            var spec = Map.of("workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "qq"),
                    "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.TERMS, "catalogRevision", 0);
            var created = ok(send(owner, "POST", ROOT + "/orders", spec));
            String id = created.path("id").asString();
            String path = ROOT + "/orders/" + id;
            assertEquals(id, ok(send(owner, "POST", ROOT + "/orders", spec)).path("id").asString());
            assertEquals(404, send(other, "GET", path, null).statusCode());
            assertEquals(409, send(owner, "POST", path + "/submit", Map.of("revision", 0)).statusCode());

            String method = option.path("method").asString();
            long total = option.path("amountMinor").asLong();
            assertEquals(409, send(owner, "POST", path + "/checkout", Map.of("method", method, "amountMinor", total + 1)).statusCode());
            assertEquals(409, send(owner, "POST", path + "/simulate-payment", null).statusCode());
            assertEquals("PENDING", ok(send(owner, "GET", path, null)).path("payment").asString());

            var choice = Map.of("method", method, "amountMinor", total);
            var paid = ok(send(owner, "POST", path + "/checkout", choice));
            assertEquals("PAID", paid.path("order").path("payment").asString());
            assertEquals(id, paid.path("order").path("id").asString());
            assertEquals(asset.id(), paid.path("order").path("recording").path("assetId").asString());
            assertEquals(2, paid.path("order").path("events").size());
            assertEquals(method, paid.path("attempt").path("actualMethod").asString());
            assertTrue(paid.path("checkoutUrl").isNull());
            assertEquals(paid, ok(send(owner, "POST", path + "/checkout", choice)));

            var draft = new DistributionOrder.Draft("录音验收", "测试艺人", "zh", "pop", "作词人", "作曲人", false, "",
                    "测试申请人", "artist@example.com", "CN", "owned", "owned", "申请人", "申请人",
                    List.of(), DistributionService.AUTHORIZATION, "undisclosed", false, Map.of());
            long revision = paid.path("order").path("revision").asLong();
            var saved = ok(send(owner, "PUT", path + "/draft", Map.of("revision", revision, "draft", draft)));
            assertEquals("SUBMITTED", ok(send(owner, "POST", path + "/submit", Map.of("revision", saved.path("revision").asLong())))
                    .path("review").asString());
            assertEquals("SUBMITTED", ok(send(owner, "GET", path, null)).path("review").asString());
        }
        assertEquals(4, ok(send(owner, "GET", ROOT + "/orders", null)).size());
        assertEquals(0, ok(send(other, "GET", ROOT + "/orders", null)).size());
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'distribution_%'", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_webhook_inbox", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_order", Integer.class));
        org.mockito.Mockito.verify(mediaFiles, org.mockito.Mockito.never()).exists(org.mockito.ArgumentMatchers.anyString());
    }

    private Browser signIn() throws Exception {
        var client = client();
        String csrf = ok(send(new Browser(client, "", ""), "GET", "/api/public/csrf", null)).path("token").asString();
        String owner = ok(send(new Browser(client, csrf, ""), "POST", "/api/public/session", Map.of())).path("creatorId").asString();
        return new Browser(client, csrf, owner);
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private HttpResponse<String> send(Browser browser, String method, String path, Object payload) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Accept", "application/json");
        if (!browser.csrf().isEmpty()) request.header("X-XSRF-TOKEN", browser.csrf());
        if (payload != null) request.header("Content-Type", "application/json");
        var body = payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return browser.client().send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    private record Browser(HttpClient client, String csrf, String id) {}
}
