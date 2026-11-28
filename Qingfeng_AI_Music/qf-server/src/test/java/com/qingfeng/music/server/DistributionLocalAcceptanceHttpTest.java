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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:release_acceptance_source_contract;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.distribution.enabled=false", "qingfeng.distribution.preview-enabled=false",
        "qingfeng.distribution.local-acceptance.enabled=true",
        "qingfeng.operations.enabled=true", "qingfeng.operations.local-admin.enabled=true", "server.address=127.0.0.1",
        "qingfeng.stripe.enabled=false", "qingfeng.paypal.enabled=false",
        "qingfeng.payment.inbox.scheduler-enabled=false", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import(DistributionLocalAcceptanceConfiguration.class)
class DistributionLocalAcceptanceHttpTest {
    private static final String ROOT = "/api/app/distribution-acceptance";
    private static final String ADMIN = "/api/admin/distribution";
    private static final String STAFF_PASSWORD = "local-distribution-test";
    private final ObjectMapper json = new ObjectMapper();
    @Autowired JdbcTemplate main;
    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @MockitoSpyBean MediaFileStore mediaFiles;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void staffPassword(DynamicPropertyRegistry registry) {
        String hash = new BCryptPasswordEncoder().encode(STAFF_PASSWORD);
        registry.add("qingfeng.operations.local-admin.password-hash", () -> hash);
    }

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

    @Test
    @Sql("classpath:db/operations/V1__editorial.sql")
    void staffFindsTheCreatorOrderAndPaymentAndCompletesIndependentPlatformDelivery() throws Exception {
        var owner = signIn();
        var staff = signInStaff();
        var work = works.create(owner.id(), new WorkApi.Draft("", "", "", "", "", "双平台发行验收"));
        var asset = media.importAudio(owner.id(), work.id(),
                new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        main.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        var created = ok(send(owner, "POST", ROOT + "/orders", Map.of(
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "qq"),
                "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.TERMS,
                "catalogRevision", 0)));
        String id = created.path("id").asString();
        String path = ROOT + "/orders/" + id;
        String detail = ADMIN + "/orders/" + id;
        var options = ok(send(owner, "GET", ROOT + "/payment-options?platforms=spotify,qq", null)).path("options");
        var card = java.util.stream.StreamSupport.stream(options.spliterator(), false)
                .filter(option -> "CARD".equals(option.path("method").asString())).findFirst().orElseThrow();
        var paid = ok(send(owner, "POST", path + "/checkout",
                Map.of("method", "CARD", "amountMinor", card.path("amountMinor").asLong()))).path("order");
        assertEquals(id, paid.path("id").asString());
        assertEquals("PAID", paid.path("payment").asString());
        assertEquals(401, send(new Browser(client(), "", ""), "GET", detail, null).statusCode());
        assertEquals(401, send(owner, "GET", detail, null).statusCode());
        var payments = ok(send(staff, "GET", ADMIN + "/payments?q=" + id, null));
        assertEquals(1, payments.size());
        assertEquals(id, payments.get(0).path("orderId").asString());
        assertEquals("STRIPE_CARD", payments.get(0).path("channel").asString());
        assertEquals("PAID", payments.get(0).path("status").asString());
        assertEquals("PAID_DRAFT", ok(send(staff, "GET", detail, null)).path("stage").asString());
        ok(send(staff, "GET", ADMIN + "/payment-todos", null));

        var submitted = submit(owner, path, paid, "初次提交");
        var queue = ok(send(staff, "GET", ADMIN + "/queue?q=" + id, null)).path("items");
        assertEquals(1, queue.size());
        assertEquals(id, queue.get(0).path("id").asString());
        var first = ok(send(staff, "GET", detail, null));
        assertEquals("初次提交", first.path("draft").path("title").asString());
        assertTrue(send(staff, "GET", first.path("audio").asString(), null).body().startsWith("RIFF"));
        var returned = ok(send(staff, "PUT", detail + "/review", Map.of(
                "revision", revision(submitted), "review", "NEEDS_CHANGES", "note", "请补充标题")));
        var visible = ok(send(owner, "GET", path, null));
        assertEquals("NEEDS_CHANGES", visible.path("review").asString());
        assertEquals("请补充标题", visible.path("reviewNote").asString());

        var resubmitted = submit(owner, path, returned, "已补充标题");
        var second = ok(send(staff, "GET", detail, null));
        assertEquals("已补充标题", second.path("draft").path("title").asString());
        var approved = ok(send(staff, "PUT", detail + "/review",
                Map.of("revision", revision(resubmitted), "review", "APPROVED")));
        var sent = ok(send(staff, "PUT", detail + "/platforms/spotify", Map.of(
                "revision", revision(approved), "progress", "DELIVERED", "recipient", "spotify@example.test",
                "receipt", "test-spotify-1")));
        var live = ok(send(staff, "PUT", detail + "/platforms/spotify", Map.of(
                "revision", revision(sent), "progress", "LIVE", "url", "https://example.test/spotify-release")));
        ok(send(staff, "PUT", detail + "/platforms/qq", Map.of(
                "revision", revision(live), "progress", "FAILED", "note", "测试渠道退回")));
        var finished = ok(send(owner, "GET", path, null));
        assertEquals(id, finished.path("id").asString());
        var progress = new java.util.HashMap<String, String>();
        finished.path("platforms").forEach(platform -> progress.put(platform.path("id").asString(), platform.path("progress").asString()));
        assertEquals(Map.of("spotify", "LIVE", "qq", "FAILED"), progress);
        var review = ok(send(staff, "GET", detail, null));
        assertEquals(5, review.path("history").size());
        assertEquals("本机验收管理员", review.path("history").get(0).path("operator").asString());
        assertEquals(1, ok(send(staff, "GET", ADMIN + "/failed-deliveries", null)).path("items").size());
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'distribution_%'", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_order", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_webhook_inbox", Integer.class));
    }

