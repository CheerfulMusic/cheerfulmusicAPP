package com.qingfeng.music.server.payment;

import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.operations.OperationsPreviewFixture;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:formal_distribution_contract;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.operations.enabled=true", "qingfeng.distribution.enabled=true", "qingfeng.distribution.financial-events-enabled=true",
        "qingfeng.distribution.accepting-new-payments=true", "qingfeng.distribution.prices=spotify=5000,apple=7500",
        "qingfeng.distribution.payment-terms-version=release-terms-v1", "qingfeng.distribution.authorization-version=release-rights-v1",
        "qingfeng.distribution.payment-terms-url=https://example.test/release-terms",
        "qingfeng.distribution.authorization-url=https://example.test/release-rights",
        "qingfeng.stripe.enabled=true", "qingfeng.stripe.environment=sandbox",
        "qingfeng.stripe.account-id=acct_distribution123456", "qingfeng.stripe.api-key=sk_test_isolated_distribution",
        "qingfeng.stripe.webhook-secret=whsec_isolated_distribution",
        "qingfeng.payment.inbox.scheduler-enabled=false", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import({OperationsPreviewFixture.class, DistributionPaymentHttpTest.Fixture.class})
class DistributionPaymentHttpTest {
    private static final String ORDERS = "/api/app/distribution/orders";
    private static final String ADMIN = "/api/admin/distribution/payments";
    private static final String ACCOUNT = "acct_distribution123456";
    private static final String SECRET = "whsec_isolated_distribution";
    private final ObjectMapper json = new ObjectMapper();

    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired JdbcTemplate db;
    @Autowired StripeFixture stripe;
    @Autowired DistributionPayments payments;
    @MockitoSpyBean StripePaymentService settlement;
    @Value("${local.server.port}") int port;

    @BeforeEach void enableIsolatedInbox() {
        // The existing credit ledger cutover is a separate MySQL contract. Here the signed
        // callback, durable inbox and distribution tables use the isolated H2 connection.
        doReturn(true).when(settlement).schemaReady();
    }

