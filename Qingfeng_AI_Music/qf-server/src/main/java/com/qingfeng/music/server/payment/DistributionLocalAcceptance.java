package com.qingfeng.music.server.payment;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionChannels;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionChannels;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionRepository;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.server.operations.DistributionOperationsBackend;
import com.qingfeng.music.work.api.WorkApi;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.util.ReflectionUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The fixture owns all writable data and both provider transports. */
public final class DistributionLocalAcceptance implements AutoCloseable, DistributionOperationsBackend {
    private static final String STRIPE_ACCOUNT = "acct_distribution123456";
    private static final String PAYPAL_MERCHANT = "FIXTUREMERCHANT";
    private static final String PAYPAL_WEBHOOK = "fixture-webhook";
    private final String stripeSecret = "whsec_" + UUID.randomUUID();
    private final String paypalSignature = UUID.randomUUID().toString();
    private final ObjectMapper json = new ObjectMapper();
    private final StripeFixture stripeFixture = new StripeFixture();
    private final PayPalFixture paypalFixture = new PayPalFixture();
    private final HikariDataSource source;
    private final JdbcTemplate db;
    private final DistributionService distribution;
    private final DistributionPayments payments;
    private final DistributionCheckoutAttempts attempts;
    private final StripePaymentService stripe;
    private final PayPalPaymentService paypal;

    public DistributionLocalAcceptance(WorkApi works, GenerationApi generations, MediaApi media, CoverApi covers) {
        var config = new HikariConfig();
        config.setPoolName("DistributionAcceptance");
        config.setJdbcUrl("jdbc:h2:mem:distribution_acceptance_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(3);
        config.setMaxLifetime(0);
        source = new HikariDataSource(config);
        db = new JdbcTemplate(source);
        try {
            var scripts = List.of("distribution-local-acceptance.sql",
                    "db/distribution/V1__orders_and_payments.sql", "db/distribution/V2__operations_workbench.sql",
                    "db/distribution/V3__channel_management.sql", "db/distribution/V4__checkout_attempts.sql",
                    "db/distribution/V5__review_and_delivery_details.sql",
                    "db/distribution/V6__channel_refunds_and_payment_checks.sql", "db/distribution/V7__cover_sources.sql",
                    "db/distribution/V8__wechat_qr_checkout.sql", "db/distribution/V9__payment_financial_events.sql");
            new ResourceDatabasePopulator(scripts.stream().map(ClassPathResource::new).toArray(ClassPathResource[]::new)).execute(source);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var defaults = DistributionService.previewCatalog();
            var localOffers = defaults.platforms().stream().map(offer -> "apple".equals(offer.id())
                    ? new DistributionService.Offer(offer.id(), offer.priceMinor(), 1) : offer).toList();
            var catalog = new DistributionService.Catalog(defaults.currency(), localOffers, defaults.paymentTermsVersion(),
                    defaults.authorizationVersion(), defaults.paymentTermsUrl(), defaults.authorizationUrl(), defaults.revision());
            var channels = new DistributionChannels(new JdbcDistributionChannels(db, tx), Clock.systemUTC(),
                    catalog.platforms().stream().map(offer -> new DistributionChannels.Channel(offer.id(), true, offer.priceMinor(), "", offer.usdPriceMinor())).toList());
            distribution = new DistributionService(new JdbcDistributionRepository(db, tx), works, generations, media, covers,
                    Clock.systemUTC(), catalog, channels, false);

            var inbox = new PaymentInbox(db, tx);
            var environment = new StandardEnvironment();
            var paymentCatalog = new PaymentCatalog(environment);
            // Only the isolated schema is available to the payment fence.
            var ledger = new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db, tx), db, tx);
            var stripeGateway = new StripeCheckoutGateway(json, stripeFixture::send, STRIPE_ACCOUNT, stripeSecret);
            stripe = new StripePaymentService(db, tx, ledger, paymentCatalog, stripeGateway, json, inbox, environment);
            paypal = new PayPalPaymentService(db, tx, ledger, paymentCatalog, environment);
            configure(paypal, Map.of("enabled", true, "environment", "sandbox", "clientId", "fixture-client",
                    "clientSecret", "fixture-secret", "merchantId", PAYPAL_MERCHANT, "webhookId", PAYPAL_WEBHOOK,
                    "returnBase", "https://cheerfulmusic.com/account", "sharedGateway",
                    new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,
                            PAYPAL_MERCHANT, PAYPAL_WEBHOOK, paypalFixture::send)));
            paypal.infrastructure(inbox, null);

