package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Separately scoped mobile checkout. The browser return never establishes settlement. */
@Service
@Profile({"mysql", "test"})
final class WeChatH5Payments implements VerifiedPaymentProcessor {
    private static final Set<String> OPEN = Set.of("CREATING", "CREATION_UNKNOWN", "PENDING");
    private static final int LINK_SECONDS = 300;
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(WeChatH5Payments.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CreditsLedger ledger;
    private final WeChatPurchases purchases;
    private final AirwallexWeChatH5Gateway gateway;
    private final String returnOrigin;
    private final boolean accepting;

    @Autowired
    WeChatH5Payments(JdbcTemplate db, TransactionTemplate tx, CreditsLedger ledger, WeChatPurchases purchases,
                     Environment env) {
        this(db, tx, ledger, purchases, new AirwallexWeChatH5Gateway(
                env.getProperty("qingfeng.wechat.h5.live", Boolean.class, true),
                env.getProperty("qingfeng.wechat.h5.client-id", ""),
                env.getProperty("qingfeng.wechat.h5.api-key", ""),
                env.getProperty("qingfeng.wechat.h5.account-id", "")),
                env.getProperty("qingfeng.wechat.h5.return-origin", ""),
                env.getProperty("qingfeng.wechat.h5.accepting-new-orders", Boolean.class, false));
    }

    WeChatH5Payments(JdbcTemplate db, TransactionTemplate tx, CreditsLedger ledger, WeChatPurchases purchases,
                     AirwallexWeChatH5Gateway gateway, String returnOrigin, boolean accepting) {
        this.db = db;
        this.tx = tx;
        this.ledger = ledger;
        this.purchases = purchases;
        this.gateway = gateway;
        this.returnOrigin = origin(returnOrigin);
        this.accepting = accepting;
    }

    @Override public String provider() { return "AIRWALLEX_" + gateway.environment().toUpperCase(Locale.ROOT); }
    // This channel uses authenticated retrieval, including when the buyer never returns.
    @Override public boolean processNextEvent() { return false; }

    String availableOrigin() {
        return accepting && returnOrigin != null && configured() && purchases.available() ? returnOrigin : null;
    }

    boolean configured() {
        return gateway.configured() && ledger instanceof JdbcFencedCreditsLedger
                && MembershipChannelReservations.installed(db, "wechat_h5_payment");
    }

    String merchant() { return gateway.accountId(); }
    String environment() { return gateway.environment(); }

    boolean owns(String owner, String id) { return row(owner, id) != null; }

    String reserve(CreatorPrincipal creator, String quote) {
        if (owns(creator.id(), quote)) return quote;
        if (availableOrigin() == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "手机微信支付暂不可用");
        return purchases.reserveH5(creator, quote, provider(), order -> {
            String id = (String) order.get("id");
            if (db.queryForList("SELECT order_id FROM wechat_h5_payment WHERE order_id=?", String.class, id).isEmpty())
                db.update("""
                    INSERT INTO wechat_h5_payment (order_id,merchant,environment,return_url) VALUES (?,?,?,?)
                    """, id, merchant(), environment(), returnOrigin + "/recharge?wechat_order=" + id);
        });
    }

    record Readback(Map<String,Object> order, String redirect, String mobileOrigin) {}

    Readback order(String owner, String id, boolean resume, boolean cancel) {
        var current = requireRow(owner, id);
        if (cancel && OPEN.contains(current.get("status"))) {
            db.update("""
                UPDATE wechat_h5_payment SET cancel_requested=TRUE,checkout_url=NULL,next_check=CURRENT_TIMESTAMP(6)
                WHERE order_id=? AND merchant=? AND environment=?
                """, id, merchant(), environment());
        }
        if (OPEN.contains(current.get("status"))) {
            try {
                reconcile(requireRow(owner, id), resume && !cancel);
            } catch (RuntimeException failure) {
                if (resume || cancel) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "请核对原微信订单后重试");
            }
        }
        var result = requireRow(owner, id);
        String redirect = null;
        if (resume && "PENDING".equals(result.get("status")) && !Boolean.TRUE.equals(result.get("cancel_requested"))
                && validLink(result) && result.get("checkout_url") instanceof String url
                && AirwallexWeChatH5Gateway.trustedRedirect(url)) redirect = url;
        String mobileOrigin = redirect == null ? null : URI.create((String) result.get("return_url"))
                .resolve("/").toString();
        return new Readback(result, redirect, mobileOrigin == null ? null : origin(mobileOrigin));
    }