    @Test void checkoutAndSignedCallbacksKeepPaymentAndRefundsOnTheSameApplication() throws Exception {
        var creator = creator(true);
        var another = creator(true);
        String orderId = create(creator);
        String secondOrder = create(creator);
        String order = ORDERS + "/" + orderId;
        var staff = loginStaff();
        assertEquals(401, send(creator.http(), "GET", ADMIN, null, null, null).statusCode());
        assertEquals(401, send(browser(), "GET", ADMIN, null, null, null).statusCode());
        assertEquals(404, send(another.http(), "POST", order + "/checkout", null, "X-XSRF-TOKEN", another.csrf()).statusCode());
        assertEquals(409, post(creator, order + "/simulate-payment", null).statusCode());
        var paymentRow = payment(staff, orderId);
        assertEquals("PENDING", paymentRow.path("status").asString());
        String staffOrder = "/api/admin/distribution/orders/" + paymentRow.path("orderId").asString();
        var linkedApplication = ok(get(staff, staffOrder));
        assertEquals(creator.id(), linkedApplication.path("userId").asString());
        assertEquals("PENDING", linkedApplication.path("payment").asString());
        assertTrue(linkedApplication.path("draft").isNull());
        assertEquals(409, post(creator, order + "/submit", Map.of("revision", 0)).statusCode());
        assertEquals(2, ok(get(staff, ADMIN + "?q=" + creator.id() + "&status=PENDING")).size());

        int existingSessions = stripe.created.size();
        var initial = ok(post(creator, order + "/checkout", null));
        assertTrue(initial.path("checkoutUrl").asString().startsWith("https://checkout.stripe.com/"));
        ok(post(creator, order + "/checkout", null));
        String id = stripe.sessionId(orderId);
        assertEquals(existingSessions + 1, stripe.created.size());
        assertEquals("PENDING", ok(get(creator.http(), order)).path("payment").asString());

        stripe.setSession(orderId, stripe.fact(orderId, "complete", "paid", 12501, ""));
        notifyAndProcess("checkout.session.completed", id);
        assertEquals("PENDING", payment(staff, orderId).path("status").asString());

        stripe.setSession(orderId, stripe.fact(orderId, "complete", "paid", 12500, ""));
        String event = notifyAndProcess("checkout.session.async_payment_succeeded", id);
        assertEquals("PAID", payment(staff, orderId).path("status").asString());
        assertEquals("PAID_DRAFT", ok(get(staff, staffOrder)).path("stage").asString());
        long revision = ok(get(creator.http(), order)).path("revision").asLong();
        assertEquals(1, revision);
        assertEquals(200, signedCallback(event).statusCode());
        assertFalse(settlement.processNextEvent());
        assertEquals(revision, ok(get(creator.http(), order)).path("revision").asLong());
        revision = ok(com.qingfeng.music.server.DistributionArtworkFixture.upload(creator.http(),
                URI.create("http://127.0.0.1:" + port + order), revision, creator.csrf())).path("revision").asLong();
        var draft = Map.ofEntries(Map.entry("title", "测试发行"), Map.entry("artist", "演示艺人"),
                Map.entry("language", "zh"), Map.entry("genre", "pop"), Map.entry("explicit", false),
                Map.entry("applicant", "演示申请人"), Map.entry("email", "artist@example.test"), Map.entry("country", "CN"),
                Map.entry("rights", "owned"), Map.entry("coverRights", "owned"), Map.entry("recordingOwner", "演示权利人"),
                Map.entry("compositionOwner", "演示权利人"), Map.entry("authorizationVersion", "release-rights-v1"),
                Map.entry("aiUses", List.of("production")), Map.entry("applicantGender", "female"));
        var saved = ok(send(creator.http(), "PUT", order + "/draft", Map.of("revision", revision, "draft", draft),
                "X-XSRF-TOKEN", creator.csrf()));
        ok(post(creator, order + "/submit", Map.of("revision", saved.path("revision").asLong())));
        assertEquals(orderId, ok(get(staff, "/api/admin/distribution/orders")).get(0).path("id").asString());
        var submitted = ok(get(staff, staffOrder));
        assertEquals("SUBMITTED", submitted.path("stage").asString());
        String audioSnapshot = submitted.path("audio").asString();

        ok(post(creator, ORDERS + "/" + secondOrder + "/checkout", null));
        stripe.setSession(secondOrder, stripe.fact(secondOrder, "complete", "unpaid", 12500, "insufficient_funds"));
        notifyAndProcess("checkout.session.async_payment_failed", stripe.sessionId(secondOrder));
        var failed = ok(get(staff, ADMIN + "?q=" + creator.id() + "&status=FAILED"));
        assertEquals(1, failed.size());
        assertEquals(secondOrder, failed.get(0).path("orderId").asString());
        assertEquals("insufficient_funds", failed.get(0).path("failureCode").asString());

        String failedRefund = "re_failed123456";
        stripe.setRefund(failedRefund, orderId, 3000, "failed");
        notifyAndProcess("refund.failed", failedRefund);
        assertEquals("FAILED", payment(staff, orderId).path("refundStatus").asString());
        assertEquals("PAID", ok(get(creator.http(), order)).path("payment").asString());

        String firstRefund = "re_partial123456";
        stripe.setRefund(firstRefund, orderId, 2000, "pending");
        notifyAndProcess("refund.created", firstRefund);
        assertEquals("PENDING", payment(staff, orderId).path("refundStatus").asString());
        stripe.setRefund(firstRefund, orderId, 2000, "succeeded");
        notifyAndProcess("refund.updated", firstRefund);
        assertEquals("PARTIALLY_REFUNDED", payment(staff, orderId).path("refundStatus").asString());
        assertEquals(20.0, payment(staff, orderId).path("refundedAmount").asDouble());
        assertEquals("PARTIALLY_REFUNDED", ok(get(creator.http(), order)).path("payment").asString());
        var held = ok(get(staff, staffOrder));
        assertEquals("PAYMENT_HOLD", held.path("stage").asString());
        assertEquals(audioSnapshot, held.path("audio").asString());
        String staffCsrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asString();
        assertEquals(409, send(staff, "PUT", staffOrder + "/review",
                Map.of("revision", held.path("revision").asLong(), "review", "APPROVED"), "X-CSRF-TOKEN", staffCsrf).statusCode());

        String secondRefund = "re_full123456";
        stripe.setRefund(secondRefund, orderId, 10500, "succeeded");
        notifyAndProcess("refund.updated", secondRefund);
        var refunded = ok(get(staff, ADMIN + "?q=" + orderId + "&status=PAID&refund=REFUNDED"));
        assertEquals(1, refunded.size());
        assertEquals(125.0, refunded.get(0).path("refundedAmount").asDouble());
        assertEquals("REFUNDED", ok(get(creator.http(), order)).path("payment").asString());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE id=?", Integer.class, orderId));
    }