            var localBeans = new StaticListableBeanFactory();
            localBeans.addBean("stripe", stripe);
            payments = new DistributionPayments(db, tx, distribution, stripeGateway, localBeans.getBeanProvider(StripePaymentService.class));
            configure(payments, Map.of("accepting", true, "stripeEnabled", true));
            attempts = new DistributionCheckoutAttempts(db, tx, distribution, payments, stripeGateway, paypal,
                    "WECHAT_PAY,CARD,APPLE_PAY,PAYPAL", "");
            localBeans.addBean("attempts", attempts);
            var attemptProvider = localBeans.getBeanProvider(DistributionCheckoutAttempts.class);
            payments.checkoutAttempts(attemptProvider);
            stripe.releaseAttempts(attemptProvider);
            paypal.releaseAttempts(attemptProvider);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private static void configure(Object target, Map<String, ?> fields) {
        fields.forEach((name, value) -> {
            var field = java.util.Objects.requireNonNull(ReflectionUtils.findField(target.getClass(), name), name);
            ReflectionUtils.makeAccessible(field);
            ReflectionUtils.setField(field, target, value);
        });
    }

    @Override public DistributionService distribution() { return distribution; }
    @Override public DistributionPayments payments() { return payments; }
    public DistributionCheckoutAttempts attempts() { return attempts; }

    @Override public void rememberOperator(String id, String name) {
        db.update("MERGE INTO ops_staff (id,display_name) KEY(id) VALUES (?,?)", id, name);
    }

