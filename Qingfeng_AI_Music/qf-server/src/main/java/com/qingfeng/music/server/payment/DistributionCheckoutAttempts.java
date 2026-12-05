package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Manages provider attempts while the release order and its verified payment remain one-to-one. */
@Service
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = {"qingfeng.distribution.enabled", "qingfeng.distribution.multichannel.enabled"}, havingValue = "true")
public final class DistributionCheckoutAttempts {
    static final String STRIPE_PREFIX = "distpay_";
    static final String PAYPAL_PREFIX = "dp";
    private static final Set<String> SWITCHABLE = Set.of("EXPIRED", "FAILED", "CLOSED");
    private static final String ACTIVE = """
            FROM distribution_payment p JOIN distribution_payment_attempt a ON a.id=p.active_attempt_id
            """;
    private static final Duration SAFE_REPLAY = Duration.ofHours(1);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DistributionService releases;
    private final DistributionPayments payments;
    private final StripeCheckoutGateway stripe;
    private final PayPalPaymentService paypal;
    private final Set<Method> enabledMethods;
    private final Map<String, Integer> usdPrices;
    private final ObjectMapper json = new ObjectMapper();

    enum Method {
        WECHAT_PAY("CNY"), CARD("USD"), APPLE_PAY("USD"), PAYPAL("USD");
        final String currency;
        Method(String currency) { this.currency = currency; }
    }

    public record Option(String method, String currency, long amountMinor, Map<String, Integer> platformAmounts) {}
    public record Attempt(String id, String method, String currency, long amountMinor, String status,
                          String actualMethod, Map<String, Integer> platformAmounts) {}
    public record Checkout(DistributionOrder order, Attempt attempt, List<Option> options, String checkoutUrl,
                           boolean captureReady, String wechatQrData) {
        Checkout(DistributionOrder order, Attempt attempt, List<Option> options, String checkoutUrl, boolean captureReady) {
            this(order, attempt, options, checkoutUrl, captureReady, null);
        }
    }

    private record Scope(String provider, String merchant, String environment) {}
    private record Row(String id, String orderId, String owner, Method method, Scope scope, String currency, long amount,
                       String status, String remote, String transaction, Instant created, Instant captureStarted,
                       String actualMethod, String platformAmounts, boolean wechatQr) {}
    private record Parent(String status, String legacySession, String activeId, String failure) {}

    DistributionCheckoutAttempts(JdbcTemplate db, TransactionTemplate tx, DistributionService releases,
                                 DistributionPayments payments, StripeCheckoutGateway stripe, PayPalPaymentService paypal,
                                 @Value("${qingfeng.distribution.multichannel.methods:}") String methods,
                                 @Value("${qingfeng.distribution.multichannel.usd-prices:}") String prices) {
        this.db = db;
        this.tx = tx;
        this.releases = releases;
        this.payments = payments;
        this.stripe = stripe;
        this.paypal = paypal;
        this.enabledMethods = Set.copyOf(Arrays.stream(methods.split(",")).map(String::strip)
                .filter(value -> !value.isEmpty()).map(Method::valueOf).toList());
        var legacyPrices = new LinkedHashMap<>(parsePrices(prices));
        // Older orders without a USD snapshot retain the pre-existing fallback prices.
        DistributionService.DOMESTIC_PLATFORM_IDS.forEach(id -> legacyPrices.putIfAbsent(id, 447));
        DistributionService.OVERSEAS_PLATFORM_IDS.forEach(id -> legacyPrices.putIfAbsent(id, 596));
        this.usdPrices = Map.copyOf(legacyPrices);
    }

    private static Map<String, Integer> parsePrices(String prices) {
        var result = new LinkedHashMap<String, Integer>();
        if (prices.isBlank()) return result;
        for (String entry : prices.split(",", -1)) {
            var values = entry.strip().split("=", -1);
            if (values.length != 2 || !DistributionService.PLATFORM_IDS.contains(values[0])
                    || !values[1].matches("[1-9][0-9]{0,5}")
                    || result.putIfAbsent(values[0], Integer.parseInt(values[1])) != null)
                throw new IllegalStateException("Configure unique USD distribution prices in cents.");
        }
        return Map.copyOf(result);
    }