    @Test void financeApprovalCanAllocateAnAlreadyVerifiedRefundThroughTheExistingHttpEndpoint() throws Exception {
        var creator = creator(true);
        String id = create(creator);
        ok(post(creator, ORDERS + "/" + id + "/checkout", null));
        stripe.setSession(id, stripe.fact(id, "complete", "paid", 12500, ""));
        notifyAndProcess("checkout.session.completed", stripe.sessionId(id));
        String receipt = "re_" + UUID.randomUUID().toString().replace("-", "");
        stripe.setRefund(receipt, id, 5000, "succeeded");
        notifyAndProcess("refund.updated", receipt);
        var staff = loginStaff();
        String csrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asString();
        String financePath = ADMIN + "/" + id;
        var before = ok(get(staff, financePath));
        assertEquals(5000, before.path("unallocatedMinor").asLong());
        assertTrue(before.path("channels").get(0).path("canAllocate").asBoolean());
        // Preserve the independent reviewer rule while exercising the real HTTP approval and supplier reread.
        payments.finance().request(id, "spotify", "refund arrived before application", "another-employee", true);
        String requestId = ok(get(staff, financePath)).path("requests").get(0).path("id").asString();
        String reviewPath = financePath + "/refunds/" + requestId + "/review";
        var review = Map.of("approve", true, "note", "original receipt and platform verified", "receiptId", receipt);
        assertEquals(403, send(staff, "PUT", reviewPath, review, "X-CSRF-TOKEN", csrf).statusCode());
        db.update("INSERT INTO distribution_refund_staff(staff_id) SELECT id FROM ops_staff");
        try {
            assertEquals(409, send(staff, "PUT", reviewPath, Map.of("approve", true, "note", "receipt required"), "X-CSRF-TOKEN", csrf).statusCode());
            for (String state : List.of("failed", "pending")) {
                stripe.setRefund(receipt, id, 5000, state);
                assertEquals(409, send(staff, "PUT", reviewPath, review, "X-CSRF-TOKEN", csrf).statusCode());
                var blocked = ok(get(staff, financePath));
                assertEquals("CLAIM_REQUESTED", blocked.path("requests").get(0).path("status").asString());
                assertEquals(5000, blocked.path("refundedMinor").asLong());
            }
            stripe.setRefund(receipt, id, 5000, "succeeded");
            var allocated = ok(send(staff, "PUT", reviewPath, review, "X-CSRF-TOKEN", csrf));
            assertEquals("CONFIRMED", allocated.path("requests").get(0).path("status").asString());
            assertEquals(0, allocated.path("unallocatedMinor").asLong());
            assertEquals(5000, allocated.path("refundedMinor").asLong());
            var after = ok(get(creator.http(), ORDERS + "/" + id));
            assertTrue(after.path("refundsAllocated").asBoolean());
            assertEquals("PARTIALLY_REFUNDED", after.path("payment").asString());
            ok(send(staff, "PUT", financePath + "/refunds/" + requestId + "/receipt", Map.of("receiptId", receipt), "X-CSRF-TOKEN", csrf));
            notifyAndProcess("refund.updated", receipt);
            assertEquals(1, ok(get(staff, financePath)).path("receipts").size());
        } finally { db.update("DELETE FROM distribution_refund_staff"); }
    }

