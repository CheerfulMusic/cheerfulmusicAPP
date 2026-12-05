package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only payment view. The payments domain remains responsible for transaction status. */
public final class PaymentOperationsView {
    public record Order(String orderId, String userId, String channel, String status, BigDecimal amount,
                        String currency, String failureCode, Instant createdAt, String refundStatus,
                        BigDecimal refundedAmount, String transactionId, String paymentMethod, String fundsStatus) {
        public Order(String orderId, String userId, String channel, String status, BigDecimal amount, String currency,
                     String failureCode, Instant createdAt, String refundStatus, BigDecimal refundedAmount, String transactionId, String paymentMethod) {
            this(orderId,userId,channel,status,amount,currency,failureCode,createdAt,refundStatus,refundedAmount,transactionId,paymentMethod,null);
        }
        public Order(String orderId, String userId, String channel, String status, BigDecimal amount, String currency,
                     String failureCode, Instant createdAt, String refundStatus, BigDecimal refundedAmount, String transactionId) {
            this(orderId, userId, channel, status, amount, currency, failureCode, createdAt, refundStatus, refundedAmount, transactionId, null);
        }
        public Order(String orderId, String userId, String channel, String status, BigDecimal amount,
                     String currency, String failureCode, Instant createdAt, String refundStatus, BigDecimal refundedAmount) {
            this(orderId, userId, channel, status, amount, currency, failureCode, createdAt, refundStatus, refundedAmount, null);
        }
        public Order(String orderId, String userId, String channel, String status, BigDecimal amount,
                     String currency, String failureCode, Instant createdAt) {
            this(orderId, userId, channel, status, amount, currency, failureCode, createdAt, null, null);
        }
    }
    private final JdbcTemplate jdbc;

    public PaymentOperationsView(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    private static String checkoutMethod(String provider, String packageId) {
        if ("PAYPAL".equals(provider) || "PAYPAL_SANDBOX".equals(provider) || "PAYPAL_LIVE".equals(provider)) return "PAYPAL";
        if ("AIRWALLEX_LIVE".equals(provider) || "AIRWALLEX_SANDBOX".equals(provider)) return "WECHAT_PAY";
        if (!"STRIPE_SANDBOX".equals(provider) && !"STRIPE_LIVE".equals(provider) || packageId == null) return null;
        try {
            return StripePaymentMethods.checkoutMethodForStoredOffer(packageId).toUpperCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException unknownOffer) {
            return null;
        }
    }

    public List<Order> search(String q, String status, int page) {
        String query = q.strip();
        return jdbc.query("""
                SELECT id, creator_id, provider, status, amount, currency, failure_code, created_at, package_id
                FROM payment_order
                WHERE (?='' OR id=? OR creator_id=?) AND (?='' OR status=?)
                ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET ?
                """, (row, n) -> new Order(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getBigDecimal(5), row.getString(6), row.getString(7), row.getTimestamp(8).toInstant(), null, null, null,
                checkoutMethod(row.getString(3), row.getString(9))),
                query, query, query, status, status, page * 20);
    }
}
