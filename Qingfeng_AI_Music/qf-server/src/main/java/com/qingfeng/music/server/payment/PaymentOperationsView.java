package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only payment view. The payments domain remains responsible for transaction status. */
public final class PaymentOperationsView {
    public record Order(String orderId, String userId, String channel, String status, BigDecimal amount,
                        String currency, String failureCode, Instant createdAt, String refundStatus,
                        BigDecimal refundedAmount, String transactionId) {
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

    public List<Order> search(String q, String status, int page) {
        String query = q.strip();
        return jdbc.query("""
                SELECT id, creator_id, provider, status, amount, currency, failure_code, created_at
                FROM payment_order
                WHERE (?='' OR id=? OR creator_id=?) AND (?='' OR status=?)
                ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET ?
                """, (row, n) -> new Order(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getBigDecimal(5), row.getString(6), row.getString(7), row.getTimestamp(8).toInstant()),
                query, query, query, status, status, page * 20);
    }
}