    public List<Option> options(String owner, List<String> platformIds) {
        var lookup = payments.catalog().platforms();
        var platforms = lookup.stream().filter(offer -> platformIds.contains(offer.id()))
                .map(offer -> new DistributionOrder.Platform(offer.id(), offer.priceMinor(),
                        DistributionOrder.Progress.WAITING_REVIEW, null, null, offer.usdPriceMinor())).toList();
        return platforms.isEmpty() || platforms.size() != platformIds.size() ? List.of() : optionsFor(owner, platforms);
    }

    private List<Option> optionsFor(String owner, List<DistributionOrder.Platform> platforms) {
        return Arrays.stream(Method.values()).filter(method -> available(owner, method)).map(method -> quote(platforms, method))
                .filter(Objects::nonNull).toList();
    }

    private Option quote(List<DistributionOrder.Platform> platforms, Method method) {
        var amounts = new LinkedHashMap<String, Integer>();
        for (var platform : platforms) {
            Integer usdAmount = platform.usdPriceMinor();
            Integer amount = method == Method.WECHAT_PAY ? Integer.valueOf(platform.priceMinor())
                    : usdAmount == null ? usdPrices.get(platform.id()) : usdAmount;
            if (amount == null) return null;
            amounts.put(platform.id(), amount);
        }
        long total = amounts.values().stream().mapToLong(Integer::longValue).sum();
        return total == 0 ? null : new Option(method.name(), method.currency, total, amounts);
    }

    boolean accepting(String owner) { return Arrays.stream(Method.values()).anyMatch(method -> available(owner, method)); }

    private boolean available(String owner, Method method) {
        return enabledMethods.contains(method)
                && (payments.pilotActive() ? payments.pilotAccepting(owner, method) : payments.acceptingNewOrders())
                && (method == Method.PAYPAL ? paypal.distributionPurchasingReady() : payments.stripePurchasingReady());
    }

    public Checkout read(String owner, String id) {
        var order = releases.get(owner, id);
        var attempt = active(owner, id);
        if (attempt != null && order.payment() == DistributionOrder.Payment.PENDING) checkLinked(attempt);
        if (attempt == null) payments.refresh(owner, id);
        return view(owner, id, null, false);
    }

    public Checkout checkout(String owner, String id, String methodName, long expectedAmount) {
        return checkout(owner, id, methodName, expectedAmount, false);
    }