    @Override public String prepareRefundFixture(String orderId, long amountMinor) {
        var order = payments.financeOrder(orderId);
        if (order.intent() == null || !"PAID".equals(order.status()) || amountMinor <= 0 || amountMinor > order.amount())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "本地测试回执需要已核验的验收支付。");
        String reference = UUID.randomUUID().toString().replace("-", "");
        if ("PAYPAL_SANDBOX".equals(order.provider())) {
            paypalFixture.refunds.put(reference, json.valueToTree(Map.of("id", reference, "status", "COMPLETED",
                    "amount", Map.of("value", java.math.BigDecimal.valueOf(amountMinor, 2).toPlainString(), "currency_code", order.currency()),
                    "supplementary_data", Map.of("related_ids", Map.of("capture_id", order.intent())))));
            return reference;
        }
        String id = "re_local_" + reference;
        stripeFixture.refunds.put(id, json.valueToTree(Map.of("id", id, "status", "succeeded",
                "amount", amountMinor, "currency", order.currency(), "payment_intent", order.intent(), "livemode", false)));
        return id;
    }

    public void registerCreator(String owner) {
        // The HTTP layer already authenticated this creator. These rows only satisfy the isolated payment fence.
        db.update("MERGE INTO creator(id) KEY(id) VALUES(?)", owner);
        db.update("MERGE INTO creator_google_identity(creator_id) KEY(creator_id) VALUES(?)", owner);
    }

    public synchronized DistributionCheckoutAttempts.Checkout readPayment(String owner, String orderId) {
        return attempts.read(owner, orderId);
    }

    public synchronized DistributionCheckoutAttempts.Checkout complete(String owner, String orderId,
                                                                         String method, long amountMinor) {
        if (distribution.get(owner, orderId).payment() == DistributionOrder.Payment.PAID)
            return attempts.read(owner, orderId);

        var checkout = attempts.checkout(owner, orderId, method, amountMinor);
        String attempt = checkout.attempt().id();
        boolean isPayPal = "PAYPAL".equals(method);
        try {
            String eventId = isPayPal ? completePayPal(attempt) : completeStripe(attempt, method);
            var status = db.queryForList("SELECT status FROM payment_webhook_inbox WHERE event_id=?", String.class, eventId);
            if (!status.equals(List.of("DONE")) || distribution.get(owner, orderId).payment() != DistributionOrder.Payment.PAID)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "模拟回调未完成，发行订单未确认支付");
            return attempts.read(owner, orderId);
        } finally {
            if (distribution.get(owner, orderId).payment() != DistributionOrder.Payment.PAID) {
                if (isPayPal) paypalFixture.paid.remove(attempt);
                else stripeFixture.attemptState(attempt, "open", "unpaid", false);
            }
        }
    }

    private String completeStripe(String attempt, String method) {
        stripeFixture.attemptState(attempt, "complete", "paid", "APPLE_PAY".equals(method));
        String id = "evt_" + attempt;
        String event = json.writeValueAsString(Map.of("id", id, "object", "event", "api_version", "2025-03-31.basil",
                "livemode", false, "type", "checkout.session.completed", "data",
                Map.of("object", Map.of("id", stripeFixture.sessionId(attempt)))));
        var body = event.getBytes(StandardCharsets.UTF_8);
        final String signature;
        try {
            long timestamp = Instant.now().getEpochSecond();
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stripeSecret.getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
            var digest = mac.doFinal((timestamp + "." + event).getBytes(StandardCharsets.UTF_8));
            signature = "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not sign the local Stripe fixture", failure);
        }
        stripe.webhook(signature, body);
        stripe.webhook(signature, body);
        stripe.processNextEvent();
        return id;
    }

    private String completePayPal(String attempt) {
        paypalFixture.paid.add(attempt);
        String id = "local_callback_" + attempt;
        var body = json.writeValueAsBytes(Map.of("id", id, "event_type", "PAYMENT.CAPTURE.COMPLETED",
                "resource", Map.of("id", paypalFixture.captureId(attempt), "supplementary_data",
                        Map.of("related_ids", Map.of("order_id", attempt)))));
        var headers = new PayPalCheckoutGateway.WebhookHeaders("SHA256withRSA",
                "https://api.sandbox.paypal.com/v1/notifications/certs/fixture", id, paypalSignature, Instant.now().toString());
        paypal.webhook(headers, body);
        paypal.webhook(headers, body);
        paypal.processNextEvent();
        return id;
    }

    @Override public void close() { source.close(); }

    private final class StripeFixture {
        private static final String SESSIONS = "/checkout/sessions";
        private final Map<String, Map<String, String>> orders = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> sessions = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> refunds = new ConcurrentHashMap<>();

        String sessionId(String attempt) { return "cs_" + attempt; }

        JsonNode send(String method, String path, Map<String, String> fields) {
            if ("GET".equals(method) && path.startsWith("/refunds/")) {
                var refund = refunds.get(path.substring("/refunds/".length()));
                if (refund != null) return refund;
            }
            if ("GET".equals(method) && "/account".equals(path))
                return json.valueToTree(Map.of("id", STRIPE_ACCOUNT, "country", "GB", "charges_enabled", true));
            if ("POST".equals(method) && SESSIONS.equals(path)) {
                String reference = fields.get("client_reference_id");
                if (reference == null || !reference.startsWith("distpay_"))
                    throw new IllegalArgumentException("A distribution payment attempt is required");
                String attempt = reference.substring("distpay_".length());
                orders.putIfAbsent(attempt, Map.copyOf(fields));
                return sessions.computeIfAbsent(sessionId(attempt), key -> snapshot(attempt, "open", "unpaid", false));
            }
            if (path.startsWith(SESSIONS + "/")) {
                String resource = path.substring(SESSIONS.length() + 1);
                if ("GET".equals(method) && sessions.containsKey(resource)) return sessions.get(resource);
                if ("POST".equals(method) && resource.endsWith("/expire")) {
                    String key = resource.substring(0, resource.length() - "/expire".length());
                    if (sessions.containsKey(key) && "open".equals(sessions.get(key).path("status").asString())) {
                        attemptState(key.substring(3), "expired", "unpaid", false);
                        return sessions.get(key);
                    }
                }
            }
            throw new StripeCheckoutGateway.StripeRemoteException(404);
        }

        void attemptState(String attempt, String status, String payment, boolean applePay) {
            sessions.put(sessionId(attempt), snapshot(attempt, status, payment, applePay));
        }

        private JsonNode snapshot(String attempt, String status, String payment, boolean applePay) {
            var fields = orders.get(attempt);
            String reference = fields.get("client_reference_id");
            var details = Map.of("type", "card", "card", Map.of("wallet", Map.of("type", applePay ? "apple_pay" : "")));
            var charge = Map.of("id", "ch_" + attempt, "payment_method_details", details);
            return json.valueToTree(Map.ofEntries(
                    Map.entry("id", sessionId(attempt)), Map.entry("metadata", Map.of("order_id", reference)),
                    Map.entry("client_reference_id", reference), Map.entry("livemode", false), Map.entry("mode", "payment"),
                    Map.entry("currency", fields.get("line_items[0][price_data][currency]")),
                    Map.entry("amount_total", Integer.parseInt(fields.get("line_items[0][price_data][unit_amount]"))),
                    Map.entry("status", status), Map.entry("payment_status", payment),
                    Map.entry("url", "https://checkout.stripe.com/c/pay/" + sessionId(attempt)),
                    Map.entry("payment_intent", Map.of("id", "pi_" + attempt, "latest_charge", charge))));
        }
    }

    private final class PayPalFixture {
        private static final String ORDERS = "/v2/checkout/orders";
        private final Map<String, JsonNode> amounts = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> refunds = new ConcurrentHashMap<>();
        private final Set<String> paid = ConcurrentHashMap.newKeySet();

        String captureId(String attempt) { return "C" + attempt.substring(1); }

        JsonNode send(String method, String path, Map<String, String> headers, String body) {
            if ("GET".equals(method) && path.startsWith("/v2/payments/refunds/")) {
                var refund = refunds.get(path.substring("/v2/payments/refunds/".length()));
                if (refund != null) return refund;
            }
            if (path.equals("/v1/notifications/verify-webhook-signature")) {
                var verification = json.readTree(body);
                boolean valid = paypalSignature.equals(verification.path("transmission_sig").asString())
                        && PAYPAL_WEBHOOK.equals(verification.path("webhook_id").asString());
                return json.valueToTree(Map.of("verification_status", valid ? "SUCCESS" : "FAILURE"));
            }
            if ("POST".equals(method) && ORDERS.equals(path)) {
                var purchase = json.readTree(body).path("purchase_units").get(0);
                String attempt = purchase.path("custom_id").asString().substring(2);
                amounts.putIfAbsent(attempt, purchase.path("amount"));
                return snapshot(attempt);
            }
            if ("GET".equals(method) && path.startsWith(ORDERS + "/"))
                return snapshot(path.substring(ORDERS.length() + 1));
            throw new IllegalArgumentException("Unexpected PayPal fixture operation: " + method + " " + path);
        }

        private JsonNode snapshot(String attempt) {
            var amount = amounts.get(attempt);
            boolean completed = paid.contains(attempt);
            List<?> captures = completed ? List.of(Map.of("id", captureId(attempt), "status", "COMPLETED", "amount", amount)) : List.of();
            return json.valueToTree(Map.of("id", attempt, "status", completed ? "COMPLETED" : "CREATED", "purchase_units",
                    List.of(Map.of("custom_id", "dp" + attempt, "amount", amount, "payee", Map.of("merchant_id", PAYPAL_MERCHANT),
                            "payments", Map.of("captures", captures))), "links",
                    List.of(Map.of("rel", "approve", "href", "https://www.sandbox.paypal.com/checkoutnow?token=" + attempt))));
        }
    }
}
