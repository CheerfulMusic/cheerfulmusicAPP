package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.operations.OperationsPreviewFixture;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:formal_distribution_contract_multichannel;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.operations.enabled=true", "qingfeng.distribution.enabled=true", "qingfeng.distribution.financial-events-enabled=true",
        "qingfeng.distribution.accepting-new-payments=true", "qingfeng.distribution.prices=spotify=5000,apple=7500,qq=3000",
        "qingfeng.distribution.multichannel.enabled=true", "qingfeng.distribution.multichannel.methods=WECHAT_PAY,CARD,APPLE_PAY,PAYPAL",
        "qingfeng.distribution.multichannel.usd-prices=spotify=700,apple=1000",
        "qingfeng.stripe.enabled=true", "qingfeng.stripe.environment=sandbox",
        "qingfeng.stripe.account-id=acct_distribution123456", "qingfeng.stripe.api-key=sk_test_isolated_distribution",
        "qingfeng.stripe.webhook-secret=whsec_isolated_distribution",
        "qingfeng.paypal.enabled=true", "qingfeng.paypal.environment=sandbox", "qingfeng.paypal.client-id=fixture-client",
        "qingfeng.paypal.client-secret=fixture-secret", "qingfeng.paypal.merchant-id=FIXTUREMERCHANT",
        "qingfeng.paypal.webhook-id=fixture-webhook",
        "qingfeng.payment.inbox.scheduler-enabled=false", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import({OperationsPreviewFixture.class, DistributionPaymentHttpTest.Fixture.class})
class DistributionCheckoutHttpTest {
    private static final String ORDERS = "/api/app/distribution/orders";
    private final ObjectMapper json = new ObjectMapper();
    private final PayPalFixture paypal = new PayPalFixture();

    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired JdbcTemplate db;
    @Autowired DistributionPayments payments;
    @Autowired DistributionPaymentHttpTest.StripeFixture stripe;
    @MockitoSpyBean StripePaymentService stripeService;
    @MockitoSpyBean PayPalPaymentService paypalService;
    @Value("${local.server.port}") int port;