    private Map<String, Object> row(String owner, String id) {
        if (owner == null || id == null || !configured()) return null;
        return db.queryForList("""
            SELECT o.*,h.return_url,h.confirmation_at,h.checkout_url,h.cancel_requested,q.expires_at
            FROM payment_order o JOIN wechat_h5_payment h ON h.order_id=o.id
            JOIN wechat_payment_quote q ON q.order_id=o.id AND q.owner_id=o.creator_id
            WHERE o.id=? AND o.creator_id=? AND o.provider=? AND h.merchant=? AND h.environment=?
            """, id, owner, provider(), merchant(), environment()).stream().findFirst().orElse(null);
    }

    private Map<String, Object> requireRow(String owner, String id) {
        var result = row(owner, id);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return result;
    }

    private void reconcile(Map<String, Object> order, boolean resume) {
        String id = (String) order.get("id"), owner = (String) order.get("creator_id");
        long amount = ((BigDecimal) order.get("amount")).movePointRight(2).longValueExact();
        String intentId = (String) order.get("provider_link_id");
        boolean closing = mustClose(order);
        if (intentId == null) {
            if (closing) {
                // No confirmation is sent until its intent is persisted.
                db.update("""
                    UPDATE payment_order SET status='CANCELLED' WHERE id=? AND provider=? AND
                    provider_link_id IS NULL AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')
                    """, id, provider());
                return;
            }
            if (!resume) return;
            var created = gateway.create(id, amount, (String) order.get("return_url"));
            db.update("""
                UPDATE payment_order SET provider_link_id=?,status='PENDING' WHERE id=? AND provider=? AND
                provider_link_id IS NULL AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')
                """, created.id(), id, provider());
            order = requireRow(owner, id);
            intentId = (String) order.get("provider_link_id");
            if (!created.id().equals(intentId)) return;
        }
        var fact = gateway.retrieve(intentId, id, amount);
        order = requireRow(owner, id);
        closing = closing || mustClose(order) || resume && order.get("confirmation_at") != null && !validLink(order);
        boolean unpaid = switch (fact.state()) {
            case REQUIRES_PAYMENT_METHOD, REQUIRES_CUSTOMER_ACTION -> true;
            default -> false;
        };
        if (closing && unpaid) {
            try {
                fact = gateway.cancel(intentId, id, amount);
            } catch (AirwallexWeChatH5Gateway.ProviderException failure) {
                fact = gateway.retrieve(intentId, id, amount);
                if (fact.state() == AirwallexWeChatH5Gateway.State.REQUIRES_PAYMENT_METHOD
                        || fact.state() == AirwallexWeChatH5Gateway.State.REQUIRES_CUSTOMER_ACTION) throw failure;
            }
        } else if (resume && unpaid && OPEN.contains(order.get("status"))) {
            db.update("""
                UPDATE wechat_h5_payment SET confirmation_at=CURRENT_TIMESTAMP(6)
                WHERE order_id=? AND confirmation_at IS NULL AND cancel_requested=FALSE
                """, id);
            order = requireRow(owner, id);
            if (!mustClose(order) && validLink(order) && order.get("checkout_url") == null
                    && fact.redirectUrl() == null) {
                // Repeated and ambiguous confirms use the original idempotency key.
                fact = gateway.confirm(intentId, id, amount);
            }
        }
        switch (fact.state()) {
            case SUCCEEDED -> settle(owner, id, fact, gateway.refunds(fact));
            case CANCELLED -> db.update("""
                UPDATE payment_order SET status='CANCELLED' WHERE id=? AND provider=? AND provider_link_id=?
                  AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')
                """, id, provider(), intentId);
            case REQUIRES_CUSTOMER_ACTION -> {
                if (fact.redirectUrl() != null && AirwallexWeChatH5Gateway.trustedRedirect(fact.redirectUrl()))
                    db.update("""
                        UPDATE wechat_h5_payment SET checkout_url=? WHERE order_id=? AND confirmation_at IS NOT NULL
                          AND cancel_requested=FALSE
                        """, fact.redirectUrl(), id);
            }
            case PENDING -> db.update(
                    "UPDATE wechat_h5_payment SET checkout_url=NULL WHERE order_id=?", id);
            case REQUIRES_PAYMENT_METHOD -> { }
        }
    }

