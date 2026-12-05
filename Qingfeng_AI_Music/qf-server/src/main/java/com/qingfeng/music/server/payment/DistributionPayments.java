package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionOrder.Payment;
import com.qingfeng.music.distribution.DistributionService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@Service
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.distribution.enabled", havingValue = "true")
public final class DistributionPayments {
    static final String REFERENCE_PREFIX = "dist_";
    static final String CHECKOUT_RESULT_UNKNOWN = "CHECKOUT_RESULT_UNKNOWN";
    private static final Set<String> CHECKOUT_TERMINAL = Set.of("FAILED", "EXPIRED", "PAID", "CANCELLED");
    private static final String SCOPE = "provider=? AND merchant=? AND environment=?";
    private static final String SELECT = "SELECT * FROM distribution_payment WHERE ";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DistributionService distribution;
    private final StripeCheckoutGateway stripe;
    private final ObjectProvider<StripePaymentService> settlement;
    private final DistributionPaymentFinance finance;

    @Value("${qingfeng.distribution.accepting-new-payments:false}") private boolean accepting;
    @Value("${qingfeng.singer.limited:false}") private boolean checkoutPaused;
    boolean checkoutPaused() { return checkoutPaused; }
    @Value("${qingfeng.stripe.enabled:false}") private boolean stripeEnabled;
    private org.springframework.beans.factory.ObjectProvider<DistributionCheckoutAttempts> attempts;
    private Pilot pilot;

    private record Pilot(String owner, String requestKey, Instant expiresAt, DistributionCheckoutAttempts.Method method) {}

    @org.springframework.beans.factory.annotation.Autowired
    void configurePilot(@Value("${qingfeng.distribution.pilot.owner-id:}") String owner,
                        @Value("${qingfeng.distribution.pilot.request-key:}") String key,
                        @Value("${qingfeng.distribution.pilot.expires-at:}") String expiry,
                        @Value("${qingfeng.distribution.pilot.method:WECHAT_PAY}") String method,
                        @Value("${qingfeng.distribution.accepting-new-payments:false}") boolean publicPayments) {
        if (owner.isBlank() && key.isBlank() && expiry.isBlank()) return;
        try {
            if (publicPayments || !UUID.fromString(owner).toString().equals(owner) || !UUID.fromString(key).toString().equals(key))
                throw new IllegalArgumentException();
            var singleMethod = "ALL".equals(method) ? null : DistributionCheckoutAttempts.Method.valueOf(method);
            pilot = new Pilot(owner, key, Instant.parse(expiry), singleMethod);
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            throw new IllegalStateException("Configure a single distribution pilot owner, order key, expiry and payment method with public purchases closed.");
        }
    }