    @BeforeEach void useIsolatedProcessors() {
        doReturn(true).when(stripeService).schemaReady();
        doReturn(new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX, "FIXTUREMERCHANT",
                "fixture-webhook", paypal::send)).when(paypalService).gateway();
    }

    @Test void pilotKeepsPublicPurchasesClosedAndAllowsOneWeChatOrderForOneAccount() throws Exception {
        var owner = creator();
        var other = creator();
        var normalOrder = create(owner);
        String pilotKey = UUID.randomUUID().toString();
        String expiresAt = Instant.now().plusSeconds(120).toString();
        assertThrows(IllegalStateException.class, () -> payments.configurePilot(owner.id(), pilotKey, expiresAt, "WECHAT_PAY", true));
        org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", false);
        payments.configurePilot(owner.id(), pilotKey, expiresAt, "WECHAT_PAY", false);
        try {
            assertEquals(403, get(other.client(), "/api/app/distribution/catalog").statusCode());
            assertEquals(403, post(other, ORDERS, pilotOrder(other)).statusCode());
            var catalog = ok(get(owner.client(), "/api/app/distribution/catalog")).path("platforms");
            assertEquals(1, catalog.size());
            assertEquals("qq", catalog.get(0).path("id").asString());
            assertEquals(500, catalog.get(0).path("priceMinor").asInt());
            var quote = ok(get(owner.client(), "/api/app/distribution/payment-options?platforms=qq")).path("options");
            assertEquals(1, quote.size());
            assertEquals("WECHAT_PAY", quote.get(0).path("method").asString());
            assertEquals(500, quote.get(0).path("amountMinor").asInt());
            assertEquals(403, post(owner, normalOrder + "/checkout", choice("WECHAT_PAY", 12500)).statusCode());

            var order = ok(post(owner, ORDERS, pilotOrder(owner)));
            String id = order.path("id").asString(), path = ORDERS + "/" + id;
            assertEquals(500, order.path("totalMinor").asInt());
            assertEquals(id, ok(post(owner, ORDERS, pilotOrder(owner))).path("id").asString());
            assertEquals(403, post(owner, path + "/checkout", choice("CARD", 500)).statusCode());
            assertEquals(409, post(owner, path + "/checkout", choice("WECHAT_PAY", 1)).statusCode());
            var checkout = ok(post(owner, path + "/checkout", choice("WECHAT_PAY", 500)));
            String attempt = checkout.path("attempt").path("id").asString();
            assertEquals("500", stripe.attempts.get(attempt).get("line_items[0][price_data][unit_amount]"));
            assertEquals("wechat_pay", stripe.attempts.get(attempt).get("payment_method_types[0]"));
            stripe.attemptState(attempt, "complete", "paid", false);
            notifyStripe(attempt);
            assertEquals("PAID", ok(get(owner.client(), path + "/payment")).path("order").path("payment").asString());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "pilot", null);
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", true);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CARD", "APPLE_PAY", "PAYPAL"})
    void eachUsdPilotOffersOnlyItsSelectedMethodForOneAuthorizedOrder(String method) throws Exception {
        var owner = creator();
        var other = creator();
        var normalOrder = create(owner);
        org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", false);
        payments.configurePilot(owner.id(), UUID.randomUUID().toString(), Instant.now().plusSeconds(120).toString(), method, false);
        try {
            assertEquals(403, post(other, ORDERS, pilotOrder(other)).statusCode());
            var options = ok(get(owner.client(), "/api/app/distribution/payment-options?platforms=qq")).path("options");
            assertEquals(1, options.size());
            assertEquals(method, options.get(0).path("method").asString());
            assertEquals("USD", options.get(0).path("currency").asString());
            assertEquals(500, options.get(0).path("amountMinor").asInt());
            assertEquals(403, post(owner, normalOrder + "/checkout", choice(method, 500)).statusCode());

            var order = ok(post(owner, ORDERS, pilotOrder(owner)));
            String id = order.path("id").asString();
            String path = ORDERS + "/" + id + "/checkout";
            assertEquals(id, ok(post(owner, ORDERS, pilotOrder(owner))).path("id").asString());
            assertEquals(403, post(owner, path, choice("WECHAT_PAY", 500)).statusCode());
            assertEquals(409, post(owner, path, choice(method, 1)).statusCode());
            var checkout = ok(post(owner, path, choice(method, 500)));
            assertEquals(method, checkout.path("attempt").path("method").asString());
            assertEquals(500, checkout.path("attempt").path("amountMinor").asInt());
            if ("PAYPAL".equals(method))
                assertEquals("5.00", paypal.checkoutAmounts.get(checkout.path("attempt").path("id").asString()));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "pilot", null);
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", true);
        }
    }

    @Test void fullPilotUsesTheCurrentCatalogAndAllMethodsWhilePreservingAccountAndExpiryLimits() throws Exception {
        var owner = creator();
        var other = creator();
        String pilotKey = UUID.randomUUID().toString();
        String expiry = Instant.now().plusSeconds(120).toString();
        assertThrows(IllegalStateException.class, () -> payments.configurePilot(owner.id(), pilotKey, expiry, "ALL", true));
        org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", false);
        payments.configurePilot(owner.id(), pilotKey, expiry, "ALL", false);
        try {
            String catalogPath = "/api/app/distribution/catalog";
            String optionsPath = "/api/app/distribution/payment-options?platforms=spotify,apple";
            assertEquals(403, get(other.client(), catalogPath).statusCode());
            assertEquals(403, get(other.client(), optionsPath).statusCode());
            assertEquals(403, post(other, ORDERS, pilotOrder(other)).statusCode());

            var catalog = ok(get(owner.client(), catalogPath)).path("platforms");
            var prices = new java.util.HashMap<String, Integer>();
            catalog.forEach(platform -> prices.put(platform.path("id").asString(), platform.path("priceMinor").asInt()));
            assertEquals(Map.of("spotify", 5000, "apple", 7500, "qq", 3000), prices);

            var options = ok(get(owner.client(), optionsPath)).path("options");
            var amounts = new java.util.HashMap<String, Integer>();
            options.forEach(option -> amounts.put(option.path("method").asString(), option.path("amountMinor").asInt()));
            assertEquals(Map.of("WECHAT_PAY", 12500, "CARD", 1700, "APPLE_PAY", 1700, "PAYPAL", 1700), amounts);

            var request = pilotOrder(owner);
            String first = ok(post(owner, ORDERS, request)).path("id").asString();
            assertEquals(first, ok(post(owner, ORDERS, request)).path("id").asString());
            String next = create(owner);
            assertNotEquals(ORDERS + "/" + first, next);
            assertEquals("CARD", ok(post(owner, next + "/checkout", choice("CARD", 1700)))
                    .path("attempt").path("method").asString());

            payments.configurePilot(owner.id(), pilotKey, Instant.now().minusSeconds(1).toString(), "ALL", false);
            assertTrue(ok(get(owner.client(), optionsPath)).path("options").isEmpty());
            assertEquals(503, post(owner, ORDERS, pilotOrder(owner)).statusCode());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "pilot", null);
            org.springframework.test.util.ReflectionTestUtils.setField(payments, "accepting", true);
        }
    }

    @Test void cancelsOnlyTheOwnersUnpaidOrderAndPreservesItsHistory() throws Exception {
        var owner = creator();
        String path = create(owner);
        assertEquals(404, post(creator(), path + "/cancel-payment", null).statusCode());
        var canceled = ok(post(owner, path + "/cancel-payment", null));
        assertEquals("CANCELLED", canceled.path("payment").asString());
        assertEquals(canceled, ok(post(owner, path + "/cancel-payment", null)));
        assertEquals("CANCELLED", ok(get(owner.client(), path)).path("payment").asString());
        var checkout = ok(post(owner, path + "/checkout", choice("CARD", 1700)));
        assertEquals("CANCELLED", checkout.path("order").path("payment").asString());
        assertTrue(checkout.path("checkoutUrl").isNull());
        assertTrue(checkout.path("attempt").isNull());
    }

    @Test void closesOpenProviderCheckoutAndRetainsVerifiedOrProcessingPayments() throws Exception {
        var owner = creator();
        String open = create(owner);
        ok(post(owner, open + "/checkout", choice("CARD", 1700)));
        assertEquals("CANCELLED", ok(post(owner, open + "/cancel-payment", null)).path("payment").asString());
        assertEquals("EXPIRED", ok(get(owner.client(), open + "/payment")).path("attempt").path("status").asString());

        String paypalOrder = create(owner);
        ok(post(owner, paypalOrder + "/checkout", choice("PAYPAL", 1700)));
        assertEquals("CANCELLED", ok(post(owner, paypalOrder + "/cancel-payment", null)).path("payment").asString());
        assertEquals("CLOSED", ok(get(owner.client(), paypalOrder + "/payment")).path("attempt").path("status").asString());

        String processing = create(owner);
        String attempt = ok(post(owner, processing + "/checkout", choice("WECHAT_PAY", 12500)))
                .path("attempt").path("id").asString();
        stripe.attemptState(attempt, "complete", "unpaid", false);
        assertEquals(409, post(owner, processing + "/cancel-payment", null).statusCode());
        assertEquals("PENDING", ok(get(owner.client(), processing)).path("payment").asString());
        stripe.attemptState(attempt, "complete", "paid", false);
        assertEquals("PAID", ok(post(owner, processing + "/cancel-payment", null)).path("payment").asString());
    }

    private static Map<String, Object> pilotOrder(Creator creator) {
        return Map.of("workId", creator.work(), "assetId", creator.asset(), "platforms", List.of("qq"),
                "requestKey", UUID.randomUUID().toString(), "termsVersion", DistributionService.SERVICE_AGREEMENT);
    }

    @Test void walletAttemptRetainsItsQrUntilConfirmedClosureAndSettlesOnceUnderTheChosenMethod() throws Exception {
        var owner = creator();
        String order = create(owner);
        String checkout = order + "/checkout?wechatQr=true";
        var wechat = choice("WECHAT_PAY", 12500);
        var first = ok(post(owner, checkout, wechat));
        String attempt = first.path("attempt").path("id").asString();
        String ref = "distpay_" + attempt;
        assertEquals("weixin://wxpay/bizpayurl?pr=" + ref, first.path("wechatQrData").asString());
        assertTrue(first.path("checkoutUrl").isNull());
        var otherAccount = creator();
        assertEquals(404, get(otherAccount.client(), order + "/payment").statusCode());
        var denied = post(otherAccount, checkout, wechat);
        assertEquals(404, denied.statusCode());
        assertFalse(denied.body().contains("weixin://"));
        var resumed = ok(post(owner, checkout, wechat));
        assertEquals(first.path("wechatQrData"), resumed.path("wechatQrData"));
        assertEquals(attempt, resumed.path("attempt").path("id").asString());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM distribution_payment_attempt WHERE order_id=?",
                Integer.class, first.path("order").path("id").asString()));
        assertEquals(409, post(owner, checkout, choice("CARD", 1700)).statusCode());

        stripe.qrState(ref, "processing");
        assertTrue(ok(post(owner, checkout, wechat)).path("wechatQrData").isNull());
        assertEquals(409, post(owner, order + "/cancel-payment", null).statusCode());
        stripe.qrState(ref, "succeeded");
        // Even when the browser closes, the signed event must settle the attempt.
        String event = json.writeValueAsString(Map.of("id", "evt_" + compactId(), "object", "event",
                "api_version", "2025-03-31.basil", "livemode", false, "type", "payment_intent.succeeded",
                "data", Map.of("object", Map.of("id", stripe.intentId(ref), "metadata", Map.of("distribution_wechat_qr", ref)))));
        String signature = StripeCheckoutGatewayTest.signature(event, "whsec_isolated_distribution", Instant.now().getEpochSecond());
        var callback = HttpRequest.newBuilder(uri("/api/public/stripe/webhook")).header("Stripe-Signature", signature)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(event)).build();
        var client = HttpClient.newHttpClient();
        ok(client.send(callback, HttpResponse.BodyHandlers.ofString()));
        assertTrue(stripeService.processNextEvent());
        ok(client.send(callback, HttpResponse.BodyHandlers.ofString()));
        var paid = ok(get(owner.client(), order + "/payment"));
        assertEquals("PAID", paid.path("order").path("payment").asString());
        assertEquals(2, paid.path("order").path("events").size());
        assertEquals("WECHAT_PAY", paid.path("attempt").path("actualMethod").asString());
        assertTrue(paid.path("wechatQrData").isNull());

        String second = create(owner);
        var active = ok(post(owner, second + "/checkout?wechatQr=true", wechat)).path("attempt").path("id").asString();
        var closed = ok(post(owner, second + "/checkout/close", Map.of("attemptId", active)));
        assertEquals("CLOSED", closed.path("attempt").path("status").asString());
        var card = ok(post(owner, second + "/checkout?wechatQr=true", choice("CARD", 1700)));
        assertTrue(card.path("checkoutUrl").asString().startsWith("https://checkout.stripe.com/"));
        assertTrue(card.path("wechatQrData").isNull());
    }

    @Test void quotesAndSettlesEachStripeMethodAndRecordsTheWalletActuallyUsed() throws Exception {
        var creator = creator();
        var catalog = ok(get(creator.client(), "/api/app/distribution/catalog"));
        assertEquals(DistributionService.SERVICE_AGREEMENT, catalog.path("paymentTermsVersion").asString());
        assertEquals(DistributionService.SERVICE_AUTHORIZATION, catalog.path("authorizationVersion").asString());
        var available = ok(get(creator.client(), "/api/app/distribution/payment-options?platforms=spotify,apple")).path("options");
        assertEquals(4, available.size());
        assertEquals(12500, available.get(0).path("amountMinor").asInt());
        assertEquals(1700, available.get(1).path("amountMinor").asInt());
        for (String method : List.of("WECHAT_PAY", "CARD", "APPLE_PAY")) {
            String order = create(creator);
            long amount = "WECHAT_PAY".equals(method) ? 12500 : 1700;
            assertEquals(409, post(creator, order + "/checkout", choice(method, amount + 1)).statusCode());
            var result = ok(post(creator, order + "/checkout", choice(method, amount)));
            assertTrue(result.path("checkoutUrl").asString().startsWith("https://checkout.stripe.com/"));
            String attempt = result.path("attempt").path("id").asString();
            assertEquals(attempt, ok(post(creator, order + "/checkout", choice(method, amount))).path("attempt").path("id").asString());
            var form = stripe.attempts.get(attempt);
            assertEquals("WECHAT_PAY".equals(method) ? "wechat_pay" : "card", form.get("payment_method_types[0]"));
            stripe.attemptState(attempt, "complete", "paid", "APPLE_PAY".equals(method));
            notifyStripe(attempt);
            notifyStripe(attempt);
            var paid = ok(get(creator.client(), order + "/payment"));
            assertEquals("PAID", paid.path("order").path("payment").asString());
            assertEquals(method, paid.path("attempt").path("actualMethod").asString());
            assertEquals(amount, paid.path("attempt").path("amountMinor").asLong());
            assertEquals(2, paid.path("order").path("events").size());
        }
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE creator_id=?", Long.class, creator.id()));
    }

    @Test void onlySwitchesAfterConfirmedClosureAndCapturesTheSamePayPalAttemptOnce() throws Exception {
        var creator = creator();
        String order = create(creator);
        var initial = ok(post(creator, order + "/checkout", choice("WECHAT_PAY", 12500)));
        String previous = initial.path("attempt").path("id").asString();
        assertEquals(409, post(creator, order + "/checkout", choice("PAYPAL", 1700)).statusCode());

        var closed = ok(post(creator, order + "/checkout/close", Map.of("attemptId", previous)));
        assertEquals("EXPIRED", closed.path("attempt").path("status").asString());
        var opened = ok(post(creator, order + "/checkout", choice("PAYPAL", 1700)));
        String attempt = opened.path("attempt").path("id").asString();
        assertNotEquals(previous, attempt);
        assertEquals("17.00", paypal.checkoutAmounts.get(attempt));
        assertTrue(opened.path("checkoutUrl").asString().startsWith("https://www.sandbox.paypal.com/"));
        assertEquals(404, post(creator, order + "/checkout/capture", Map.of("attemptId", previous)).statusCode());
        assertEquals(404, post(creator(), order + "/checkout/capture", Map.of("attemptId", attempt)).statusCode());

        paypal.approve(attempt);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var capture = pool.submit(() -> post(creator, order + "/checkout/capture", Map.of("attemptId", attempt)));
            assertTrue(paypal.captureStarted.await(5, TimeUnit.SECONDS));
            assertEquals(409, post(creator, order + "/checkout/close", Map.of("attemptId", attempt)).statusCode());
            assertEquals(409, post(creator, order + "/checkout", choice("CARD", 1700)).statusCode());
            paypal.captureFinish.countDown();
            assertEquals("PAID", ok(capture.get(10, TimeUnit.SECONDS)).path("order").path("payment").asString());
        } finally {
            paypal.captureFinish.countDown();
            pool.shutdownNow();
        }
        notifyPayPal(attempt);
        assertEquals("PAID", ok(post(creator, order + "/checkout/capture", Map.of("attemptId", attempt)))
                .path("order").path("payment").asString());
        assertEquals("c" + attempt, paypal.captureKeys.get(attempt));
        assertEquals(2L, db.queryForObject("SELECT COUNT(*) FROM distribution_payment_attempt WHERE order_id=?",
                Long.class, order.substring(ORDERS.length() + 1)));
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE creator_id=?", Long.class, creator.id()));
    }

    @Test void duplicateConfirmedCardReturnKeepsReleasePaidAndPrincipalHistoryIntact() throws Exception {
        var creator = creator();
        String path = create(creator);
        String order = path.substring(ORDERS.length() + 1);
        var checkout = ok(post(creator, path + "/checkout", choice("CARD", 1700)));
        String attempt = checkout.path("attempt").path("id").asString();
        stripe.attemptState(attempt, "complete", "paid", false);
        notifyStripe(attempt);
        var payment = payments.financeOrder(order);
        String chargeId = "ch_finance123", caseId = "du_finance123", captureId = payment.intent();
        var charge = json.createObjectNode().put("id", chargeId).put("object", "charge").put("payment_intent", captureId)
                .put("status", "succeeded").put("livemode", false).put("paid", true).put("captured", true)
                .put("amount", 1700).put("amount_captured", 1700).put("currency", "usd").put("amount_refunded", 0)
                .put("refunded", false).put("balance_transaction", "txn_original");
        var dispute = json.createObjectNode().put("id", caseId).put("object", "dispute").put("charge", chargeId)
                .put("payment_intent", captureId).put("status", "lost").put("livemode", false)
                .put("amount", 1700).put("currency", "usd");
        var movements = dispute.putArray("balance_transactions");
        movements.add(principalMovement("txn_withdrawal", "adjustment", caseId, -1700));
        var financial = org.mockito.Mockito.mock(StripeCheckoutGateway.class);
        org.mockito.Mockito.when(financial.provider()).thenReturn(payment.provider());
        org.mockito.Mockito.when(financial.environment()).thenReturn(payment.environment());
        org.mockito.Mockito.when(financial.merchantId()).thenReturn(payment.merchant());
        org.mockito.Mockito.when(financial.retrieveCharge(chargeId)).thenReturn(charge);
        org.mockito.Mockito.when(financial.retrieveBalanceTransaction("txn_original"))
                .thenReturn(principalMovement("txn_original", "charge", chargeId, 1700));
        org.mockito.Mockito.when(financial.refundsForCharge(chargeId)).thenReturn(
                json.valueToTree(Map.of("object", "list", "has_more", false, "data", List.of())));
        org.mockito.Mockito.when(financial.disputesForCharge(chargeId)).thenAnswer(call ->
                json.valueToTree(Map.of("object", "list", "has_more", false, "data", List.of(dispute))));
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.support.JdbcTransactionManager(db.getDataSource()));
        var funds = new DistributionFinancialEvents(db, tx, payments, financial, paypalService, true);
        funds.stripeDispute(dispute, captureId).apply().run();
        assertEquals("FUNDS_LOST", ok(get(creator.client(), path)).path("payment").asString());
        assertEquals(1700L, db.queryForObject(
                "SELECT loss_minor FROM distribution_payment_financial_event WHERE order_id=?", Long.class, order));
        dispute.put("status", "won");
        movements.add(principalMovement("txn_returned", "adjustment", caseId, 1700));
        funds.stripeDispute(dispute, captureId).apply().run();
        assertEquals("PAID", ok(get(creator.client(), path)).path("payment").asString());
        funds.stripeDispute(dispute, captureId).apply().run();
        assertEquals("PAID", ok(get(creator.client(), path)).path("payment").asString());
        assertEquals("txn_returned", db.queryForObject(
                "SELECT return_id FROM distribution_payment_financial_event WHERE order_id=?", String.class, order));
        assertEquals(0, payments.finance().detail(order, "reviewer", true, true, false).refundedMinor());
    }

    private JsonNode principalMovement(String id, String type, String source, long amount) {
        return json.createObjectNode().put("object", "balance_transaction").put("id", id).put("type", type)
                .put("source", source).put("currency", "usd").put("amount", amount).put("fee", 0)
                .put("net", amount).put("status", "available").putNull("exchange_rate");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void financialRefundAndCompletionConvergeOnOnePayPalRelease(boolean refundBeforeCompletion) throws Exception {
        var creator = creator();
        String path = create(creator);
        String order = path.substring(ORDERS.length() + 1);
        var opened = ok(post(creator, path + "/checkout", choice("PAYPAL", 1700)));
        String attempt = opened.path("attempt").path("id").asString();
        String capture = paypal.captureId(attempt);
        String refund = "R" + attempt.substring(1);
        paypal.state.put(attempt, "COMPLETED"); // Supplier collected $17 independently of delivery order.
        if (!refundBeforeCompletion) notifyPayPal(attempt);
        var captureState = new java.util.concurrent.atomic.AtomicReference<>("PARTIALLY_REFUNDED");
        var resource = Map.of("id", refund, "status", "COMPLETED",
                "amount", Map.of("value", "7.00", "currency_code", "USD"),
                "supplementary_data", Map.of("related_ids", Map.of("capture_id", capture)));
        var scoped = new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX, "FIXTUREMERCHANT", "fixture-webhook",
                (method, url, headers, body) -> {
                    if (url.equals("/v2/payments/refunds/" + refund)) return json.valueToTree(resource);
                    if (url.equals("/v2/payments/captures/" + capture))
                        return json.valueToTree(Map.of("id", capture, "status", captureState.get(), "final_capture", true,
                                "payee", Map.of("merchant_id", "FIXTUREMERCHANT"),
                                "amount", Map.of("value", "17.00", "currency_code", "USD"),
                                "create_time", "2026-11-11T00:00:00Z", "update_time", "2026-11-12T01:00:00Z",
                                "supplementary_data", Map.of("related_ids", Map.of("order_id", paypal.orderId(attempt)))));
                    var nativeResponse = paypal.send(method, url, headers, body);
                    if (url.equals("/v2/checkout/orders/" + paypal.orderId(attempt)))
                        ((tools.jackson.databind.node.ObjectNode) nativeResponse.path("purchase_units").get(0)
                                .path("payments").path("captures").get(0)).put("status", captureState.get());
                    return nativeResponse;
                });
        doReturn(scoped).when(paypalService).gateway();
        processMoneyEvent("PAYMENT.CAPTURE.REFUNDED", Map.of("id", refund));
        processMoneyEvent("PAYMENT.CAPTURE.REFUNDED", Map.of("id", refund));
        assertEquals("PARTIALLY_REFUNDED", ok(get(creator.client(), path)).path("payment").asString());
        var finance = payments.finance().detail(order, "finance-reviewer", true, true, false);
        assertEquals(1700, finance.paidMinor());
        assertEquals(700, finance.refundedMinor());
        assertEquals(700, finance.unallocatedMinor());
        assertEquals(1, finance.receipts().size());
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE creator_id=?", Long.class, creator.id()));

        if (refundBeforeCompletion) {
            String late = processMoneyEvent("PAYMENT.CAPTURE.COMPLETED",
                    Map.of("id", capture, "supplementary_data", Map.of("related_ids", Map.of("order_id", paypal.orderId(attempt)))));
            assertEquals("PARTIALLY_REFUNDED", ok(get(creator.client(), path)).path("payment").asString());
            assertEquals("DONE", db.queryForObject("SELECT status FROM payment_webhook_inbox WHERE event_id=?", String.class, late));
        }
        captureState.set("REVERSED");
        processMoneyEvent("PAYMENT.CAPTURE.REVERSED", Map.of("id", capture));
        assertEquals("PAYMENT_REVIEW", ok(get(creator.client(), path)).path("payment").asString());
        assertEquals(700, payments.finance().detail(order, "finance-reviewer", true, true, false).refundedMinor());
        assertEquals(0L, db.queryForObject(
                "SELECT COALESCE(SUM(loss_minor),0) FROM distribution_payment_financial_event WHERE order_id=?", Long.class, order));
    }

    private String processMoneyEvent(String type, Map<String, ?> pointer) throws Exception {
        String eventId = "PP" + compactId();
        String event = json.writeValueAsString(Map.of("id", eventId, "event_type", type, "resource", pointer));
        var request = HttpRequest.newBuilder(uri("/api/public/paypal/webhook")).header("Content-Type", "application/json")
                .header("PAYPAL-AUTH-ALGO", "SHA256withRSA").header("PAYPAL-CERT-URL", "https://api-m.sandbox.paypal.com/cert")
                .header("PAYPAL-TRANSMISSION-ID", "fixture-event").header("PAYPAL-TRANSMISSION-SIG", "fixture-signature")
                .header("PAYPAL-TRANSMISSION-TIME", Instant.now().toString()).POST(HttpRequest.BodyPublishers.ofString(event)).build();
        int status = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        assertTrue(status == 200 || status == 204);
        assertTrue(paypalService.processNextEvent());
        return eventId;
    }

    @Test void completedButUnpaidStripeSessionPreventsSwitchingUntilItIsResolved() throws Exception {
        var creator = creator();
        String order = create(creator);
        var opened = ok(post(creator, order + "/checkout", choice("CARD", 1700)));
        String attempt = opened.path("attempt").path("id").asString();
        stripe.attemptState(attempt, "complete", "unpaid", false);
        var waiting = ok(post(creator, order + "/checkout/close", Map.of("attemptId", attempt)));
        assertEquals("PENDING", waiting.path("order").path("payment").asString());
        assertEquals("OPEN", waiting.path("attempt").path("status").asString());
        assertEquals(409, post(creator, order + "/checkout", choice("PAYPAL", 1700)).statusCode());
    }

    @Test void verifiedPayPalFinancialCallbacksStayOnTheReleaseAndPreserveCashAndDisputeFacts() throws Exception {
        var creator=creator();String order=create(creator);
        var opened=ok(post(creator,order+"/checkout",choice("PAYPAL",1700)));
        String attempt=opened.path("attempt").path("id").asString(),id=opened.path("order").path("id").asString();
        paypal.state.put(attempt,"COMPLETED");
        paypal.captureStates.put(attempt,"PARTIALLY_REFUNDED");
        String receipt="REFUND"+attempt.substring(6);
        paypal.financialResources.put("/v2/payments/refunds/"+receipt,json.valueToTree(Map.of("id",receipt,"status","COMPLETED",
            "amount",Map.of("value","6.00","currency_code","USD"),"supplementary_data",Map.of("related_ids",Map.of("capture_id",paypal.captureId(attempt))))));
        notifyPayPalFinancial("PAYMENT.CAPTURE.REFUNDED",receipt);
        notifyPayPalFinancial("PAYMENT.CAPTURE.REFUNDED",receipt);
        assertEquals("PARTIALLY_REFUNDED",ok(get(creator.client(),order)).path("payment").asString());
        assertEquals(600,db.queryForObject("SELECT refunded_minor FROM distribution_payment WHERE order_id=?",Integer.class,id));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM distribution_refund WHERE order_id=?",Integer.class,id));
        String dispute="PP-D-"+compactId();
        paypal.financialResources.put("/v1/customer/disputes/"+dispute,json.valueToTree(Map.of("dispute_id",dispute,"status","UNDER_REVIEW",
            "update_time","2026-11-12T01:00:00Z","dispute_amount",Map.of("value","11.00","currency_code","USD"),
            "disputed_transactions",List.of(Map.of("seller_transaction_id",paypal.captureId(attempt))))));
        notifyPayPalFinancial("CUSTOMER.DISPUTE.UPDATED",dispute);
        assertEquals("PAYMENT_REVIEW",ok(get(creator.client(),order)).path("payment").asString());
        assertEquals(600,db.queryForObject("SELECT refunded_minor FROM distribution_payment WHERE order_id=?",Integer.class,id));
        assertEquals(0,db.queryForObject("SELECT SUM(loss_minor) FROM distribution_payment_financial_event WHERE order_id=?",Long.class,id));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE id=?",Integer.class,id));
    }

    private void notifyPayPalFinancial(String type,String resource) throws Exception {
        String event=json.writeValueAsString(Map.of("id","PP"+compactId(),"event_type",type,"resource",Map.of("id",resource)));
        var request=HttpRequest.newBuilder(uri("/api/public/paypal/webhook")).header("Content-Type","application/json")
            .header("PAYPAL-AUTH-ALGO","SHA256withRSA").header("PAYPAL-CERT-URL","https://api.sandbox.paypal.com/fixture-cert")
            .header("PAYPAL-TRANSMISSION-ID","fixture-event").header("PAYPAL-TRANSMISSION-SIG","fixture-signature")
            .header("PAYPAL-TRANSMISSION-TIME",Instant.now().toString()).POST(HttpRequest.BodyPublishers.ofString(event)).build();
        ok(HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString()));
        assertTrue(paypalService.processNextEvent());
    }

    private void notifyStripe(String attempt) throws Exception {
        String event = json.writeValueAsString(Map.of("id", "evt_" + compactId(), "object", "event",
                "api_version", "2025-03-31.basil", "livemode", false, "type", "checkout.session.completed",
                "data", Map.of("object", Map.of("id", stripe.sessionId(attempt)))));
        String signature = StripeCheckoutGatewayTest.signature(event, "whsec_isolated_distribution", Instant.now().getEpochSecond());
        var request = HttpRequest.newBuilder(uri("/api/public/stripe/webhook")).header("Content-Type", "application/json")
                .header("Stripe-Signature", signature).POST(HttpRequest.BodyPublishers.ofString(event)).build();
        ok(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()));
        assertTrue(stripeService.processNextEvent());
    }

    private void notifyPayPal(String attempt) throws Exception {
        String event = json.writeValueAsString(Map.of("id", "PP" + compactId(), "event_type", "PAYMENT.CAPTURE.COMPLETED",
                "resource", Map.of("id", paypal.captureId(attempt), "supplementary_data",
                        Map.of("related_ids", Map.of("order_id", paypal.orderId(attempt))))));
        var request = HttpRequest.newBuilder(uri("/api/public/paypal/webhook")).header("Content-Type", "application/json")
                .header("PAYPAL-AUTH-ALGO", "SHA256withRSA").header("PAYPAL-CERT-URL", "https://api-m.sandbox.paypal.com/cert")
                .header("PAYPAL-TRANSMISSION-ID", "fixture-event").header("PAYPAL-TRANSMISSION-SIG", "fixture-signature")
                .header("PAYPAL-TRANSMISSION-TIME", Instant.now().toString()).POST(HttpRequest.BodyPublishers.ofString(event)).build();
        int status = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        assertTrue(status == 200 || status == 204, "Unexpected PayPal callback status: " + status);
        assertTrue(paypalService.processNextEvent());
    }

    private record Creator(HttpClient client, String csrf, String id, String work, String asset) {}
    private Creator creator() throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String csrf = ok(get(client, "/api/public/csrf")).path("token").asString();
        String owner = ok(send(client, "POST", "/api/public/session", Map.of(), csrf)).path("creatorId").asString();
        db.update("""
                INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at)
                VALUES (?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, compactId().repeat(2), owner);
        var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "多渠道支付测试"));
        var audio = ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(16036)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(16000).array();
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(audio));
        db.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        return new Creator(client, csrf, owner, work.id(), asset.id());
    }

    private String create(Creator creator) throws Exception {
        return ORDERS + "/" + ok(post(creator, ORDERS, Map.of("workId", creator.work(), "assetId", creator.asset(),
                "platforms", List.of("spotify", "apple"), "requestKey", UUID.randomUUID().toString(),
                "termsVersion", DistributionService.SERVICE_AGREEMENT))).path("id").asString();
    }
    private static Map<String, Object> choice(String method, long amount) { return Map.of("method", method, "amountMinor", amount); }
    private static String compactId() { return UUID.randomUUID().toString().replace("-", ""); }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port).resolve(path); }
    private HttpResponse<String> get(HttpClient client, String path) throws Exception { return send(client, "GET", path, null, null); }
    private HttpResponse<String> post(Creator creator, String path, Object payload) throws Exception {
        return send(creator.client(), "POST", path, payload, creator.csrf());
    }
    private HttpResponse<String> send(HttpClient client, String method, String path, Object payload, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Accept", "application/json");
        if (csrf != null) request.header("X-XSRF-TOKEN", csrf);
        if (payload != null) request.header("Content-Type", "application/json");
        var body = payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return client.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    private final class PayPalFixture {
        final Map<String, String> checkoutAmounts = new ConcurrentHashMap<>();
        final CountDownLatch captureStarted = new CountDownLatch(1);
        final CountDownLatch captureFinish = new CountDownLatch(1);
        final Map<String, String> captureKeys = new ConcurrentHashMap<>();
        private final Map<String, String> state = new ConcurrentHashMap<>();
        final Map<String, String> captureStates = new ConcurrentHashMap<>();
        final Map<String, JsonNode> financialResources = new ConcurrentHashMap<>();
        String orderId(String attempt) { return attempt; }
        String captureId(String attempt) { return "C" + attempt.substring(1); }

        void approve(String attempt) { state.put(attempt, "APPROVED"); }

        JsonNode send(String method, String path, Map<String, String> headers, String body) {
            if (path.equals("/v1/notifications/verify-webhook-signature")) {
                assertEquals("fixture-signature", json.readTree(body).path("transmission_sig").asString());
                return json.valueToTree(Map.of("verification_status", "SUCCESS"));
            }
            if (path.equals("/v2/checkout/orders")) {
                var payload = json.readTree(body);
                var purchase = payload.path("purchase_units").get(0);
                String reference = purchase.path("custom_id").asString();
                assertEquals(reference, headers.get("PayPal-Request-Id"));
                assertEquals("USD", purchase.path("amount").path("currency_code").asString());
                String attempt = reference.substring(2);
                checkoutAmounts.putIfAbsent(attempt, purchase.path("amount").path("value").asString());
                assertTrue(payload.path("payment_source").path("paypal").path("experience_context")
                        .path("return_url").asString().endsWith("?checkout=paypal-return&attempt=" + attempt));
                state.putIfAbsent(attempt, "CREATED");
                return snapshot(attempt);
            }
            if (financialResources.containsKey(path)) return financialResources.get(path);
            if (path.startsWith("/v2/payments/captures/")) {
                String capture=path.substring(path.lastIndexOf('/')+1);
                String attempt=checkoutAmounts.keySet().stream().filter(id -> captureId(id).equals(capture)).findFirst().orElseThrow();
                return json.valueToTree(Map.of("id",capture,"status",captureStates.getOrDefault(attempt,"COMPLETED"),
                    "amount",Map.of("value",checkoutAmounts.get(attempt),"currency_code","USD"),"final_capture",true,
                    "payee",Map.of("merchant_id","FIXTUREMERCHANT"),"supplementary_data",Map.of("related_ids",Map.of("order_id",orderId(attempt))),
                    "create_time","2026-11-11T00:00:00Z","update_time","2026-11-12T01:00:00Z"));
            }
            String attempt = path.split("/")[4];
            if (path.endsWith("/capture")) {
                captureKeys.put(attempt, headers.get("PayPal-Request-Id"));
                captureStarted.countDown();
                try { assertTrue(captureFinish.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                state.put(attempt, "COMPLETED");
            }
            return snapshot(attempt);
        }

        private JsonNode snapshot(String attempt) {
            String status = state.get(attempt);
            var amount = Map.of("value", checkoutAmounts.get(attempt), "currency_code", "USD");
            List<?> captures = "COMPLETED".equals(status)
                    ? List.of(Map.of("id", captureId(attempt), "status", captureStates.getOrDefault(attempt,"COMPLETED"), "amount", amount)) : List.of();
            return json.valueToTree(Map.of("id", orderId(attempt), "status", status,
                    "purchase_units", List.of(Map.of("custom_id", "dp" + attempt, "amount", amount,
                            "payee", Map.of("merchant_id", "FIXTUREMERCHANT"), "payments", Map.of("captures", captures))),
                    "links", List.of(Map.of("rel", "approve", "href", "https://www.sandbox.paypal.com/checkoutnow?token=" + attempt))));
        }
    }
}