    @Test void originalReceiptEndpointRejectsStaleSuccessWhenTheGatewayNowReportsFailureOrPending() throws Exception {
        var creator = creator(true);
        String id = create(creator);
        ok(post(creator, ORDERS + "/" + id + "/checkout", null));
        stripe.setSession(id, stripe.fact(id, "complete", "paid", 12500, ""));
        notifyAndProcess("checkout.session.completed", stripe.sessionId(id));
        var finance = payments.finance();
        var reviewer = new DistributionPaymentFinance.ReviewAccess("independent-finance", true, false);
        finance.request(id, "spotify", "ordinary refund", "employee");
        String requestId = finance.detail(id, "employee", true, true, false).requests().get(0).id();
        finance.review(id, requestId, true, "approved before receipt", reviewer);
        String receipt = "re_" + UUID.randomUUID().toString().replace("-", "");
        stripe.setRefund(receipt, id, 5000, "succeeded");
        notifyAndProcess("refund.updated", receipt);
        for (String state : List.of("failed", "pending")) {
            stripe.setRefund(receipt, id, 5000, state);
            assertEquals(409, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> finance.confirm(id, requestId, receipt, reviewer)).getStatusCode().value());
            var detail = finance.detail(id, "employee", true, true, false);
            assertEquals("APPROVED", detail.requests().get(0).status());
            assertNull(detail.requests().get(0).receiptId());
            assertEquals(5000, detail.refundedMinor());
        }
        stripe.setRefund(receipt, id, 5000, "succeeded");
        finance.confirm(id, requestId, receipt, reviewer);
        assertEquals("CONFIRMED", finance.detail(id, "employee", true, true, false).requests().get(0).status());
    }

    @Test void signedDisputeCallbackUpdatesOwnedReleaseAndTheIndependentFundsFilter() throws Exception {
        var creator=creator(true);String id=create(creator);
        ok(post(creator,ORDERS+"/"+id+"/checkout",null));
        stripe.setSession(id,stripe.fact(id,"complete","paid",12500,""));
        notifyAndProcess("checkout.session.completed",stripe.sessionId(id));
        String capture=db.queryForObject("SELECT intent_id FROM distribution_payment WHERE order_id=?",String.class,id);
        String dispute="dp_"+UUID.randomUUID().toString().replace("-","");
        var resource=json.valueToTree(Map.of("id",dispute,"object","dispute","payment_intent",capture,"charge","ch_original",
            "livemode",false,"currency","cny","amount",12500,"status","under_review","balance_transactions",List.of()));
        stripe.financialResources.put("/v1/disputes/"+dispute,json.writeValueAsString(resource));
        String callback=notifyAndProcess("charge.dispute.created",dispute);
        ok(signedCallback(callback));
        var staff=loginStaff();
        var held=ok(get(creator.http(),ORDERS+"/"+id));
        assertEquals("PAYMENT_REVIEW",held.path("payment").asString());
        var matches=ok(get(staff,ADMIN+"?q="+id+"&issue=FUNDS_REVIEW"));
        assertEquals(1,matches.size());assertEquals("PAYMENT_REVIEW",matches.get(0).path("fundsStatus").asString());
        assertEquals("PAID",matches.get(0).path("status").asString());assertEquals("NONE",matches.get(0).path("refundStatus").asString());
        assertEquals(1,ok(get(staff,ADMIN+"/"+id)).path("fundsEvents").size());
        assertTrue(ok(get(staff,ADMIN+"?q="+id+"&refund=REFUNDED")).isEmpty());
        Thread.sleep(2);
        ((tools.jackson.databind.node.ObjectNode)resource).put("status","won");
        stripe.financialResources.put("/v1/disputes/"+dispute,json.writeValueAsString(resource));
        notifyAndProcess("charge.dispute.closed",dispute);
        assertEquals("PAID",ok(get(creator.http(),ORDERS+"/"+id)).path("payment").asString());
        assertTrue(ok(get(staff,ADMIN+"?q="+id+"&issue=FUNDS_REVIEW")).isEmpty());
    }

    @Test void paymentTodosAndFiltersUseCurrentRefundAgeAndFinancePermission() throws Exception {
        var creator = creator(true);
        String unknown = create(creator);
        String failed = create(creator);
        String overdue = create(creator);
        String recent = create(creator);
        db.update("UPDATE distribution_payment SET failure_code='CHECKOUT_RESULT_UNKNOWN' WHERE order_id=?", unknown);
        db.update("UPDATE distribution_payment SET refund_status='FAILED' WHERE order_id=?", failed);
        db.update("UPDATE distribution_payment SET refund_status='PENDING' WHERE order_id IN (?,?)", overdue, recent);
        pendingRefund(overdue, 30);
        pendingRefund(overdue, 25);
        db.update("UPDATE distribution_payment SET created_at=TIMESTAMPADD(DAY,-3,CURRENT_TIMESTAMP) WHERE order_id=?", recent);
        pendingRefund(recent, 1);

        var staff = loginStaff();
        String todos = "/api/admin/distribution/payment-todos";
        var counts = ok(get(staff, todos));
        assertEquals(1, counts.path("CHECKOUT_UNKNOWN").asInt());
        assertEquals(1, counts.path("REFUND_FAILED").asInt());
        assertEquals(1, counts.path("REFUND_OVERDUE").asInt());
        for (var match : Map.of("CHECKOUT_UNKNOWN", unknown, "REFUND_FAILED", failed, "REFUND_OVERDUE", overdue).entrySet()) {
            var result = ok(get(staff, ADMIN + "?issue=" + match.getKey()));
            assertEquals(1, result.size());
            assertEquals(match.getValue(), result.get(0).path("orderId").asString());
        }
        assertTrue(ok(get(staff, ADMIN + "?issue=REFUND_OVERDUE&q=" + recent)).isEmpty());
        db.update("UPDATE ops_staff SET can_view_payments=FALSE");
        try {
            assertEquals(403, get(staff, todos).statusCode());
            assertEquals(403, get(staff, ADMIN + "?issue=REFUND_OVERDUE").statusCode());
        } finally {
            db.update("UPDATE ops_staff SET can_view_payments=TRUE");
        }
    }

    private void pendingRefund(String order, int ageHours) {
        db.update("""
                INSERT INTO distribution_refund (provider,merchant,environment,refund_id,order_id,amount_minor,status,updated_at)
                SELECT provider,merchant,environment,?,order_id,100,'PENDING',? FROM distribution_payment WHERE order_id=?
                """, java.util.UUID.randomUUID().toString(),
                java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofHours(ageHours))), order);
    }

    @Test void rejectsGuestCheckoutAndAnUnverifiedProviderCallback() throws Exception {
        var guest = creator(false);
        assertEquals(403, post(guest, ORDERS, newOrder(guest)).statusCode());
        String unsigned = event("checkout.session.completed", "cs_invalid123456");
        assertEquals(401, callback(unsigned, "t=0,v1=bad").statusCode());
        var staff = loginStaff();
        db.update("UPDATE ops_staff SET can_view_payments=FALSE");
        try { assertEquals(403, get(staff, ADMIN).statusCode()); }
        finally { db.update("UPDATE ops_staff SET can_view_payments=TRUE"); }
    }

    private record Creator(HttpClient http, String csrf, String id, String work, String asset) {}

    private Creator creator(boolean identified) throws Exception {
        var browser = browser();
        String csrf = ok(get(browser, "/api/public/csrf")).path("token").asString();
        String owner = ok(send(browser, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asString();
        if (identified) db.update("""
                    INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at)
                    VALUES (?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """, UUID.randomUUID().toString().replace("-", "").repeat(2), owner);
        var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "发行支付测试录音"));
        var bytes = wav();
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(bytes));
        db.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        return new Creator(browser, csrf, owner, work.id(), asset.id());
    }

    private static byte[] wav() {
        byte[] pcm = new byte[16000];
        var b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length);
        b.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        b.putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length).put(pcm);
        return b.array();
    }

    @Test void addressFreeWalletUsesBoundIntentForRepeatCallbacksAndRefunds() throws Exception {
        var creator = creator(true);
        String orderId = create(creator), order = ORDERS + "/" + orderId, reference = "dist_" + orderId;
        var checkout = ok(post(creator, order + "/checkout?wechatQr=true", null));
        assertEquals("weixin://wxpay/bizpayurl?pr=" + reference, checkout.path("wechatQrData").asString());
        assertTrue(checkout.path("checkoutUrl").isNull());
        assertEquals(checkout.path("wechatQrData"), ok(post(creator, order + "/checkout", null)).path("wechatQrData"));

        stripe.qrState(reference, "processing");
        assertEquals(409, post(creator, order + "/cancel-payment", null).statusCode());
        stripe.qrState(reference, "succeeded");
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        String signed = json.writeValueAsString(Map.of("id", eventId, "object", "event", "api_version", "2025-03-31.basil",
                "livemode", false, "type", "payment_intent.succeeded", "data", Map.of("object",
                        Map.of("id", stripe.intentId(reference), "metadata", Map.of("distribution_wechat_qr", reference)))));
        ok(signedCallback(signed));
        assertTrue(settlement.processNextEvent());
        var paid = ok(get(creator.http(), order));
        assertEquals("PAID", paid.path("payment").asString());
        ok(signedCallback(signed));
        assertEquals(paid.path("revision"), ok(get(creator.http(), order)).path("revision"));

        String refund = "re_" + UUID.randomUUID().toString().replace("-", "");
        stripe.setRefund(refund, reference, 2000, "succeeded");
        notifyAndProcess("refund.updated", refund);
        assertEquals("PARTIALLY_REFUNDED", payment(loginStaff(), orderId).path("refundStatus").asString());

        String cancelOrder = ORDERS + "/" + create(creator);
        ok(post(creator, cancelOrder + "/checkout?wechatQr=true", null));
        assertEquals("CANCELLED", ok(post(creator, cancelOrder + "/cancel-payment", null)).path("payment").asString());
        String old = ORDERS + "/" + create(creator);
        var hosted = ok(post(creator, old + "/checkout", null));
        var resume = ok(post(creator, old + "/checkout?wechatQr=true", null));
        assertEquals(hosted.path("checkoutUrl"), resume.path("checkoutUrl"));
        assertTrue(resume.path("wechatQrData").isNull());
    }

    @Test void expiresAnExistingLegacyCheckoutBeforeCancelingItsRelease() throws Exception {
        var creator = creator(true);
        String path = ORDERS + "/" + create(creator);
        assertFalse(ok(post(creator, path + "/checkout", null)).path("checkoutUrl").asString().isBlank());
        assertEquals("CANCELLED", ok(post(creator, path + "/cancel-payment", null)).path("payment").asString());
        assertTrue(ok(post(creator, path + "/checkout", null)).path("checkoutUrl").isNull());
    }

    private String create(Creator creator) throws Exception {
        var request = newOrder(creator);
        var first = ok(post(creator, ORDERS, request));
        assertEquals(first.path("id").asString(), ok(post(creator, ORDERS, request)).path("id").asString());
        assertEquals(12500, first.path("totalMinor").asInt());
        return first.path("id").asString();
    }

    private static Map<String, Object> newOrder(Creator creator) {
        return Map.of("workId", creator.work(), "assetId", creator.asset(), "platforms", List.of("spotify", "apple"),
                "requestKey", UUID.randomUUID().toString(), "termsVersion", "release-terms-v1");
    }

    private JsonNode payment(HttpClient staff, String order) throws Exception {
        var result = ok(get(staff, ADMIN + "?q=" + order));
        assertEquals(1, result.size());
        return result.get(0);
    }

    private String notifyAndProcess(String type, String resource) throws Exception {
        String event = event(type, resource);
        ok(signedCallback(event));
        assertTrue(settlement.processNextEvent());
        return event;
    }

    private String event(String type, String resource) {
        return json.writeValueAsString(Map.of("id", "evt_" + UUID.randomUUID().toString().replace("-", ""),
                "object", "event", "api_version", "2025-03-31.basil", "livemode", false, "type", type,
                "data", Map.of("object", Map.of("id", resource))));
    }

    private HttpResponse<String> signedCallback(String body) throws Exception {
        return callback(body, StripeCheckoutGatewayTest.signature(body, SECRET, Instant.now().getEpochSecond()));
    }

    private HttpResponse<String> callback(String payload, String signature) throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/public/stripe/webhook")).header("Content-Type", "application/json")
                .header("Stripe-Signature", signature).POST(HttpRequest.BodyPublishers.ofString(payload)).build();
        return browser().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpClient loginStaff() throws Exception {
        var staff = browser();
        String auth = get(staff, "/api/admin/auth/start/operations").headers().firstValue("Location").orElseThrow();
        String callback = get(staff, auth).headers().firstValue("Location").orElseThrow();
        assertFalse(get(staff, callback).headers().firstValue("Location").orElseThrow().contains("signIn=failed"));
        ok(get(staff, "/api/admin/session"));
        return staff;
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port).resolve(path); }

    private HttpResponse<String> post(Creator creator, String path, Object payload) throws Exception {
        return send(creator.http(), "POST", path, payload, "X-XSRF-TOKEN", creator.csrf());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, "GET", path, null, null, null);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, Object payload, String header, String value) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Accept", "application/json");
        if (header != null) request.header(header, value);
        if (payload != null) request.header("Content-Type", "application/json");
        var body = payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return client.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean StripeFixture stripeFixture() { return new StripeFixture(); }

        @Bean @Primary StripeCheckoutGateway offlineDistributionGateway(ObjectMapper mapper, StripeFixture stripe) throws Exception {
            return new StripeCheckoutGateway(mapper, stripe.client());
        }

        @Bean @DependsOn("flywayInitializer")
        InitializingBean localFormalDistributionSchema(DataSource source) {
            return () -> {
                try (var connection = source.getConnection()) {
                    if (!connection.getMetaData().getURL().startsWith("jdbc:h2:mem:formal_distribution_contract"))
                        throw new IllegalStateException("Formal payment contract tests require their isolated H2 database.");
                }
                new ResourceDatabasePopulator(new ClassPathResource("db/distribution/V1__orders_and_payments.sql"),
                        new ClassPathResource("db/distribution/V2__operations_workbench.sql"),
                        new ClassPathResource("db/distribution/V3__channel_management.sql"),
                        new ClassPathResource("db/distribution/V4__checkout_attempts.sql"),
                        new ClassPathResource("db/distribution/V5__review_and_delivery_details.sql"),
                        new ClassPathResource("db/distribution/V6__channel_refunds_and_payment_checks.sql"),
                        new ClassPathResource("db/distribution/V7__cover_sources.sql"),
                        new ClassPathResource("db/distribution/V8__wechat_qr_checkout.sql"),
                        new ClassPathResource("db/distribution/V9__payment_financial_events.sql")).execute(source);
            };
        }
    }

    static final class StripeFixture {
        private final ObjectMapper json = new ObjectMapper();
        private final Map<String, String> sessions = new ConcurrentHashMap<>();
        private final Map<String, String> refunds = new ConcurrentHashMap<>();
        final Map<String, String> financialResources = new ConcurrentHashMap<>();
        final Map<String, Map<String, String>> qrForms = new ConcurrentHashMap<>();
        final Map<String, String> qrIntents = new ConcurrentHashMap<>();
        final Map<String, String> created = new ConcurrentHashMap<>();
        final Map<String, Map<String, String>> attempts = new ConcurrentHashMap<>();

        @SuppressWarnings("unchecked")
        HttpClient client() throws Exception {
            var http = mock(HttpClient.class);
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
                HttpRequest request = invocation.getArgument(0);
                assertEquals("api.stripe.com", request.uri().getHost());
                String path = request.uri().getPath();
                String body;
                if (path.equals("/v1/account")) body = json.writeValueAsString(Map.of("id", ACCOUNT, "country", "GB", "charges_enabled", true));
                else if (path.equals("/v1/payment_intents") && request.method().equals("POST")) body = createQr(request);
                else if (path.startsWith("/v1/payment_intents/")) {
                    String id = path.split("/")[3];
                    if (path.endsWith("/cancel")) {
                        assertEquals("distribution-qr-cancel:" + id, request.headers().firstValue("Idempotency-Key").orElseThrow());
                        String reference = json.readTree(qrIntents.get(id)).path("metadata").path("distribution_wechat_qr").asString();
                        qrState(reference, "canceled");
                    }
                    body = qrIntents.get(id);
                }
                else if (path.equals("/v1/checkout/sessions") && request.method().equals("POST")) body = createSession(request);
                else if (path.endsWith("/expire") && path.startsWith("/v1/checkout/sessions/")) {
                    String id = path.split("/")[4].substring(3);
                    if ("open".equals(json.readTree(sessions.get(sessionId(id))).path("status").asString())) {
                        if (attempts.containsKey(id)) attemptState(id, "expired", "unpaid", false);
                        else {
                            String orderId = created.keySet().stream().filter(order -> sessionId(order).equals(sessionId(id)))
                                    .findFirst().orElseThrow();
                            sessions.put(sessionId(id), fact(orderId, "expired", "unpaid", 12500, ""));
                        }
                        body = sessions.get(sessionId(id));
                    } else body = null;
                } else if (path.startsWith("/v1/checkout/sessions/")) body = sessions.get(path.substring(path.lastIndexOf('/') + 1));
                else if (path.startsWith("/v1/refunds/")) body = refunds.get(path.substring(path.lastIndexOf('/') + 1));
                else if (financialResources.containsKey(path)) body = financialResources.get(path);
                else throw new AssertionError("Unexpected Stripe operation: " + path);
                HttpResponse<String> response = mock(HttpResponse.class);
                when(response.statusCode()).thenReturn(body == null ? 404 : 200);
                when(response.body()).thenReturn(body);
                return response;
            });
            return http;
        }

        private String createQr(HttpRequest request) throws Exception {
            var form = fields(request);
            String reference = form.get("metadata[distribution_wechat_qr]");
            assertEquals("distribution-wechat-qr:" + reference, request.headers().firstValue("Idempotency-Key").orElseThrow());
            assertEquals(Map.of("amount", "12500", "currency", "cny", "payment_method_types[0]", "wechat_pay",
                    "payment_method_data[type]", "wechat_pay", "confirm", "true", "payment_method_options[wechat_pay][client]", "web",
                    "metadata[distribution_wechat_qr]", reference), form);
            if (qrForms.putIfAbsent(reference, Map.copyOf(form)) == null) qrState(reference, "requires_action");
            return qrIntents.get(intentId(reference));
        }

        void qrState(String reference, String status) {
            String id = intentId(reference);
            long amount = Long.parseLong(qrForms.get(reference).get("amount"));
            qrIntents.put(id, json.writeValueAsString(Map.ofEntries(Map.entry("id", id), Map.entry("object", "payment_intent"),
                    Map.entry("status", status), Map.entry("livemode", false),
                    Map.entry("metadata", Map.of("distribution_wechat_qr", reference)), Map.entry("amount", amount),
                    Map.entry("amount_received", "succeeded".equals(status) ? amount : 0),
                    Map.entry("currency", "cny"), Map.entry("payment_method_types", List.of("wechat_pay")),
                    Map.entry("next_action", Map.of("type", "wechat_pay_display_qr_code",
                            "wechat_pay_display_qr_code", Map.of("data", "weixin://wxpay/bizpayurl?pr=" + reference))))));
        }

        private static Map<String, String> fields(HttpRequest request) throws Exception {
            var form = new HashMap<String, String>();
            for (String entry : formBody(request).split("&")) {
                var parts = entry.split("=", 2);
                form.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
            return form;
        }

        private String createSession(HttpRequest request) throws Exception {
            var form = fields(request);
            String ref = form.get("client_reference_id");
            if (ref.startsWith("distpay_")) {
                String id = ref.substring(8);
                assertEquals(ref, form.get("metadata[order_id]"));
                assertEquals(ref, form.get("payment_intent_data[metadata][order_id]"));
                assertEquals("checkout-session:" + ref, request.headers().firstValue("Idempotency-Key").orElseThrow());
                var existing = attempts.putIfAbsent(id, Map.copyOf(form));
                if (existing != null) assertEquals(existing, form);
                sessions.computeIfAbsent(sessionId(id), key -> attemptFact(id, "open", "unpaid", false));
                return sessions.get(sessionId(id));
            }
            assertTrue(ref.startsWith("dist_"));
            String id = ref.substring(5);
            assertEquals(ref, form.get("metadata[order_id]"));
            assertEquals(ref, form.get("payment_intent_data[metadata][order_id]"));
            assertEquals("checkout-session:" + ref, request.headers().firstValue("Idempotency-Key").orElseThrow());
            assertEquals("wechat_pay", form.get("payment_method_types[0]"));
            assertEquals("cny", form.get("line_items[0][price_data][currency]"));
            assertEquals("12500", form.get("line_items[0][price_data][unit_amount]"));
            assertTrue(form.get("success_url").endsWith("/distribution/orders/" + id + "/apply?checkout=return"));
            String response = fact(id, "open", "unpaid", 12500, "");
            created.putIfAbsent(id, response);
            sessions.putIfAbsent(sessionId(id), response);
            return response;
        }

        private static String formBody(HttpRequest request) throws Exception {
            var body = new ByteArrayOutputStream();
            var result = new CompletableFuture<String>();
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ByteBuffer bytes) {
                    var chunk = new byte[bytes.remaining()];
                    bytes.get(chunk);
                    body.writeBytes(chunk);
                }
                @Override public void onError(Throwable error) { result.completeExceptionally(error); }
                @Override public void onComplete() { result.complete(body.toString(StandardCharsets.UTF_8)); }
            });
            return result.get(2, TimeUnit.SECONDS);
        }

        String sessionId(String order) { return "cs_" + order.replace("-", ""); }
        String intentId(String order) { return "pi_" + order.replace("-", ""); }

        String fact(String order, String status, String payment, long amount, String code) {
            return json.writeValueAsString(Map.ofEntries(Map.entry("id", sessionId(order)),
                    Map.entry("metadata", Map.of("order_id", "dist_" + order)), Map.entry("client_reference_id", "dist_" + order),
                    Map.entry("livemode", false), Map.entry("mode", "payment"), Map.entry("currency", "cny"),
                    Map.entry("amount_total", amount), Map.entry("status", status), Map.entry("payment_status", payment),
                    Map.entry("url", "https://checkout.stripe.com/c/pay/" + sessionId(order)),
                    Map.entry("payment_intent", Map.of("id", intentId(order), "last_payment_error", Map.of("code", code)))));
        }

        void attemptState(String id, String status, String payment, boolean applePay) {
            sessions.put(sessionId(id), attemptFact(id, status, payment, applePay));
        }

        private String attemptFact(String id, String status, String payment, boolean applePay) {
            var form = attempts.get(id);
            var details = Map.of("type", "card", "card", Map.of("wallet", Map.of("type", applePay ? "apple_pay" : "")));
            String ref = form.get("client_reference_id");
            return json.writeValueAsString(Map.ofEntries(Map.entry("id", sessionId(id)),
                    Map.entry("metadata", Map.of("order_id", ref)), Map.entry("client_reference_id", ref),
                    Map.entry("livemode", false), Map.entry("mode", "payment"),
                    Map.entry("currency", form.get("line_items[0][price_data][currency]")),
                    Map.entry("amount_total", Integer.parseInt(form.get("line_items[0][price_data][unit_amount]"))),
                    Map.entry("status", status), Map.entry("payment_status", payment),
                    Map.entry("url", "https://checkout.stripe.com/c/pay/" + sessionId(id)),
                    Map.entry("payment_intent", Map.of("id", intentId(id), "latest_charge",
                            Map.of("id", "ch_" + id, "payment_method_details", details)))));
        }

        void setSession(String order, String body) { sessions.put(sessionId(order), body); }
        void setRefund(String refund, String order, long amount, String status) {
            refunds.put(refund, json.writeValueAsString(Map.of("id", refund, "status", status,
                    "payment_intent", intentId(order), "amount", amount, "currency", "cny")));
        }
    }
}