    public void requirePilotOwner(String owner) {
        if (pilot != null && !pilot.owner().equals(owner))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "全球发行仅向验收账号开放。");
    }

    boolean pilotActive() { return pilot != null; }

    boolean singleOrderPilot() { return pilot != null && pilot.method() != null; }

    boolean pilotAccepting(String owner, DistributionCheckoutAttempts.Method method) {
        return pilotMethod(method) && pilot.owner().equals(owner) && Instant.now().isBefore(pilot.expiresAt());
    }

    boolean pilotMethod(DistributionCheckoutAttempts.Method method) {
        return pilot != null && (pilot.method() == null || pilot.method() == method);
    }

    boolean pilotOrder(String owner, String orderId) {
        return pilot != null && pilot.owner().equals(owner) && !db.queryForList(
                "SELECT id FROM distribution_order WHERE id=? AND creator_id=? AND request_key=?",
                orderId, owner, pilot.requestKey()).isEmpty();
    }

    public DistributionService.Catalog catalog() {
        var catalog = distribution.catalog();
        if (!singleOrderPilot()) return catalog;
        var offers = catalog.platforms().stream().filter(offer -> "qq".equals(offer.id()))
                .map(offer -> pilot.method() == DistributionCheckoutAttempts.Method.WECHAT_PAY
                        ? new DistributionService.Offer(offer.id(), 500, null) : offer).toList();
        return new DistributionService.Catalog(catalog.currency(), offers, catalog.paymentTermsVersion(),
                catalog.authorizationVersion(), catalog.paymentTermsUrl(), catalog.authorizationUrl(), catalog.revision());
    }

    @org.springframework.beans.factory.annotation.Autowired
    void checkoutAttempts(org.springframework.beans.factory.ObjectProvider<DistributionCheckoutAttempts> attempts) {
        this.attempts = attempts;
    }

    public DistributionPayments(JdbcTemplate db, TransactionTemplate tx, DistributionService distribution,
                                StripeCheckoutGateway stripe, ObjectProvider<StripePaymentService> settlement) {
        this.db = db;
        this.tx = tx;
        this.distribution = distribution;
        this.stripe = stripe;
        this.settlement = settlement;
        this.finance = new DistributionPaymentFinance(db, tx, distribution, this);
    }

    public DistributionPaymentFinance finance() { return finance; }

    public record Checkout(DistributionOrder order, String checkoutUrl, String wechatQrData) {
        Checkout(DistributionOrder order, String checkoutUrl) { this(order, checkoutUrl, null); }
    }

    public enum PaymentIssue {
        CHECKOUT_UNKNOWN("p.status='PENDING' AND p.failure_code='CHECKOUT_RESULT_UNKNOWN'"),
        REFUND_FAILED("p.refund_status='FAILED'"),
        FUNDS_REVIEW("EXISTS (SELECT 1 FROM distribution_payment_financial_event f WHERE f.order_id=p.order_id AND f.provider=p.provider AND f.merchant=p.merchant AND f.environment=p.environment AND f.state<>'WON')"),
        FUNDS_LOST("EXISTS (SELECT 1 FROM distribution_payment_financial_event f WHERE f.order_id=p.order_id AND f.provider=p.provider AND f.merchant=p.merchant AND f.environment=p.environment AND f.loss_minor>0)"),
        REFUND_OVERDUE("""
                p.refund_status='PENDING' AND EXISTS (
                    SELECT 1 FROM distribution_refund r WHERE r.order_id=p.order_id AND r.status='PENDING'
                      AND r.updated_at<=TIMESTAMPADD(HOUR,-24,CURRENT_TIMESTAMP))
                """);

        private final String predicate;
        PaymentIssue(String predicate) { this.predicate = predicate; }
    }

    record Order(String id, String owner, String provider, String merchant, String environment, String currency,
                 long amount, String status, String session, String intent, Instant createdAt, String failure, boolean wechatQr) {}
    record RefundCheck(long amount, boolean succeeded, Runnable apply) {}

    Order financeOrder(String id) {
        return db.query(SELECT + "order_id=?", DistributionPayments::readOrder, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "发行支付订单不存在。"));
    }

    public DistributionOrder create(String owner, String key, String work, String asset, List<String> platforms, String terms, Long catalogRevision) {
        requirePilotOwner(owner);
        var checkoutAttempts = attempts == null ? null : attempts.getIfAvailable();
        if (checkoutAttempts == null) requireAccepting();
        else if (!checkoutAttempts.accepting(owner))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "全球发行收款暂未开放。");
        return tx.execute(transaction -> {
            lockCreator(owner);
            requireVerifiedIdentity(owner);
            var order = singleOrderPilot()
                    ? distribution.create(owner, pilot.requestKey(), work, asset, platforms, terms, catalogRevision, catalog())
                    : distribution.create(owner, key, work, asset, platforms, terms, catalogRevision);
            if (db.queryForList("SELECT order_id FROM distribution_payment WHERE order_id=?", order.id()).isEmpty()) {
                db.update("""
                        INSERT INTO distribution_payment
                        (order_id,creator_id,provider,merchant,environment,currency,amount_minor,status,created_at)
                        VALUES (?,?,?,?,?,?,?,'PENDING',CURRENT_TIMESTAMP(6))
                        """, order.id(), owner, stripe.provider(), stripe.merchantId(), stripe.environment(),
                        order.currency(), order.totalMinor());
            }
            return order;
        });
    }

    public Checkout checkout(String owner, String id) { return checkout(owner, id, false); }

    public Checkout checkout(String owner, String id, boolean wechatQr) {
        if(checkoutPaused) return new Checkout(refresh(owner,id), null);
        var row = owned(owner, id);
        if (CHECKOUT_TERMINAL.contains(row.status())) return new Checkout(distribution.get(owner, id), null);
        if (hasMultichannelAttempt(id))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请保留原订单，核对当前支付。");
        // An already linked session can be reopened while new purchases are paused.
        if (row.session() == null) requireAccepting();
        if (!stripePurchasingReady() || !currentScope(row)) throw new ResponseStatusException(HttpStatus.CONFLICT, "订单支付渠道待核对。");
        requireVerifiedIdentity(owner);
        try {
            if (row.session() == null) {
                if (Duration.between(row.createdAt(), Instant.now()).compareTo(Duration.ofHours(20)) >= 0) {
                    db.update("""
                            UPDATE distribution_payment SET failure_code='CHECKOUT_RESULT_UNKNOWN'
                            WHERE order_id=? AND session_id IS NULL AND status='PENDING'
                            """, row.id());
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "支付创建结果待核对，请联系支持。");
                }
                row = reserveLegacyCheckout(row, wechatQr);
                if (!"PENDING".equals(row.status())) return new Checkout(distribution.get(owner, id), null);
            }
            if (row.wechatQr()) {
                var intent = row.session() == null ? stripe.createDistributionWeChatQr(REFERENCE_PREFIX + row.id(), row.amount(), row.currency())
                        : stripe.retrievePaymentIntent(row.session());
                var qr = verifyQr(row, intent);
                qrResult(row, qr).apply().run();
                var latest = distribution.get(owner, id);
                return new Checkout(latest, null, latest.payment() == Payment.PENDING ? qr.qrData() : null);
            }
            var session = row.session() == null ? stripe.createDistributionSession(row.id(), row.amount(), row.currency())
                    : stripe.retrieveSession(row.session());
            var resolution = resolveSession(row, session, "");
            resolution.apply().run();
            var current = distribution.get(owner, id);
            String url = text(session.path("url"));
            return new Checkout(current, current.payment() == Payment.PENDING && "open".equals(text(session.path("status")))
                    && StripePaymentService.trustedCheckoutUrl(url) ? url : null);
        } catch (StripeCheckoutGateway.StripeRemoteException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "暂时无法核对支付，请在原订单稍后重试。");
        }
    }

    private Order reserveLegacyCheckout(Order row, boolean wechatQr) {
        return tx.execute(transaction -> {
            var current = lockOrder(row);
            if (!"PENDING".equals(current.status()) || current.session() != null) return current;
            if (hasMultichannelAttempt(row.id()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请保留原订单，核对当前支付。");
            // Once creation has started, retries must keep the original endpoint and idempotency key.
            db.update("UPDATE distribution_payment SET wechat_qr=?, failure_code=? WHERE order_id=?",
                    current.failure() == null ? wechatQr : current.wechatQr(), CHECKOUT_RESULT_UNKNOWN, row.id());
            return owned(row.owner(), row.id());
        });
    }

    public DistributionOrder cancelOrder(String owner, String id) {
        requirePilotOwner(owner);
        var row = owned(owner, id);
        if (!"PENDING".equals(row.status())) return distribution.get(owner, id);
        var checkoutAttempts = attempts == null ? null : attempts.getIfAvailable();
        try {
            if (checkoutAttempts != null) checkoutAttempts.closeForCancellation(owner, id);
            if (row.session() != null && !hasMultichannelAttempt(id)) return cancelLegacyCheckout(row);
        } catch (StripeCheckoutGateway.StripeRemoteException | PayPalCheckoutGateway.ProviderBusy
                | PayPalCheckoutGateway.ProviderHttpException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "暂时无法核对支付，请稍后重试。");
        }
        return tx.execute(transaction -> {
            lockCreator(owner);
            var current = owned(owner, id);
            if (!"PENDING".equals(current.status())) return distribution.get(owner, id);
            boolean unclosedAttempt = checkoutAttempts == null ? hasMultichannelAttempt(id)
                    : checkoutAttempts.hasUnclosedAttempt(owner, id);
            if (current.session() != null || CHECKOUT_RESULT_UNKNOWN.equals(current.failure()) || unclosedAttempt)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "支付仍在核对，暂时无法取消发行。");
            db.update("UPDATE distribution_payment SET status='CANCELLED', failure_code=NULL WHERE order_id=?", id);
            return distribution.cancelUnpaidOrder(owner, id);
        });
    }

    private DistributionOrder cancelLegacyCheckout(Order row) {
        if (!stripeEnabled || !currentScope(row)) throw mismatch();
        if (row.wechatQr()) {
            var qr = verifyQr(row, stripe.retrievePaymentIntent(row.session()));
            if (qr.state() == WeChatQrPayment.State.OPEN) {
                try { stripe.cancelWeChatQr(qr.id()); }
                catch (StripeCheckoutGateway.StripeRemoteException ignored) { /* Check for concurrent confirmation. */ }
                qr = verifyQr(row, stripe.retrievePaymentIntent(row.session()));
            }
            qrResult(row, qr).apply().run();
            if (qr.state() == WeChatQrPayment.State.PROCESSING || qr.state() == WeChatQrPayment.State.OPEN)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "支付仍在核对，暂时无法取消发行。");
            return distribution.get(row.owner(), row.id());
        }
        var session = stripe.retrieveSession(row.session());
        cancellationResolution(row, session);
        if ("open".equals(text(session.path("status"))) && "unpaid".equals(text(session.path("payment_status")))) {
            try { stripe.expireSession(row.session()); }
            catch (StripeCheckoutGateway.StripeRemoteException ignored) { /* Recheck for a concurrent payment. */ }
            session = stripe.retrieveSession(row.session());
        }
        var result = cancellationResolution(row, session);
        if ("unpaid".equals(text(session.path("payment_status"))) && "expired".equals(text(session.path("status")))
                || "paid".equals(text(session.path("payment_status"))) && "complete".equals(text(session.path("status")))) {
            result.apply().run();
            return distribution.get(row.owner(), row.id());
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "支付仍在核对，暂时无法取消发行。");
    }

    private StripePaymentService.Resolution cancellationResolution(Order row, JsonNode session) {
        if (!row.session().equals(text(session.path("id")))) throw mismatch();
        return resolveSession(row, session, "", true);
    }

    public DistributionOrder refresh(String owner, String id) {
        var row = owned(owner, id);
        if (stripeEnabled && currentScope(row) && "PENDING".equals(row.status()) && row.session() != null) {
            try { refreshLinked(row); }
            catch (StripeCheckoutGateway.StripeRemoteException ignored) { /* Keep the last verified state. */ }
        }
        return distribution.get(owner, id);
    }

    void reconcilePending() {
        var rows = db.query(SELECT + SCOPE + """
                 AND status='PENDING' AND session_id IS NOT NULL
                 AND (checked_at IS NULL OR checked_at<=TIMESTAMPADD(MINUTE,-5,CURRENT_TIMESTAMP))
                 ORDER BY checked_at, created_at LIMIT 3
                """, DistributionPayments::readOrder, stripe.provider(), stripe.merchantId(), stripe.environment());
        for (var row : rows) {
            try { refreshLinked(row); }
            catch (RuntimeException ignored) { /* Durable callbacks have their own retry and review queue. */ }
        }
    }

    private void refreshLinked(Order row) {
        db.update("UPDATE distribution_payment SET checked_at=CURRENT_TIMESTAMP(6) WHERE order_id=?", row.id());
        if (row.wechatQr()) {
            qrResult(row, verifyQr(row, stripe.retrievePaymentIntent(row.session()))).apply().run();
            return;
        }
        var session = stripe.retrieveSession(row.session());
        if (!row.session().equals(text(session.path("id")))) throw mismatch();
        resolveSession(row, session, "").apply().run();
    }

    private WeChatQrPayment verifyQr(Order row, JsonNode intent) {
        if (!row.wechatQr() || !currentScope(row)) throw mismatch();
        return WeChatQrPayment.verify(intent, row.session(), REFERENCE_PREFIX + row.id(), row.amount(), row.currency(), stripe.isLive());
    }

    private StripePaymentService.Resolution qrResult(Order row, WeChatQrPayment qr) {
        Payment status = switch (qr.state()) {
            case PAID -> Payment.PAID;
            case FAILED -> Payment.FAILED;
            case CLOSED -> Payment.CANCELLED;
            case OPEN, PROCESSING -> Payment.PENDING;
        };
        return sessionResult(row, qr.id(), status == Payment.PAID ? qr.id() : null, status,
                status == Payment.FAILED ? "WALLET_PAYMENT_FAILED" : null, status == Payment.PENDING);
    }

    StripePaymentService.Resolution qrEvent(JsonNode intent, String reference) {
        var rows = db.query(SELECT + "order_id=? AND " + SCOPE, DistributionPayments::readOrder,
                reference.substring(REFERENCE_PREFIX.length()), stripe.provider(), stripe.merchantId(), stripe.environment());
        if (rows.size() != 1) throw mismatch();
        var row = rows.get(0);
        return qrResult(row, verifyQr(row, intent));
    }

    StripePaymentService.Resolution reconcileSession(String kind, JsonNode session, String reference) {
        var rows = db.query(SELECT + "order_id=? AND " + SCOPE, DistributionPayments::readOrder,
                reference.substring(REFERENCE_PREFIX.length()), stripe.provider(), stripe.merchantId(), stripe.environment());
        if (rows.size() != 1) throw mismatch();
        return resolveSession(rows.get(0), session, kind);
    }

    private StripePaymentService.Resolution resolveSession(Order row, JsonNode session, String kind) {
        return resolveSession(row, session, kind, false);
    }

    private StripePaymentService.Resolution resolveSession(Order row, JsonNode session, String kind, boolean cancel) {
        String reference = REFERENCE_PREFIX + row.id();
        String sessionId = text(session.path("id"));
        var intentNode = session.path("payment_intent");
        String intent = identifier(intentNode);
        if (row.wechatQr() || !reference.equals(text(session.path("metadata").path("order_id")))
                || !reference.equals(text(session.path("client_reference_id")))
                || !sessionId.matches("cs_[A-Za-z0-9_]{1,124}")
                || !stripeMode(session) || !"payment".equals(text(session.path("mode")))
                || !row.currency().equalsIgnoreCase(text(session.path("currency")))
                || !session.path("amount_total").isIntegralNumber() || session.path("amount_total").asLong() != row.amount())
            throw mismatch();
        String checkoutState = text(session.path("status"));
        String paymentState = text(session.path("payment_status"));
        if ("complete".equals(checkoutState) && "paid".equals(paymentState)) {
            if (!intent.matches("pi_[A-Za-z0-9_]{1,124}")) throw mismatch();
            return sessionResult(row, sessionId, intent, Payment.PAID, null, false);
        }
        if ("expired".equals(checkoutState))
            return sessionResult(row, sessionId, null, cancel ? Payment.CANCELLED : Payment.EXPIRED,
                    cancel ? null : "CHECKOUT_EXPIRED", false);
        if ("unpaid".equals(paymentState) && Set.of("open", "complete").contains(checkoutState)) {
            String code = text(intentNode.path("last_payment_error").path("code"));
            if ("checkout.session.async_payment_failed".equals(kind) && "complete".equals(checkoutState))
                return sessionResult(row, sessionId, null, Payment.FAILED,
                        failureCode(code, "STRIPE_ASYNC_PAYMENT_FAILED"), false);
            return sessionResult(row, sessionId, null, Payment.PENDING, null, true);
        }
        throw mismatch();
    }

    private StripePaymentService.Resolution sessionResult(Order row, String sessionId, String intent, Payment status,
                                                          String failure, boolean pending) {
        Runnable write = () -> tx.executeWithoutResult(transaction -> {
            var current = lockOrder(row);
            if (current.session() != null && !current.session().equals(sessionId)
                    || current.intent() != null && intent != null && !current.intent().equals(intent)) throw mismatch();
            // Provider-confirmed payment wins over any previously observed failure or expiration.
            if ("PAID".equals(current.status()) || CHECKOUT_TERMINAL.contains(current.status()) && status != Payment.PAID) return;
            db.update("""
                    UPDATE distribution_payment SET session_id=?,intent_id=?,status=?,failure_code=?,checked_at=CURRENT_TIMESTAMP(6)
                    WHERE order_id=?
                    """, sessionId, intent, status.name(), failure, current.id());
            if (status == Payment.CANCELLED) distribution.cancelUnpaidOrder(current.owner(), current.id());
            else if (status != Payment.PENDING) {
                distribution.recordVerifiedPayment(current.owner(), current.id(), status);
                if (status == Payment.PAID) finance.refresh(financeOrder(current.id()));
            }
        });
        return new StripePaymentService.Resolution(true, "distribution-session:" + sessionId + ":" + status,
                write, row.owner(), pending);
    }

    StripePaymentService.Resolution reconcileRefund(JsonNode refund, String intent) {
        var rows = db.query(SELECT + "intent_id=? AND " + SCOPE, DistributionPayments::readOrder,
                intent, stripe.provider(), stripe.merchantId(), stripe.environment());
        if (rows.isEmpty()) return null; // A refund preceding its paid callback is retried by the shared inbox.
        var row = rows.get(0);
        String id = text(refund.path("id"));
        long amount = refund.path("amount").asLong(-1);
        if (!"PAID".equals(row.status()) || !id.matches("re_[A-Za-z0-9_]{1,124}")
                || !refund.path("amount").isIntegralNumber() || amount <= 0 || amount > row.amount()
                || !row.currency().equalsIgnoreCase(text(refund.path("currency")))) throw mismatch();
        String status = switch (text(refund.path("status"))) {
            case "pending", "requires_action" -> "PENDING";
            case "succeeded" -> "SUCCEEDED";
            case "failed", "canceled" -> "FAILED";
            default -> throw mismatch();
        };
        boolean reversesSuccess = "FAILED".equals(status) && "SUCCEEDED".equals(refundStatus(row, id));
        if (reversesSuccess) {
            String charge = identifier(refund.path("charge"));
            String withdrawal = identifier(refund.path("balance_transaction"));
            String reversal = identifier(refund.path("failure_balance_transaction"));
            if (charge.isBlank() || withdrawal.isBlank() || reversal.isBlank())
                return StripePaymentService.Resolution.pending("distribution-refund-awaiting-return:" + id, () -> {}, row.owner());
            StripeRefundReturnProof.verify(stripe.isLive(), id, intent, amount, row.currency(), row.amount(), refund,
                    stripe.retrieveCharge(charge), stripe.retrieveBalanceTransaction(withdrawal),
                    stripe.retrieveBalanceTransaction(reversal));
        }
        return new StripePaymentService.Resolution(true, "distribution-refund:" + id + ":" + status,
                () -> applyRefund(row, id, amount, status, reversesSuccess), row.owner(), "PENDING".equals(status));
    }

    private String refundStatus(Order row, String id) {
        return db.queryForList("SELECT status FROM distribution_refund WHERE refund_id=? AND " + SCOPE, String.class,
                id, row.provider(), row.merchant(), row.environment()).stream().findFirst().orElse("");
    }

    RefundCheck verifiedRefund(Order order, String id) {
        if (!"PAID".equals(order.status()) || order.intent() == null)
            throw DistributionPaymentFinance.conflict("订单没有已核验的付款。");
        try {
            if (currentScope(order)) {
                if (!stripeEnabled || !id.matches("re_[A-Za-z0-9_]{1,124}"))
                    throw DistributionPaymentFinance.conflict("请填写当前商户的原支付渠道退款编号。");
                JsonNode proof = stripe.retrieveRefund(id);
                String intent = reference(proof.path("payment_intent"));
                if (intent.isBlank()) {
                    String charge = reference(proof.path("charge"));
                    if (!charge.isBlank()) intent = reference(stripe.retrieveCharge(charge).path("payment_intent"));
                }
                if (!id.equals(text(proof.path("id"))) || !order.intent().equals(intent))
                    throw DistributionPaymentFinance.conflict("回执与原支付交易不一致。");
                var result = reconcileRefund(proof, intent);
                if (result != null) return new RefundCheck(proof.path("amount").asLong(), "succeeded".equals(text(proof.path("status"))), result.apply());
            } else if (order.provider().startsWith("PAYPAL_") && id.matches("[A-Za-z0-9]{1,32}")
                    && attempts != null && attempts.getIfAvailable() != null) {
                var proof = attempts.getObject().verifiedPayPalRefund(order.owner(), order.id(), id);
                String status = switch (proof.state()) {
                    case "COMPLETED" -> "SUCCEEDED";
                    case "PENDING" -> "PENDING";
                    case "FAILED", "CANCELLED" -> "FAILED";
                    default -> throw mismatch();
                };
                if (proof.amount() <= 0 || proof.amount() > order.amount()) throw mismatch();
                return new RefundCheck(proof.amount(), "SUCCEEDED".equals(status), () -> applyRefund(order, id, proof.amount(), status, false));
            }
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw DistributionPaymentFinance.conflict("无法核验退款回执，请核对编号与原支付渠道。");
        }
        throw DistributionPaymentFinance.conflict("当前支付商户不可核对该退款回执。");
    }

    private static String reference(JsonNode value) { return text(value.isObject() ? value.path("id") : value); }

    void applyVerifiedRefund(Order order, String receipt, long amount, String state, boolean verifiedReturn) {
        applyRefund(order, receipt, amount, state, verifiedReturn);
    }

    /** Original receipt is independently verified before this owner-locked operation. */
    void recoverFinancialReceipt(Order order, String capture, String remote) {
        if ("PAID".equals(order.status())) {
            if (!capture.equals(order.intent()) || !remote.equals(order.session())) throw mismatch();
            return;
        }
        if (!"PENDING".equals(order.status()) || remote==null) throw mismatch();
        var attempts=db.queryForList("""
                SELECT a.id,a.remote_id,a.transaction_id,a.status FROM distribution_payment p
                JOIN distribution_payment_attempt a ON a.id=p.active_attempt_id
                WHERE p.order_id=? AND a.order_id=p.order_id AND a.provider=p.provider AND a.merchant=p.merchant
                  AND a.environment=p.environment AND a.currency=p.currency AND a.amount_minor=p.amount_minor FOR UPDATE
                """, order.id());
        if (!attempts.isEmpty()) {
            var attempt=attempts.get(0);
            if (Set.of("CLOSED","EXPIRED","FAILED").contains(attempt.get("status"))
                    || attempt.get("remote_id")!=null && !remote.equals(attempt.get("remote_id"))
                    || attempt.get("transaction_id")!=null && !capture.equals(attempt.get("transaction_id"))) throw mismatch();
            db.update("UPDATE distribution_payment_attempt SET status='PAID',remote_id=?,transaction_id=?,checked_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                remote,capture,attempt.get("id"));
        } else if (order.session()==null || !remote.equals(order.session())) throw mismatch();
        db.update("UPDATE distribution_payment SET status='PAID',session_id=?,intent_id=?,failure_code=NULL WHERE order_id=?",
            remote,capture,order.id());
        distribution.recordVerifiedPayment(order.owner(),order.id(),Payment.PAID);
    }

    private void applyRefund(Order row, String id, long amount, String status, boolean verifiedReversal) {
        tx.executeWithoutResult(transaction -> {
            var current = lockOrder(row);
            String old = refundStatus(current, id);
            if (old.isEmpty()) {
                db.update("""
                        INSERT INTO distribution_refund (provider,merchant,environment,refund_id,order_id,amount_minor,status,updated_at)
                        VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                        """, row.provider(), row.merchant(), row.environment(), id, row.id(), amount, status);
            } else {
                var persisted = db.queryForMap("SELECT order_id,amount_minor FROM distribution_refund WHERE refund_id=? AND " + SCOPE,
                        id, row.provider(), row.merchant(), row.environment());
                if (!row.id().equals(persisted.get("order_id")) || ((Number) persisted.get("amount_minor")).longValue() != amount)
                    throw mismatch();
                if (old.equals(status) || "FAILED".equals(old) || "PENDING".equals(status)
                        || "SUCCEEDED".equals(old) && !verifiedReversal) return;
                db.update("UPDATE distribution_refund SET status=?,updated_at=CURRENT_TIMESTAMP(6) WHERE refund_id=? AND " + SCOPE,
                        status, id, row.provider(), row.merchant(), row.environment());
            }
            finance.refresh(current);
        });
    }

    public java.util.Map<PaymentIssue, Long> todoCounts() {
        var issues = PaymentIssue.values();
        String columns = java.util.Arrays.stream(issues)
                .map(issue -> "COUNT(CASE WHEN " + issuePredicate(issue) + " THEN 1 END)")
                .collect(java.util.stream.Collectors.joining(", "));
        return db.queryForObject("SELECT " + columns + " FROM distribution_payment p", (row, n) -> {
            var counts = new java.util.EnumMap<PaymentIssue, Long>(PaymentIssue.class);
            for (int column = 0; column < issues.length; column++) counts.put(issues[column], row.getLong(column + 1));
            return counts;
        });
    }

    public List<PaymentOperationsView.Order> search(String q, String status, String refund, PaymentIssue issue, int page) {
        String problem = issue == null ? "" : " AND (" + issuePredicate(issue) + ") ";
        boolean multi = attempts != null && attempts.getIfAvailable() != null;
        String fundsStatus = new DistributionFundsJournal(db).installed()
                ? "CASE WHEN " + PaymentIssue.FUNDS_LOST.predicate + " THEN 'FUNDS_LOST' WHEN "
                    + PaymentIssue.FUNDS_REVIEW.predicate + " THEN 'PAYMENT_REVIEW' ELSE p.status END"
                : "p.status";
        String select = "SELECT p.*, " + fundsStatus + " AS funds_status"
                + (multi ? ", COALESCE(a.actual_method,a.method) AS checkout_method FROM distribution_payment p"
                    + " LEFT JOIN distribution_payment_attempt a ON a.id=p.active_attempt_id" : " FROM distribution_payment p");
        return db.query(select + """
                 WHERE (?='' OR p.order_id=? OR p.creator_id=?) AND (?='' OR p.status=?) AND (?='' OR p.refund_status=?)
                """ + problem + """
                ORDER BY p.created_at DESC,p.order_id DESC LIMIT 20 OFFSET ?
                """, (rs, n) -> new PaymentOperationsView.Order(rs.getString("order_id"), rs.getString("creator_id"),
                channel(multi ? rs.getString("checkout_method") : null), rs.getString("status"), BigDecimal.valueOf(rs.getLong("amount_minor"), 2),
                rs.getString("currency"), rs.getString("failure_code"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("refund_status"), BigDecimal.valueOf(rs.getLong("refunded_minor"), 2), rs.getString("intent_id"), null,
                rs.getString("funds_status")),
                q, q, q, status, status, refund, refund, page * 20);
    }

    private String issuePredicate(PaymentIssue issue) {
        if ((issue==PaymentIssue.FUNDS_REVIEW || issue==PaymentIssue.FUNDS_LOST) && !new DistributionFundsJournal(db).installed()) return "1=0";
        if (issue==PaymentIssue.FUNDS_REVIEW) return issue.predicate + " AND NOT (" + PaymentIssue.FUNDS_LOST.predicate + ")";
        return issue.predicate;
    }

    private static String channel(String method) {
        if (method == null) return "STRIPE_WECHAT_PAY";
        return "PAYPAL".equals(method) ? method : "STRIPE_" + method;
    }

    private boolean hasMultichannelAttempt(String id) {
        try {
            return !db.queryForList("SELECT active_attempt_id FROM distribution_payment WHERE order_id=? AND active_attempt_id IS NOT NULL", id).isEmpty();
        } catch (org.springframework.jdbc.BadSqlGrammarException beforeMigration) {
            String state = beforeMigration.getSQLException().getSQLState();
            if ("42S22".equals(state) || "42122".equals(state)) return false;
            throw beforeMigration;
        }
    }

    boolean hasLinkedCheckout(String owner, String id) {
        var row = owned(owner, id);
        return "PENDING".equals(row.status()) && row.session() != null;
    }

    private Order owned(String owner, String id) {
        return db.query(SELECT + "order_id=? AND creator_id=?", DistributionPayments::readOrder,
                id, owner).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private boolean currentScope(Order row) {
        return row.provider().equals(stripe.provider()) && row.merchant().equals(stripe.merchantId())
                && row.environment().equals(stripe.environment());
    }

    Order lockOrder(Order row) {
        lockCreator(row.owner());
        return db.query(SELECT + "order_id=? AND creator_id=? AND " + SCOPE + " FOR UPDATE", DistributionPayments::readOrder,
                row.id(), row.owner(), row.provider(), row.merchant(), row.environment()).stream().findFirst()
                .orElseThrow(DistributionPayments::mismatch);
    }

    void lockCreator(String owner) {
        if (db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE", owner).isEmpty())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    void requireVerifiedIdentity(String owner) {
        var identities = db.queryForObject("""
                SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?)
                     + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)
                """, Integer.class, owner, owner);
        if (identities == null || identities == 0) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先登录账号。");
    }

    boolean acceptingNewOrders() { return accepting; }
    boolean stripePurchasingReady() { return stripeEnabled && settlement.getObject().schemaReady(); }

    private void requireAccepting() {
        if (!acceptingNewOrders() || !stripePurchasingReady())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "全球发行收款暂未开放。");
    }

    private boolean stripeMode(JsonNode fact) {
        return fact.path("livemode").isBoolean() && fact.path("livemode").asBoolean() == stripe.isLive();
    }

    private static Order readOrder(ResultSet rs, int row) throws SQLException {
        return new Order(rs.getString("order_id"), rs.getString("creator_id"), rs.getString("provider"),
                rs.getString("merchant"), rs.getString("environment"), rs.getString("currency"),
                rs.getLong("amount_minor"), rs.getString("status"), rs.getString("session_id"),
                rs.getString("intent_id"), rs.getTimestamp("created_at").toInstant(), rs.getString("failure_code"), rs.getBoolean("wechat_qr"));
    }

    private static String identifier(JsonNode value) { return value.isString() ? text(value) : text(value.path("id")); }
    private static String text(JsonNode value) { return value.asString(""); }
    private static String failureCode(String code, String fallback) {
        return code.matches("[A-Za-z0-9_]{1,80}") ? code : fallback;
    }
    private static IllegalStateException mismatch() { return new IllegalStateException("Verified distribution payment mismatch"); }
}