    private JsonNode submit(Browser owner, String path, JsonNode order, String title) throws Exception {
        var draft = new DistributionOrder.Draft(title, "测试艺人", "zh", "pop", "作词人", "作曲人", false, "",
                "测试申请人", "artist@example.test", "CN", "owned", "owned", "申请人", "申请人",
                List.of(), DistributionService.AUTHORIZATION, "undisclosed", false, Map.of());
        var saved = ok(send(owner, "PUT", path + "/draft", Map.of("revision", revision(order), "draft", draft)));
        var submitted = ok(send(owner, "POST", path + "/submit", Map.of("revision", revision(saved))));
        assertEquals("SUBMITTED", submitted.path("review").asString());
        return submitted;
    }

    private static long revision(JsonNode order) { return order.path("revision").asLong(); }

    private Browser signInStaff() throws Exception {
        String identity = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("urn:qingfeng:operations:local-idea\nadmin".getBytes(StandardCharsets.UTF_8)));
        main.update("""
                INSERT INTO ops_staff(id,identity_key,display_name,can_edit,can_publish,can_view_payments,can_review_distribution)
                VALUES (?,?,?,TRUE,TRUE,TRUE,TRUE)
                """, UUID.randomUUID().toString(), identity, "本机验收管理员");
        var browser = new Browser(client(), "", "");
        String path = "/api/admin/auth/local";
        var form = send(browser, "GET", path, null);
        assertEquals(200, form.statusCode());
        var field = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(form.body());
        assertTrue(field.find());
        String csrf = URLEncoder.encode(field.group(1), StandardCharsets.UTF_8);
        var response = browser.client().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=" + STAFF_PASSWORD + "&_csrf=" + csrf))
                .build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(302, response.statusCode());
        var session = ok(send(browser, "GET", "/api/admin/session", null));
        assertTrue(session.path("distributionAcceptance").asBoolean());
        return new Browser(browser.client(), session.path("csrfToken").asString(), "");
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
        if (!browser.csrf().isEmpty()) request.header(path.startsWith("/api/admin/") ? "X-CSRF-TOKEN" : "X-XSRF-TOKEN", browser.csrf());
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