    public Checkout checkout(String owner, String id, String methodName, long expectedAmount, boolean wechatQr) {
        if(payments.checkoutPaused()) return read(owner,id);
        var method = method(methodName);
        payments.requirePilotOwner(owner);
        if (payments.singleOrderPilot() && (!payments.pilotMethod(method) || !payments.pilotOrder(owner, id)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请使用本次验收单指定的付款方式。");
        payments.requireVerifiedIdentity(owner);
        var current = releases.get(owner, id);
        if (current.payment() != DistributionOrder.Payment.PENDING) return view(owner, id, null, false);
        var attempt = tx.execute(transaction -> reserve(owner, id, method, expectedAmount, wechatQr));
        if (attempt == null) {
            if (active(owner, id) != null || releases.get(owner, id).payment() != DistributionOrder.Payment.PENDING)
                return view(owner, id, null, false);
            if (method != Method.WECHAT_PAY || current.totalMinor() != expectedAmount)
                throw conflict("请先核对原微信支付记录。");
            var old = payments.checkout(owner, id, wechatQr);
            return new Checkout(old.order(), null, optionsFor(owner, old.order().platforms()), old.checkoutUrl(), false, old.wechatQrData());
        }
        if ("CAPTURING".equals(attempt.status())) {
            checkLinked(attempt);
            return view(owner, id, null, false);
        }
        try {
            requireScope(attempt);
            return attempt.method() == Method.PAYPAL ? openPayPal(attempt) : openStripe(attempt);
        } catch (StripeCheckoutGateway.StripeRemoteException ex) {
            markUncertain(attempt);
            throw unavailable("暂时无法核对支付。请保留原订单，稍后重试。");
        }
    }

    private Row reserve(String owner, String id, Method method, long expectedAmount, boolean wechatQr) {
        var parent = lock(owner, id);
        if (!"PENDING".equals(parent.status())) return null;
        if (parent.activeId() == null) {
            if (parent.legacySession() != null) return null;
            if (DistributionPayments.CHECKOUT_RESULT_UNKNOWN.equals(parent.failure()))
                throw conflict("支付创建结果待核对，请联系支持。");
        }
        var current = active(owner, id);
        if (current != null && !SWITCHABLE.contains(current.status())) {
            if (current.method() != method || current.amount() != expectedAmount)
                throw conflict("请先结束或核对当前付款，再切换支付方式。");
            if (current.remote() == null && !replayable(current.created())) {
                throw conflict("支付创建结果待核对，请联系支持。");
            }
            if (current.remote() == null && !available(owner, method))
                throw unavailable("新支付暂未开放，已有支付仍可刷新核对。");
            return current;
        }
        if (payments.singleOrderPilot() && current != null) throw conflict("本次仅验收一笔付款，请核对原付款记录。");
        if (!available(owner, method)) throw unavailable("此支付方式暂未开放。");
        var order = releases.get(owner, id);
        var quote = quote(order.platforms(), method);
        if (quote == null || quote.amountMinor() != expectedAmount)
            throw conflict("报价已更新，请刷新后重新确认。");
        var scope = scope(method);
        String attempt = UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO distribution_payment_attempt
                (id,order_id,method,provider,merchant,environment,currency,amount_minor,platform_amounts,wechat_qr,status,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,'CREATING',CURRENT_TIMESTAMP(6))
                """, attempt, id, method.name(), scope.provider(), scope.merchant(), scope.environment(), quote.currency(),
                quote.amountMinor(), json.writeValueAsString(quote.platformAmounts()), method == Method.WECHAT_PAY && wechatQr);
        db.update("""
                UPDATE distribution_payment SET active_attempt_id=?, provider=?, merchant=?, environment=?, currency=?,
                amount_minor=?, failure_code=NULL WHERE order_id=?
                """, attempt, scope.provider(), scope.merchant(), scope.environment(), quote.currency(), quote.amountMinor(), id);
        return active(owner, id);
    }

    private Checkout openStripe(Row row) {
        if (row.wechatQr()) {
            var intent = row.remote() == null ? stripe.createDistributionWeChatQr(STRIPE_PREFIX + row.id(), row.amount(), row.currency())
                    : stripe.retrievePaymentIntent(row.remote());
            var qr = verifyQr(row, intent);
            applyQr(row, qr);
            return view(row.owner(), row.orderId(), row.id(), null, false, qr.qrData());
        }
        JsonNode session = row.remote() == null
                ? stripe.createDistributionAttempt(row.orderId(), STRIPE_PREFIX + row.id(), row.amount(), row.currency(),
                        row.method() == Method.WECHAT_PAY ? "wechat_pay" : "card")
                : stripe.retrieveSession(row.remote());
        var state = stripeResult(row, session, "");
        String url = session.path("url").asString("");
        return view(row.owner(), row.orderId(), row.id(), "OPEN".equals(state) && "open".equals(session.path("status").asString())
                && StripePaymentService.trustedCheckoutUrl(url) ? url : null, false);
    }

    private Checkout openPayPal(Row row) {
        var gateway = paypal.gateway();
        if (row.remote() == null) {
            String returnPage = paypal.distributionReturnPage(row.orderId());
            try {
                var created = gateway.create(PAYPAL_PREFIX + row.id(), "Music release distribution",
                        BigDecimal.valueOf(row.amount(), 2), row.currency(),
                        returnPage + "?checkout=paypal-return&attempt=" + row.id(), returnPage + "?checkout=cancel");
                apply(row, created.orderId(), null, "OPEN", null);
                return view(row.owner(), row.orderId(), row.id(), created.approvalUrl(), false);
            } catch (PayPalCheckoutGateway.ProviderBusy | PayPalCheckoutGateway.CreationRejected failure) {
                // Another retry may already be in flight with the same provider request key.
                // Preserve the reservation until it can be reconciled or replayed.
                markUncertain(row);
                throw unavailable("支付平台暂时无法创建订单，请在原单重试。");
            } catch (RuntimeException unknown) {
                markUncertain(row);
                throw unavailable("支付创建结果待核对，请在原单重试。");
            }
        }
        var remote = gateway.retrieveCheckout(row.remote());
        String state = paypalResult(row, remote.snapshot());
        return view(row.owner(), row.orderId(), row.id(), "OPEN".equals(state) ? remote.approvalUrl() : null,
                "OPEN".equals(state) && "APPROVED".equals(remote.snapshot().orderStatus()));
    }

    public Checkout capture(String owner, String id, String attemptId) {
        payments.requireVerifiedIdentity(owner);
        var row = requireActive(owner, id, attemptId);
        if (row.method() != Method.PAYPAL || row.remote() == null) throw conflict("付款尚未授权。");
        requireScope(row);
        var before = paypal.gateway().retrieve(row.remote());
        String state = paypalResult(row, before);
        if (payments.checkoutPaused() || "PAID".equals(state) || !"APPROVED".equals(before.orderStatus()) || !before.captureId().isEmpty())
            return view(owner, id, null, false);
        var reserved = tx.execute(transaction -> {
            lock(owner, id);
            var latest = requireActive(owner, id, attemptId);
            if (!Set.of("OPEN", "CAPTURING").contains(latest.status())) throw conflict("付款状态已变化，请刷新。");
            if (latest.captureStarted() != null && !replayable(latest.captureStarted()))
                throw conflict("付款结果待核对，请联系支持。");
            db.update("""
                    UPDATE distribution_payment_attempt SET status='CAPTURING',
                    capture_started_at=COALESCE(capture_started_at,CURRENT_TIMESTAMP(6)) WHERE id=?
                    """, latest.id());
            return latest;
        });
        try {
            var result = paypal.gateway().capture(reserved.remote(), "c" + reserved.id());
            paypalResult(reserved, result);
            return view(owner, id, null, false);
        } catch (RuntimeException unknown) {
            markUncertain(reserved);
            throw unavailable("PayPal 扣款结果待核对，请刷新原订单。");
        }
    }

    void closeForCancellation(String owner, String id) {
        var row = active(owner, id);
        if (row != null && !SWITCHABLE.contains(row.status()) && !"PAID".equals(row.status())) close(owner, id, row.id());
    }

    boolean hasUnclosedAttempt(String owner, String id) {
        var row = active(owner, id);
        return row != null && !SWITCHABLE.contains(row.status());
    }

    public Checkout close(String owner, String id, String attemptId) {
        var row = requireActive(owner, id, attemptId);
        if (SWITCHABLE.contains(row.status()) || "PAID".equals(row.status())) return view(owner, id, null, false);
        if (!"OPEN".equals(row.status()) || row.remote() == null) throw conflict("上一次付款仍待核对。");
        requireScope(row);
        if (row.method() == Method.PAYPAL) {
            var snapshot = paypal.gateway().retrieve(row.remote());
            if ("OPEN".equals(paypalResult(row, snapshot)) && snapshot.captureId().isEmpty()) {
                tx.executeWithoutResult(transaction -> {
                    lock(owner, id);
                    var current = requireActive(owner, id, attemptId);
                    if (!"OPEN".equals(current.status())) throw conflict("付款状态已变化，请刷新。");
                    db.update("""
                            UPDATE distribution_payment_attempt SET status='CLOSED', failure_code='USER_CLOSED',
                              checked_at=CURRENT_TIMESTAMP(6) WHERE id=?
                            """, attemptId);
                    db.update("UPDATE distribution_payment SET failure_code=NULL WHERE order_id=?", id);
                    checked(attemptId, "CHECKOUT", "CLOSED", "USER_CLOSED");
                });
            }
        } else if (row.wechatQr()) {
            var qr = verifyQr(row, stripe.retrievePaymentIntent(row.remote()));
            if (qr.state() == WeChatQrPayment.State.OPEN) {
                try { stripe.cancelWeChatQr(qr.id()); }
                catch (StripeCheckoutGateway.StripeRemoteException ignored) { /* Check for concurrent confirmation. */ }
                qr = verifyQr(row, stripe.retrievePaymentIntent(row.remote()));
            }
            applyQr(row, qr);
        } else {
            var session = stripe.retrieveSession(row.remote());
            stripeResult(row, session, "");
            if ("open".equals(session.path("status").asString()) && "unpaid".equals(session.path("payment_status").asString())) {
                try { stripe.expireSession(row.remote()); }
                catch (StripeCheckoutGateway.StripeRemoteException ignored) { /* It might have paid concurrently. */ }
                String state = stripeResult(row, stripe.retrieveSession(row.remote()), "");
                checked(attemptId, "CHECKOUT", state, failureCode(state));
            }
        }
        return view(owner, id, null, false);
    }

    void reconcilePending(boolean payPal) {
        var scope = scope(payPal ? Method.PAYPAL : Method.WECHAT_PAY);
        if (scope.merchant() == null || scope.merchant().isBlank()) return;
        var rows = db.query("""
                SELECT a.*, p.creator_id
                """ + ACTIVE + """
                 WHERE a.provider=? AND a.merchant=? AND a.environment=? AND a.remote_id IS NOT NULL
                   AND a.status IN ('OPEN','CAPTURING')
                   AND (a.checked_at IS NULL OR a.checked_at<=TIMESTAMPADD(MINUTE,-5,CURRENT_TIMESTAMP))
                 ORDER BY a.checked_at, a.created_at LIMIT 3
                """, DistributionCheckoutAttempts::row, scope.provider(), scope.merchant(), scope.environment());
        for (var row : rows) checkLinked(row);
    }

    private void checkLinked(Row row) {
        if (row.remote() == null || !Set.of("OPEN", "CAPTURING").contains(row.status())) return;
        if (db.update("""
                UPDATE distribution_payment_attempt SET checked_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND (checked_at IS NULL OR checked_at<=TIMESTAMPADD(SECOND,-4,CURRENT_TIMESTAMP))
                """, row.id()) != 1) return;
        try {
            requireScope(row);
            String result = row.method() == Method.PAYPAL ? paypalResult(row, paypal.gateway().retrieve(row.remote()))
                    : row.wechatQr() ? applyQr(row, verifyQr(row, stripe.retrievePaymentIntent(row.remote())))
                    : stripeResult(row, stripe.retrieveSession(row.remote()), "");
            checked(row.id(), "RECONCILE", result, failureCode(result));
        } catch (RuntimeException ignored) {
            checked(row.id(), "RECONCILE", "UNVERIFIED", "PROVIDER_CHECK_UNAVAILABLE");
        }
    }

    private WeChatQrPayment verifyQr(Row row, JsonNode intent) {
        requireScope(row);
        if (!row.wechatQr() || row.method() != Method.WECHAT_PAY) throw mismatch();
        return WeChatQrPayment.verify(intent, row.remote(), STRIPE_PREFIX + row.id(), row.amount(), row.currency(), stripe.isLive());
    }

    private String applyQr(Row row, WeChatQrPayment qr) {
        String state = qr.state() == WeChatQrPayment.State.PROCESSING ? "CAPTURING" : qr.state().name();
        boolean paid = qr.state() == WeChatQrPayment.State.PAID;
        apply(row, qr.id(), paid ? qr.id() : null, state, paid ? Method.WECHAT_PAY.name() : null);
        return state;
    }

    StripePaymentService.Resolution qrEvent(JsonNode intent, String reference) {
        var row = byReference(reference, STRIPE_PREFIX);
        var qr = verifyQr(row, intent);
        return new StripePaymentService.Resolution(true, "distribution-wallet:" + qr.id() + ":" + qr.state(), () -> {
            String state = applyQr(row, qr);
            checked(row.id(), "WEBHOOK", state, failureCode(state));
        }, row.owner(), qr.state() == WeChatQrPayment.State.OPEN || qr.state() == WeChatQrPayment.State.PROCESSING);
    }

    StripePaymentService.Resolution stripeEvent(String kind, JsonNode session, String reference) {
        var row = byReference(reference, STRIPE_PREFIX);
        var facts = verifyStripe(row, session, kind);
        return new StripePaymentService.Resolution(true, "distribution-attempt:" + row.id() + ":" + facts.state(),
                () -> {
                    apply(row, facts.remote(), facts.transaction(), facts.state(), facts.actualMethod());
                    checked(row.id(), "WEBHOOK", facts.state(), failureCode(facts.state()));
                },
                row.owner(), "OPEN".equals(facts.state()));
    }

    boolean paypalReceiptKnown(PayPalCheckoutGateway.Snapshot snapshot) {
        if (!snapshot.reference().matches(PAYPAL_PREFIX + "[0-9a-f]{32}")
                || !Set.of("REFUNDED","PARTIALLY_REFUNDED").contains(snapshot.captureStatus())) return false;
        var row=byReference(snapshot.reference(),PAYPAL_PREFIX);
        verifyPayPal(row,snapshot);
        return "PAID".equals(row.status()) && snapshot.captureId().equals(row.transaction());
    }

    boolean paypalEvent(PaymentInbox inbox, PaymentInbox.Delivery event, PayPalCheckoutGateway.Snapshot snapshot) {
        String reference = snapshot.reference();
        if (!reference.matches(PAYPAL_PREFIX + "[0-9a-f]{32}")) return false;
        var row = byReference(reference, PAYPAL_PREFIX);
        verifyPayPal(row, snapshot);
        if (!isPayPalPaid(snapshot)) {
            if (!paypalReceiptKnown(snapshot)) throw conflict("PayPal 付款待核对。");
            inbox.completeOwned(event,row.owner(),()->{
                var parent=lock(row.owner(),row.orderId());
                var current=byReference(row.id(),"");
                if (!"PAID".equals(parent.status()) || !"PAID".equals(current.status())
                        || !snapshot.captureId().equals(current.transaction())) throw mismatch();
                payments.finance().refresh(payments.financeOrder(row.orderId()));
            },"distribution-original-receipt:"+row.id());
            return true;
        }
        inbox.completeOwned(event, row.owner(), () -> {
            String result = paypalResult(row, snapshot);
            checked(row.id(), "WEBHOOK", result, failureCode(result));
        }, "distribution-capture:" + row.id());
        return true;
    }

    private record StripeFacts(String remote, String transaction, String state, String actualMethod) {}

    private String stripeResult(Row row, JsonNode session, String kind) {
        var facts = verifyStripe(row, session, kind);
        apply(row, facts.remote(), facts.transaction(), facts.state(), facts.actualMethod());
        return facts.state();
    }

    private StripeFacts verifyStripe(Row row, JsonNode s, String kind) {
        requireScope(row);
        String reference = STRIPE_PREFIX + row.id();
        String remote = s.path("id").asString("");
        if (row.wechatQr() || row.method() == Method.PAYPAL || !remote.matches("cs_[A-Za-z0-9_]{1,124}")
                || !reference.equals(s.path("client_reference_id").asString(""))
                || !reference.equals(s.path("metadata").path("order_id").asString(""))
                || !row.currency().equalsIgnoreCase(s.path("currency").asString(""))
                || !s.path("amount_total").isIntegralNumber() || row.amount() != s.path("amount_total").asLong()
                || !s.path("livemode").isBoolean() || s.path("livemode").asBoolean() != stripe.isLive()
                || !"payment".equals(s.path("mode").asString(""))) throw mismatch();
        String status = s.path("status").asString("");
        String payment = s.path("payment_status").asString("");
        if ("paid".equals(payment) && "complete".equals(status)) {
            var intent = s.path("payment_intent");
            String id = intent.isString() ? intent.asString("") : intent.path("id").asString("");
            if (!id.matches("pi_[A-Za-z0-9_]{1,124}")) throw mismatch();
            String actual = row.method() == Method.WECHAT_PAY ? Method.WECHAT_PAY.name() : cardMethod(intent, id);
            return new StripeFacts(remote, id, "PAID", actual);
        }
        if (!"unpaid".equals(payment)) throw mismatch();
        return switch (status) {
            case "expired" -> new StripeFacts(remote, null, "EXPIRED", null);
            case "open", "complete" -> new StripeFacts(remote, null,
                    "complete".equals(status) && "checkout.session.async_payment_failed".equals(kind) ? "FAILED" : "OPEN", null);
            default -> throw mismatch();
        };
    }

    private String cardMethod(JsonNode intent, String id) {
        var charge = intent.path("latest_charge");
        if (!charge.isObject()) {
            var verified = stripe.retrievePaymentIntent(id);
            if (!id.equals(verified.path("id").asString(""))) throw mismatch();
            charge = verified.path("latest_charge");
            if (charge.isString()) charge = stripe.retrieveCharge(charge.asString(""));
        }
        var details = charge.path("payment_method_details");
        if (!"card".equals(details.path("type").asString(""))) throw mismatch();
        return "apple_pay".equals(details.path("card").path("wallet").path("type").asString(""))
                ? Method.APPLE_PAY.name() : Method.CARD.name();
    }

    private void verifyPayPal(Row row, PayPalCheckoutGateway.Snapshot snapshot) {
        requireScope(row);
        if (row.method() != Method.PAYPAL || !Objects.equals(row.remote(), snapshot.orderId())
                || !(PAYPAL_PREFIX + row.id()).equals(snapshot.reference()) || !row.scope().merchant().equals(snapshot.payeeId())
                || !row.currency().equals(snapshot.currency())
                || BigDecimal.valueOf(row.amount(), 2).compareTo(snapshot.amount()) != 0) throw mismatch();
    }

    private static boolean isPayPalPaid(PayPalCheckoutGateway.Snapshot snapshot) {
        return "COMPLETED".equals(snapshot.orderStatus()) && "COMPLETED".equals(snapshot.captureStatus())
                && !snapshot.captureId().isBlank();
    }

    private String paypalResult(Row row, PayPalCheckoutGateway.Snapshot snapshot) {
        verifyPayPal(row, snapshot);
        if (isPayPalPaid(snapshot)) {
            apply(row, snapshot.orderId(), snapshot.captureId(), "PAID", Method.PAYPAL.name());
            return "PAID";
        }
        if ("VOIDED".equals(snapshot.orderStatus()) && snapshot.captureId().isEmpty()
                || Set.of("DECLINED", "FAILED").contains(snapshot.captureStatus())) {
            apply(row, snapshot.orderId(), null, "FAILED", null);
            return "FAILED";
        }
        return snapshot.captureId().isEmpty() && "OPEN".equals(row.status()) ? "OPEN" : row.status();
    }

    private void apply(Row row, String remote, String transaction, String state, String actualMethod) {
        tx.executeWithoutResult(txStatus -> {
            var parent = lock(row.owner(), row.orderId());
            var actual = byReference(row.id(), "");
            if (actual.remote() != null && !actual.remote().equals(remote)
                    || actual.transaction() != null && transaction != null && !actual.transaction().equals(transaction))
                throw mismatch();
            if ("PAID".equals(actual.status())) return;
            if (!row.id().equals(parent.activeId()) || !"PENDING".equals(parent.status()) || SWITCHABLE.contains(actual.status())) {
                if ("PAID".equals(state)) throw mismatch(); // The inbox retains this unexpected payment for review.
                return;
            }
            if ("OPEN".equals(state) && "CAPTURING".equals(actual.status())) return;
            String failure = failureCode(state);
            db.update("""
                    UPDATE distribution_payment_attempt
                    SET remote_id=?, transaction_id=?, status=?, actual_method=?, failure_code=?, checked_at=CURRENT_TIMESTAMP(6)
                    WHERE id=?
                    """, remote, transaction, state, actualMethod, failure, row.id());
            if ("PAID".equals(state)) {
                db.update("""
                        UPDATE distribution_payment SET session_id=?, intent_id=?, status='PAID', failure_code=NULL
                        WHERE order_id=?
                        """, remote, transaction, row.orderId());
                releases.recordVerifiedPayment(row.owner(), row.orderId(), DistributionOrder.Payment.PAID);
                payments.finance().refresh(payments.financeOrder(row.orderId()));
            } else {
                db.update("UPDATE distribution_payment SET failure_code=? WHERE order_id=?", failure, row.orderId());
            }
        });
    }

    private void markUncertain(Row row) {
        db.update("""
                UPDATE distribution_payment SET failure_code='CHECKOUT_RESULT_UNKNOWN' WHERE order_id=?
                AND active_attempt_id=? AND status='PENDING'
                AND EXISTS (SELECT 1 FROM distribution_payment_attempt WHERE id=? AND status IN ('CREATING','CAPTURING'))
                """, row.orderId(), row.id(), row.id());
        if (db.update("""
                UPDATE distribution_payment_attempt SET failure_code='CHECKOUT_RESULT_UNKNOWN'
                WHERE id=? AND status IN ('CREATING','CAPTURING')
                """, row.id()) == 1) checked(row.id(), "CHECKOUT", "UNVERIFIED", "CHECKOUT_RESULT_UNKNOWN");
    }

    private static String failureCode(String state) {
        return switch (state) {
            case "EXPIRED" -> "CHECKOUT_EXPIRED";
            case "FAILED" -> "PAYMENT_ATTEMPT_FAILED";
            default -> null;
        };
    }

    private void checked(String attemptId, String source, String result, String failure) {
        db.update("""
                INSERT INTO distribution_attempt_check(id,attempt_id,source,result,failure_code,checked_at)
                VALUES (?,?,?,?,?,CURRENT_TIMESTAMP(6))
                """, java.util.UUID.randomUUID().toString(), attemptId, source, result, failure);
    }

    PayPalEntitlementAdapter.Fact verifiedPayPalRefund(String owner, String orderId, String refundId) {
        var row = active(owner, orderId);
        if (row == null || row.method() != Method.PAYPAL || !"PAID".equals(row.status()))
            throw conflict("没有可核对的 PayPal 实付记录。");
        requireScope(row);
        var fact = PayPalEntitlementAdapter.refund(paypal.gateway().retrieveRefund(refundId), row.scope().environment());
        if (!refundId.equals(fact.id()) || !fact.capture().equals(row.transaction()) || !fact.currency().equals(row.currency()))
            throw conflict("PayPal 退款回执与实付交易不一致。");
        return fact;
    }

    private Checkout view(String owner, String id, String url, boolean captureReady) {
        return view(owner, id, null, url, captureReady);
    }

    private Checkout view(String owner, String id, String expectedAttempt, String url, boolean captureReady) {
        return view(owner, id, expectedAttempt, url, captureReady, null);
    }

    private Checkout view(String owner, String id, String expectedAttempt, String url, boolean captureReady, String qrData) {
        var order = releases.get(owner, id);
        var attempt = active(owner, id);
        boolean canResume = attempt != null && attempt.id().equals(expectedAttempt) && "OPEN".equals(attempt.status())
                && order.payment() == DistributionOrder.Payment.PENDING;
        var options = optionsFor(owner, order.platforms());
        if (!payments.checkoutPaused() && attempt == null && payments.hasLinkedCheckout(owner, id)) {
            options = List.of(quote(order.platforms(), Method.WECHAT_PAY));
        }
        return new Checkout(order, attempt == null ? null : viewAttempt(attempt), options,
                canResume ? url : null, canResume && captureReady, canResume ? qrData : null);
    }

    private Attempt viewAttempt(Row row) {
        var amounts = new LinkedHashMap<String, Integer>();
        json.readTree(row.platformAmounts()).properties().forEach(entry -> amounts.put(entry.getKey(), entry.getValue().asInt()));
        return new Attempt(row.id(), row.method().name(), row.currency(), row.amount(), row.status(), row.actualMethod(), Map.copyOf(amounts));
    }

    private Parent lock(String owner, String id) {
        payments.lockCreator(owner);
        return db.query("""
                SELECT status,session_id,active_attempt_id,failure_code FROM distribution_payment WHERE order_id=? AND creator_id=? FOR UPDATE
                """, (rs, n) -> new Parent(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), id, owner)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private Row active(String owner, String id) {
        return db.query("SELECT a.*, p.creator_id " + ACTIVE + " WHERE p.order_id=? AND p.creator_id=?",
                DistributionCheckoutAttempts::row, id, owner).stream().findFirst().orElse(null);
    }

    private Row requireActive(String owner, String id, String attemptId) {
        var row = active(owner, id);
        if (row == null || !row.id().equals(attemptId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return row;
    }

    private Row byReference(String reference, String prefix) {
        String id = reference.substring(prefix.length());
        if (!id.matches("[0-9a-f]{32}")) throw mismatch();
        return db.query("""
                SELECT a.*, p.creator_id FROM distribution_payment_attempt a JOIN distribution_payment p ON p.order_id=a.order_id
                WHERE a.id=?
                """, DistributionCheckoutAttempts::row, id).stream().findFirst().orElseThrow(DistributionCheckoutAttempts::mismatch);
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        var capture = rs.getTimestamp("capture_started_at");
        return new Row(rs.getString("id"), rs.getString("order_id"), rs.getString("creator_id"),
                Method.valueOf(rs.getString("method")), new Scope(rs.getString("provider"), rs.getString("merchant"),
                rs.getString("environment")), rs.getString("currency"), rs.getLong("amount_minor"), rs.getString("status"),
                rs.getString("remote_id"), rs.getString("transaction_id"), rs.getTimestamp("created_at").toInstant(),
                capture == null ? null : capture.toInstant(), rs.getString("actual_method"), rs.getString("platform_amounts"), rs.getBoolean("wechat_qr"));
    }

    private Scope scope(Method method) {
        return method == Method.PAYPAL
                ? new Scope(paypal.provider(), paypal.distributionMerchant(), paypal.distributionEnvironment())
                : new Scope(stripe.provider(), stripe.merchantId(), stripe.environment());
    }

    private void requireScope(Row row) {
        if (!row.scope().equals(scope(row.method()))) throw conflict("订单支付渠道待核对。");
    }

    private static Method method(String name) {
        try { return Method.valueOf(name); }
        catch (IllegalArgumentException ex) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "支付方式无效。"); }
    }

    private static boolean replayable(Instant started) { return Duration.between(started, Instant.now()).compareTo(SAFE_REPLAY) < 0; }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
    private static ResponseStatusException unavailable(String reason) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason); }
    private static IllegalStateException mismatch() { return new IllegalStateException("Verified distribution attempt mismatch"); }
}
