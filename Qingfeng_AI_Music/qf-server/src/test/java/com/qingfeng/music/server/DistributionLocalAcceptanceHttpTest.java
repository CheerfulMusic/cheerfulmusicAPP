package com.qingfeng.music.server;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.server.payment.DistributionLocalAcceptance;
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
import java.util.zip.ZipInputStream;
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
    @Autowired LyricsApi lyrics;
    @Autowired MediaApi media;
    @Autowired DistributionLocalAcceptance acceptance;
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

        var work = works.create(owner.id(), new WorkApi.Draft("", "", "创作简介", "", "", ""));
        var asset = media.importAudio(owner.id(), work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        var lyricRevision = lyrics.save(owner.id(), work.id(), work.version(), "录音验收", "测试歌词");
        String task = UUID.randomUUID().toString();
        main.update("""
                INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,
                                            created_at,updated_at,next_attempt_at)
                VALUES(?,?,?,?,?,?,?,'','test','SUCCEEDED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, task, work.id(), lyricRevision.id(), work.version(), task, lyricRevision.title(), lyricRevision.lyrics());
        main.update("UPDATE media_asset SET origin='GENERATED',generation_task_id=? WHERE id=?", task, asset.id());
        org.mockito.Mockito.clearInvocations(mediaFiles);
        var recording = ok(send(owner, "GET", ROOT + "/songs", null)).path("recordings").get(0);
        assertEquals(asset.id(), recording.path("assetId").asString());
        assertEquals(lyricRevision.title(), recording.path("title").asString());
        assertFalse(send(other, "GET", ROOT + "/songs", null).body().contains(asset.id()));
        var options = ok(send(owner, "GET", ROOT + "/payment-options?platforms=spotify,qq", null)).path("options");
        assertEquals(4, options.size());
        var cent = ok(send(owner, "GET", ROOT + "/payment-options?platforms=apple", null)).path("options");
        assertEquals(1, cent.get(1).path("amountMinor").asInt());
        for (var option : options) {
            var spec = Map.of("workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "qq"),
                    "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.TERMS, "catalogRevision", 0);
            var created = ok(send(owner, "POST", ROOT + "/orders", spec));
            assertEquals(lyricRevision.title(), created.path("recording").path("title").asString());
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
                    List.of(), DistributionService.AUTHORIZATION, "male", false, Map.of());
            long revision = paid.path("order").path("revision").asLong();
            revision = revision(ok(DistributionArtworkFixture.upload(owner.client(), URI.create("http://127.0.0.1:" + port + path), revision, owner.csrf())));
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
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "qq", "apple"),
                "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.TERMS,
                "catalogRevision", 0)));
        String id = created.path("id").asString();
        String path = ROOT + "/orders/" + id;
        String detail = ADMIN + "/orders/" + id;
        var options = ok(send(owner, "GET", ROOT + "/payment-options?platforms=spotify,qq,apple", null)).path("options");
        var card = java.util.stream.StreamSupport.stream(options.spliterator(), false)
                .filter(option -> "CARD".equals(option.path("method").asString())).findFirst().orElseThrow();
        var firstAttempt = acceptance.attempts().checkout(owner.id(), id, "CARD", card.path("amountMinor").asLong()).attempt();
        assertEquals("EXPIRED", ok(send(owner, "POST", path + "/checkout/close",
                Map.of("attemptId", firstAttempt.id()))).path("attempt").path("status").asString());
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

        var originalEvidence = uploadEvidence(owner, path, paid, "original");
        var submitted = submit(owner, path, originalEvidence, "初次提交");
        var queue = ok(send(staff, "GET", ADMIN + "/queue?q=" + id, null)).path("items");
        assertEquals(1, queue.size());
        assertEquals(id, queue.get(0).path("id").asString());
        var first = ok(send(staff, "GET", detail, null));
        assertEquals("初次提交", first.path("draft").path("title").asString());
        assertTrue(send(staff, "GET", first.path("audio").asString(), null).body().startsWith("RIFF"));
        assertEquals(400, send(staff, "PUT", detail + "/review", Map.of(
                "revision", revision(submitted), "review", "APPROVED")).statusCode());
        assertEquals(400, send(staff, "PUT", detail + "/review", Map.of(
                "revision", revision(submitted), "review", "NEEDS_CHANGES", "note", "请补充标题")).statusCode());
        var returned = ok(send(staff, "PUT", detail + "/review", Map.of(
                "revision", revision(submitted), "review", "NEEDS_CHANGES", "note", "请补充标题",
                "returnReasons", List.of("METADATA", "RIGHTS"), "checks", List.of("AUDIO"),
                "internalNote", "内部：核对版权说明")));
        var lastReview = returned.path("history").get(0).path("details");
        assertEquals("内部：核对版权说明", lastReview.path("internalNote").asString());
        assertEquals(2, lastReview.path("returnReasons").size());
        var visible = ok(send(owner, "GET", path, null));
        assertEquals("NEEDS_CHANGES", visible.path("review").asString());
        assertEquals("请补充标题", visible.path("reviewNote").asString());
        assertFalse(visible.toString().contains("核对版权说明"));

        var newEvidence = uploadEvidence(owner, path, returned, "replacement");
        var resubmitted = submit(owner, path, newEvidence, "已补充标题");
        var second = ok(send(staff, "GET", detail, null));
        assertEquals("已补充标题", second.path("draft").path("title").asString());
        var comparison = second.path("comparison");
        assertEquals(revision(submitted), comparison.path("previousRevision").asLong());
        assertEquals("初次提交", comparison.path("previousDraft").path("title").asString());
        assertTrue(comparison.path("evidenceChanged").asBoolean());
        assertFalse(comparison.path("coverChanged").asBoolean());
        long submission = second.path("submissionRevision").asLong();
        String previousEvidence = detail + "/comparison/files/EVIDENCE?submission=" + submission;
        assertTrue(send(staff, "GET", previousEvidence, null).body().contains("original"));
        assertEquals(401, send(owner, "GET", previousEvidence, null).statusCode());
        var approved = ok(send(staff, "PUT", detail + "/review",
                Map.of("revision", revision(resubmitted), "review", "APPROVED",
                        "checks", List.of("AUDIO", "COVER", "CREDITS", "RIGHTS", "AI_DISCLOSURE"))));
        approved = confirmArtwork(staff, detail, approved, submission);
        String spotify = detail + "/platforms/spotify";
        var mail = ok(send(staff, "GET", spotify + "/mail-draft?submission=" + submission, null));
        assertTrue(mail.path("subject").asString().contains("Spotify"));
        assertTrue(mail.path("body").asString().contains("已补充标题"));
        assertEquals(409, send(staff, "GET", spotify + "/mail-draft?submission=" + revision(submitted), null).statusCode());
        String archive = spotify + "/package?submission=" + submission;
        assertEquals(401, send(owner, "GET", archive, null).statusCode());
        var files = archive(staff, archive);
        assertTrue(files.get("release-audio.wav").startsWith("RIFF"));
        assertEquals("spotify", json.readTree(files.get("metadata.json")).path("platform").asString());
        assertFalse(files.get("metadata.json").contains("artist@example.test"));
        assertFalse(files.containsKey("release-evidence.pdf"));
        assertTrue(archive(staff, archive + "&includeEvidence=true").get("release-evidence.pdf").contains("replacement"));

        var sent = ok(send(staff, "PUT", detail + "/platforms/spotify", Map.of(
                "revision", revision(approved), "progress", "DELIVERED", "recipient", "spotify@example.test",
                "receipt", "test-spotify-1")));
        var receipt = ok(send(staff, "PUT", spotify + "/receipt", Map.of(
                "revision", revision(sent), "receipt", "platform-ack-2", "internalNote", "内部回执备注")));
        assertEquals("RECEIPT", receipt.path("history").get(0).path("type").asString());
        assertEquals("platform-ack-2", receipt.path("history").get(0).path("receipt").asString());
        assertFalse(ok(send(owner, "GET", path, null)).toString().contains("platform-ack-2"));
        var live = ok(send(staff, "PUT", detail + "/platforms/spotify", Map.of(
                "revision", revision(receipt), "progress", "LIVE", "url", "https://example.test/spotify-release")));
        var failed = ok(send(staff, "PUT", detail + "/platforms/qq", Map.of(
                "revision", revision(live), "progress", "FAILED", "note", "测试渠道退回",
                "failure", "PLATFORM_REJECTED", "internalNote", "内部失败分类")));
        assertEquals("PLATFORM_REJECTED", failed.path("history").get(0).path("details").path("failure").asString());
        var finished = ok(send(owner, "GET", path, null));
        assertEquals(id, finished.path("id").asString());
        var progress = new java.util.HashMap<String, String>();
        finished.path("platforms").forEach(platform -> progress.put(platform.path("id").asString(), platform.path("progress").asString()));
        assertEquals(Map.of("spotify", "LIVE", "qq", "FAILED", "apple", "CHECKING"), progress);
        var review = ok(send(staff, "GET", detail, null));
        assertEquals(7, review.path("history").size());
        assertEquals("本机验收管理员", review.path("history").get(0).path("operator").asString());
        assertEquals(1, ok(send(staff, "GET", ADMIN + "/failed-deliveries", null)).path("items").size());
        var retry = ok(send(staff, "PUT", detail + "/platforms/qq", Map.of(
                "revision", revision(failed), "progress", "CHECKING", "internalNote", "内部：重试说明")));
        assertEquals("CHECKING", retry.path("history").get(0).path("type").asString());
        assertEquals("内部：重试说明", retry.path("history").get(0).path("details").path("internalNote").asString());
        assertEquals(0, ok(send(staff, "GET", ADMIN + "/failed-deliveries", null)).path("items").size());
        String finance = ADMIN + "/payments/" + id;
        var financial = ok(send(staff, "GET", finance, null));
        assertEquals(2, financial.path("attempts").size());
        assertTrue(financial.path("attempts").toString().contains("CHECKOUT_EXPIRED"));
        assertTrue(financial.path("checks").toString().contains("WEBHOOK"));
        assertTrue(financial.path("checks").toString().contains("EXPIRED"));
        var refund = ok(send(staff, "POST", finance + "/refunds", Map.of("platform", "qq", "reason", "测试渠道未完成")))
                .path("requests").get(0);
        String refundPath = finance + "/refunds/" + refund.path("id").asString();
        assertEquals(card.path("platformAmounts").path("qq").asLong(), refund.path("amountMinor").asLong());
        assertEquals(409, send(staff, "POST", finance + "/refunds", Map.of("platform", "qq", "reason", "重复申请")).statusCode());
        assertEquals(409, send(staff, "PUT", refundPath + "/receipt", Map.of("simulate", true)).statusCode());
        ok(send(staff, "PUT", refundPath + "/review", Map.of("approve", true, "note", "本地逐渠道金额已复核")));
        assertEquals(409, send(staff, "PUT", refundPath + "/receipt", Map.of("receiptId", "re_unknown_fixture")).statusCode());
        var confirmed = ok(send(staff, "PUT", refundPath + "/receipt", Map.of("simulate", true)));
        assertEquals("CONFIRMED", confirmed.path("requests").get(0).path("status").asString());
        assertEquals(refund.path("amountMinor").asLong(), confirmed.path("refundedMinor").asLong());
        assertEquals(0, confirmed.path("unallocatedMinor").asLong());
        assertEquals(1, ok(send(staff, "PUT", refundPath + "/receipt", Map.of("simulate", true))).path("receipts").size());
        var partial = ok(send(staff, "GET", detail, null));
        assertEquals("PARTIALLY_REFUNDED", partial.path("payment").asString());
        assertTrue(partial.path("fundsForDelivery").asBoolean());
        assertEquals(400, send(staff, "PUT", detail + "/platforms/qq", Map.of(
                "revision", revision(partial), "progress", "DELIVERED", "recipient", "qq@example.test")).statusCode());
        var remaining = ok(send(staff, "PUT", detail + "/platforms/apple", Map.of(
                "revision", revision(partial), "progress", "DELIVERED", "recipient", "apple@example.test")));
        var states = new java.util.HashMap<String, JsonNode>();
        remaining.path("platforms").forEach(row -> states.put(row.path("id").asString(), row));
        assertEquals("LIVE", states.get("spotify").path("progress").asString());
        assertEquals("https://example.test/spotify-release", states.get("spotify").path("url").asString());
        assertTrue(states.get("qq").path("refunded").asBoolean());
        assertEquals("DELIVERED", states.get("apple").path("progress").asString());

        var paypalOrder = ok(send(owner, "POST", ROOT + "/orders", Map.of(
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify"),
                "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.TERMS, "catalogRevision", 0)));
        String paypalId = paypalOrder.path("id").asString();
        var paypalOptions = ok(send(owner, "GET", ROOT + "/payment-options?platforms=spotify", null)).path("options");
        var paypalOption = java.util.stream.StreamSupport.stream(paypalOptions.spliterator(), false)
                .filter(option -> "PAYPAL".equals(option.path("method").asString())).findFirst().orElseThrow();
        ok(send(owner, "POST", ROOT + "/orders/" + paypalId + "/checkout",
                Map.of("method", "PAYPAL", "amountMinor", paypalOption.path("amountMinor").asLong())));
        String paypalFinance = ADMIN + "/payments/" + paypalId;
        var paypalRequest = ok(send(staff, "POST", paypalFinance + "/refunds", Map.of("platform", "spotify", "reason", "PayPal 回执验收")))
                .path("requests").get(0);
        String paypalRefund = paypalFinance + "/refunds/" + paypalRequest.path("id").asString();
        ok(send(staff, "PUT", paypalRefund + "/review", Map.of("approve", true, "note", "复核通过")));
        var paypalConfirmed = ok(send(staff, "PUT", paypalRefund + "/receipt", Map.of("simulate", true)));
        assertEquals("REFUNDED", paypalConfirmed.path("refundStatus").asString());
        assertEquals("PAYPAL_SANDBOX", paypalConfirmed.path("receipts").get(0).path("provider").asString());
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'distribution_%'", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_order", Integer.class));
        assertEquals(0, main.queryForObject("SELECT COUNT(*) FROM payment_webhook_inbox", Integer.class));
    }

    private JsonNode submit(Browser owner, String path, JsonNode order, String title) throws Exception {
        order = ok(DistributionArtworkFixture.upload(owner.client(), URI.create("http://127.0.0.1:" + port + path), revision(order), owner.csrf()));
        var draft = new DistributionOrder.Draft(title, "测试艺人", "zh", "pop", "作词人", "作曲人", false, "",
                "测试申请人", "artist@example.test", "CN", "owned", "owned", "申请人", "申请人",
                List.of(), DistributionService.AUTHORIZATION, "male", false, Map.of());
        var saved = ok(send(owner, "PUT", path + "/draft", Map.of("revision", revision(order), "draft", draft)));
        var submitted = ok(send(owner, "POST", path + "/submit", Map.of("revision", revision(saved))));
        assertEquals("SUBMITTED", submitted.path("review").asString());
        return submitted;
    }

    private JsonNode confirmArtwork(Browser staff, String path, JsonNode order, long submission) throws Exception {
        String url = "http://127.0.0.1:" + port + path + "/artwork?revision=" + revision(order)
                + "&submission=" + submission + "&rights=owned&ai=false";
        String boundary = "artwork-fixture";
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"source\"\r\n\r\n"
                + "SUBMITTED_CROP\r\n--" + boundary + "--\r\n";
        var request = HttpRequest.newBuilder(URI.create(url)).header("X-CSRF-TOKEN", staff.csrf())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return ok(staff.client().send(request, HttpResponse.BodyHandlers.ofString()));
    }

    private static long revision(JsonNode order) { return order.path("revision").asLong(); }

    private JsonNode uploadEvidence(Browser browser, String path, JsonNode order, String mark) throws Exception {
        String boundary = "dist-evidence-fixture";
        String data = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"evidence.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n%PDF-1.4 " + mark + "\r\n--" + boundary + "--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path + "/files/EVIDENCE?revision=" + revision(order)))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-XSRF-TOKEN", browser.csrf()).POST(HttpRequest.BodyPublishers.ofString(data)).build();
        return ok(browser.client().send(request, HttpResponse.BodyHandlers.ofString()));
    }

    private Map<String, String> archive(Browser staff, String path) throws Exception {
        var response = staff.client().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Disposition").orElseThrow().contains(".zip"));
        Map<String, String> files = new java.util.HashMap<>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.body()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }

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