    private void settle(String owner, String id, AirwallexWeChatH5Gateway.Snapshot fact,
                        List<AirwallexWeChatH5Gateway.Refund> refunds) {
        var captured = new LinkedHashMap<String, Long>();
        for (var refund : refunds) {
            if (refund.amountMinor() <= 0 || captured.putIfAbsent(refund.id(), refund.amountMinor()) != null)
                throw new IllegalStateException("Invalid WeChat refund evidence");
        }
        long refunded = captured.values().stream().reduce(0L, Math::addExact);
        if (refunded > fact.amountMinor() || fact.attemptId() == null)
            throw new IllegalStateException("Invalid WeChat settlement evidence");
        tx.executeWithoutResult(status -> {
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, owner);
            var order = db.queryForMap("""
                SELECT * FROM payment_order WHERE id=? AND creator_id=? AND provider=? FOR UPDATE
                """, id, owner, provider());
            if (!fact.id().equals(order.get("provider_link_id")) || !id.equals(fact.orderId()))
                throw new IllegalStateException("WeChat order identity mismatch");
            var receipt = new WeChatPurchases.Receipt(id, owner, fact.attemptId(), fact.id(),
                    fact.amountMinor(), refunded, Map.copyOf(captured));
            if (!"PAID".equals(order.get("status"))) {
                if (!OPEN.contains(order.get("status")) && !"CANCELLED".equals(order.get("status")))
                    throw new IllegalStateException("Unexpected settled WeChat order");
                if (!purchases.creditH5(order, receipt)) throw new IllegalStateException("WeChat quote proof is absent");
                db.update("UPDATE payment_order SET status='PAID',provider_capture_id=? WHERE id=?", fact.attemptId(), id);
                if (!purchases.recurringOrder(order)) {
                    ((JdbcFencedCreditsLedger) ledger).bindPayment("AIRWALLEX", merchant(), environment(),
                            owner, id, fact.attemptId(), "CNY");
                }
                order = db.queryForMap("SELECT * FROM payment_order WHERE id=?", id);
            } else if (!Objects.equals(fact.attemptId(), order.get("provider_capture_id"))) {
                throw new IllegalStateException("WeChat settlement attempt changed");
            }
            purchases.applyH5Refunds(order, receipt, merchant(), environment());
            db.update("UPDATE wechat_h5_payment SET checkout_url=NULL WHERE order_id=?", id);
        });
    }

    @Override public void reconcileOrders() {
        if (!configured()) return;
        var due = db.queryForList("""
            SELECT o.id,o.creator_id,o.status FROM wechat_h5_payment h JOIN payment_order o ON o.id=h.order_id
            WHERE h.merchant=? AND h.environment=? AND o.provider=? AND h.next_check<=CURRENT_TIMESTAMP(6)
              AND o.status IN ('CREATING','CREATION_UNKNOWN','PENDING','PAID')
            ORDER BY h.next_check,o.id LIMIT 8
            """, merchant(), environment(), provider());
        for (var item : due) {
            String id = (String) item.get("id"), owner = (String) item.get("creator_id");
            int delay = "PAID".equals(item.get("status")) ? 120 : 1;
            if (db.update("""
                UPDATE wechat_h5_payment SET next_check=TIMESTAMPADD(MINUTE,?,CURRENT_TIMESTAMP(6))
                WHERE order_id=? AND next_check<=CURRENT_TIMESTAMP(6)
                """, delay, id) != 1) continue;
            try {
                reconcile(requireRow(owner, id), false);
            } catch (RuntimeException failure) {
                LOG.warn("wechat_h5_reconcile_failure order={} errorClass={}", id, failure.getClass().getSimpleName());
            }
        }
    }

    private static boolean mustClose(Map<String, Object> row) {
        return Boolean.TRUE.equals(row.get("cancel_requested"))
                || !((Timestamp) row.get("expires_at")).toInstant().isAfter(Instant.now());
    }

    private static boolean validLink(Map<String, Object> row) {
        return row.get("confirmation_at") instanceof Timestamp sent
                && sent.toInstant().plusSeconds(LINK_SECONDS).isAfter(Instant.now());
    }

    private static String origin(String value) {
        try {
            var uri = URI.create(value);
            if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getPort() == -1 && (uri.getPath().isEmpty() || "/".equals(uri.getPath()))
                    && uri.getRawQuery() == null && uri.getRawFragment() == null)
                return "https://" + uri.getHost();
        } catch (IllegalArgumentException invalid) {
            // No verified return origin is available for new orders.
        }
        return null;
    }
}
