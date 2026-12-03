package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

public final class DistributionPaymentFinance {
    private static final String REQUESTS = """
            SELECT id,platform_id,amount_minor,currency,status,request_reason,requested_by,requested_at,
                   reviewed_by,reviewed_at,review_note,receipt_id,receipt_by,receipt_at,resolved_at
            FROM distribution_channel_refund WHERE order_id=?
            """;
    private static final Set<String> REVIEWABLE = Set.of("REQUESTED", "CLAIM_REQUESTED");
    private static final Set<String> RETRYABLE = Set.of("REJECTED", "FAILED", "REVERSED");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DistributionService distribution;
    private final DistributionPayments payments;
    private final ObjectMapper json = new ObjectMapper();

    DistributionPaymentFinance(JdbcTemplate db, TransactionTemplate tx, DistributionService distribution, DistributionPayments payments) {
        this.db = db;
        this.tx = tx;
        this.distribution = distribution;
        this.payments = payments;
    }

    public record Attempt(String id, String method, String provider, String currency, long amountMinor, String status,
                          String failureCode, String transactionId, Instant createdAt, Instant checkedAt) {}
    public record Check(String attemptId, String source, String result, String failureCode, Instant at) {}
    public record Receipt(String id, String provider, long amountMinor, String status, Instant at) {}
    public record Channel(String platform, long amountMinor, boolean refunded, boolean canRequest, boolean canAllocate) {}
    public record Request(String id, String platform, long amountMinor, String currency, String status, String reason,
                          String requestedBy, Instant requestedAt, String reviewedBy, Instant reviewedAt, String reviewNote,
                          String receiptId, String receiptBy, Instant receiptAt, Instant resolvedAt) {}
    public record Detail(String orderId, String currency, long paidMinor, long refundedMinor, long unallocatedMinor, String refundStatus,
                         List<Attempt> attempts, List<Check> checks, List<Receipt> receipts, List<Channel> channels,
                         List<Request> requests, String employeeId, boolean canReview, boolean localAcceptance,
                         List<FundsEvent> fundsEvents, String fundsStatus) {}
    public record FundsEvent(String kind, String resourceId, String captureId, String currency, long affectedMinor,
                             String state, long lossMinor, String withdrawalId, String returnId, Instant updatedAt) {}
    private record Balance(long refunded, long reserved, long unallocated) {}
    private record Allocation(String request, String platform, long amount, String status, String providerStatus) {}

    public boolean canReview(String employeeId, boolean localAdmin) {
        return localAdmin || !db.queryForList("SELECT staff_id FROM distribution_refund_staff WHERE staff_id=?", employeeId).isEmpty();
    }

    public Detail detail(String orderId, String employeeId, boolean mayRequest, boolean mayReview, boolean localAcceptance) {
        var payment = payments.financeOrder(orderId);
        var order = distribution.get(payment.owner(), orderId);
        var requests = requests(orderId);
        Balance balance = balance(orderId, requests);
        Map<String, Integer> prices = capturedPrices(payment, order);
        var availableReceipts = unclaimedReceipts(payment);
        var channels = order.platforms().stream().map(platform -> {
            long amount = prices.getOrDefault(platform.id(), 0);
            boolean available = mayRequest && amount > 0 && !platform.refunded()
                    && requests.stream().noneMatch(request -> request.platform().equals(platform.id()) && !RETRYABLE.contains(request.status()));
            return new Channel(platform.id(), amount, platform.refunded(), available
                    && newRefundsAllowed(payment) && balance.unallocated() == 0 && amount <= payment.amount() - balance.refunded() - balance.reserved(),
                    available && availableReceipts.stream().anyMatch(receipt -> receipt.amountMinor() == amount));
        }).toList();
        return new Detail(orderId, payment.currency(), "PAID".equals(payment.status()) ? payment.amount() : 0,
                balance.refunded(), balance.unallocated(), db.queryForObject(
                        "SELECT refund_status FROM distribution_payment WHERE order_id=?", String.class, orderId),
                attempts(payment), checks(payment), receipts(orderId), channels,
                requests, employeeId, mayReview, localAcceptance, fundsEvents(payment), order.payment().name());
    }

    public void request(String orderId, String platform, String reason, String employee) {
        request(orderId, platform, reason, employee, false);
    }

    public void request(String orderId, String platform, String reason, String employee, boolean claimOnly) {
        var payment = payments.financeOrder(orderId);
        tx.executeWithoutResult(transaction -> {
            var parent = payments.lockOrder(payment);
            var order = distribution.get(parent.owner(), orderId);
            var requests = requests(orderId);
            if (requests.stream().anyMatch(item -> item.platform().equals(platform) && !RETRYABLE.contains(item.status())))
                throw conflict("该发行渠道已有退款申请。");
            long amount = capturedPrices(parent, order).getOrDefault(platform, 0);
            Balance balance = balance(orderId, requests);
            boolean canAllocate = unclaimedReceipts(parent).stream().anyMatch(receipt -> receipt.amountMinor() == amount);
            if (amount <= 0 || order.platforms().stream().anyMatch(channel -> channel.id().equals(platform) && channel.refunded())
                    || (claimOnly ? !canAllocate
                        : !newRefundsAllowed(parent) || balance.unallocated() != 0 || amount > parent.amount() - balance.refunded() - balance.reserved()))
                throw conflict("请先核对原支付记录与可退金额。");
            db.update("""
                    INSERT INTO distribution_channel_refund
                    (id,order_id,platform_id,amount_minor,currency,provider,merchant,environment,status,request_reason,requested_by,requested_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                    """, UUID.randomUUID().toString(), orderId, platform, amount, parent.currency(), parent.provider(),
                    parent.merchant(), parent.environment(), claimOnly ? "CLAIM_REQUESTED" : "REQUESTED", reason.strip(), employee);
        });
    }

    public record ReviewAccess(String employee, boolean mayReview, boolean localAdmin) {}

    public void review(String orderId, String refundId, boolean approve, String note, ReviewAccess access) {
        review(orderId, refundId, approve, note, access, null);
    }

    public void review(String orderId, String refundId, boolean approve, String note, ReviewAccess access, String receiptId) {
        if (!access.mayReview()) throw forbidden();
        var request = requireRequest(orderId, refundId);
        if (!access.localAdmin() && access.employee().equals(request.requestedBy())) throw forbidden();
        if (!REVIEWABLE.contains(request.status())) throw conflict("退款申请已处理，请刷新。");
        var parent = payments.financeOrder(orderId);
        boolean allocate = approve && receiptId != null && !receiptId.isBlank();
        if (approve && "CLAIM_REQUESTED".equals(request.status()) && !allocate)
            throw conflict("认领申请必须选择成功的原退款回执，请重新核对。");
        // Supplier reads stay outside the order lock. The verified fact and its allocation commit together.
        var proof = allocate ? payments.verifiedRefund(parent, receiptId) : null;
        if (allocate && !proof.succeeded()) {
            // A proven funds return is an independent financial fact even when allocation is refused.
            proof.apply().run();
            throw conflict("支付渠道尚未确认退款成功，当前无法认领此回执。");
        }
        if (allocate && proof.amount() != request.amountMinor())
            throw conflict("回执金额与该渠道的实付分摊不一致。");
        try {
            tx.executeWithoutResult(transaction -> {
                var current = payments.lockOrder(parent);
                var locked = requireRequest(orderId, refundId);
                if (!REVIEWABLE.contains(locked.status())) throw conflict("退款申请已处理，请刷新。");
                if (!access.localAdmin() && access.employee().equals(locked.requestedBy())) throw forbidden();
                if (!locked.currency().equals(current.currency())) throw conflict("申请币种与实付不一致。");
                if (approve) {
                    var order = distribution.get(current.owner(), orderId);
                    long amount = capturedPrices(current, order).getOrDefault(locked.platform(), 0);
                    if (amount != locked.amountMinor() || order.platforms().stream()
                            .anyMatch(channel -> channel.id().equals(locked.platform()) && channel.refunded()))
                        throw conflict("请核对该渠道的实付与退款状态。");
                    if (allocate) {
                        requireUnclaimedReceipt(current, receiptId, locked.amountMinor());
                        proof.apply().run();
                        requireUnclaimedReceipt(current, receiptId, locked.amountMinor());
                    } else {
                        Balance balance = balance(orderId, requests(orderId));
                        if (!newRefundsAllowed(current) || balance.unallocated() != 0 || balance.refunded() + balance.reserved() > current.amount())
                            throw conflict("请先选择已核验的退款回执，或核对其他申请与净可退金额。");
                    }
                }
                db.update("""
                        UPDATE distribution_channel_refund SET status=?,reviewed_by=?,reviewed_at=CURRENT_TIMESTAMP(6),review_note=?
                        WHERE order_id=? AND id=?
                        """, approve ? "APPROVED" : "REJECTED", access.employee(), note.strip(), orderId, refundId);
                if (allocate) {
                    db.update("""
                            UPDATE distribution_channel_refund SET status='AWAITING_RECEIPT',receipt_id=?,receipt_by=?,
                              receipt_at=CURRENT_TIMESTAMP(6) WHERE order_id=? AND id=?
                            """, receiptId, access.employee(), orderId, refundId);
                    refresh(current);
                }
            });
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw conflict("这张退款回执已经关联其他申请。");
        }
    }

    private void requireUnclaimedReceipt(DistributionPayments.Order payment, String receiptId, long amount) {
        if (unclaimedReceipts(payment).stream().noneMatch(receipt -> receipt.id().equals(receiptId) && receipt.amountMinor() == amount))
            throw conflict("此回执已撤回、已被认领或与原支付不匹配，请重新核对。");
    }

    private List<Receipt> unclaimedReceipts(DistributionPayments.Order payment) {
        return db.query("""
                SELECT v.refund_id,v.provider,v.amount_minor,v.status,v.updated_at FROM distribution_refund v
                WHERE v.order_id=? AND v.provider=? AND v.merchant=? AND v.environment=? AND v.status='SUCCEEDED'
                  AND NOT EXISTS (SELECT 1 FROM distribution_channel_refund r
                    WHERE r.provider=v.provider AND r.merchant=v.merchant AND r.environment=v.environment AND r.receipt_id=v.refund_id)
                """, (row, n) -> new Receipt(row.getString(1), row.getString(2), row.getLong(3), row.getString(4),
                row.getTimestamp(5).toInstant()), payment.id(), payment.provider(), payment.merchant(), payment.environment());
    }

    public Request receiptRequest(String orderId, String refundId, ReviewAccess access) {
        if (!access.mayReview()) throw forbidden();
        var request = requireRequest(orderId, refundId);
        if (!access.localAdmin() && access.employee().equals(request.requestedBy())) throw forbidden();
        if (!Set.of("APPROVED", "AWAITING_RECEIPT", "CONFIRMED").contains(request.status()))
            throw conflict("请先完成财务复核。");
        return request;
    }

    public void confirm(String orderId, String refundId, String receiptId, ReviewAccess access) {
        var request = receiptRequest(orderId, refundId, access);
        if (request.receiptId() != null && !request.receiptId().equals(receiptId)) throw conflict("此申请已关联另一张回执。");
        if ("CONFIRMED".equals(request.status())) return;
        var parent = payments.financeOrder(orderId);
        var proof = payments.verifiedRefund(parent, receiptId);
        if (proof.amount() != request.amountMinor() || !parent.currency().equals(request.currency()))
            throw conflict("回执金额或币种与该渠道的实付分摊不一致。");
        String priorState = receiptState(parent, receiptId);
        if (!proof.succeeded()) {
            proof.apply().run();
            if ("SUCCEEDED".equals(priorState) || !"PENDING".equals(receiptState(parent, receiptId)))
                throw conflict("支付渠道尚未确认退款成功，请重新核对已有回执。");
        }
        try {
            tx.executeWithoutResult(transaction -> {
                var current = payments.lockOrder(parent);
                var locked = receiptRequest(orderId, refundId, access);
                String currentState = receiptState(current, receiptId);
                if (!proof.succeeded() && !"PENDING".equals(currentState)
                        || "SUCCEEDED".equals(priorState) && !"SUCCEEDED".equals(currentState))
                    throw conflict("回执状态已变更，请重新核对。");
                if (locked.receiptId() != null && !locked.receiptId().equals(receiptId)) throw conflict("此申请已关联另一张回执。");
                if (!"CONFIRMED".equals(locked.status())) {
                    db.update("""
                            UPDATE distribution_channel_refund SET status='AWAITING_RECEIPT',receipt_id=?,receipt_by=?,
                              receipt_at=COALESCE(receipt_at,CURRENT_TIMESTAMP(6)) WHERE order_id=? AND id=?
                            """, receiptId, access.employee(), orderId, refundId);
                }
                if (proof.succeeded()) proof.apply().run();
                refresh(current);
            });
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw conflict("这张退款回执已经关联其他申请。");
        }
    }

    private String receiptState(DistributionPayments.Order payment, String receiptId) {
        return db.queryForList("""
                SELECT status FROM distribution_refund WHERE order_id=? AND provider=? AND merchant=? AND environment=? AND refund_id=?
                """, String.class, payment.id(), payment.provider(), payment.merchant(), payment.environment(), receiptId)
                .stream().findFirst().orElse("");
    }

    void refresh(DistributionPayments.Order payment) {
        String id = payment.id();
        var matched = db.query("""
                SELECT r.id,r.platform_id,r.amount_minor,r.status,v.status AS provider_status
                FROM distribution_channel_refund r JOIN distribution_refund v
                  ON v.provider=r.provider AND v.merchant=r.merchant AND v.environment=r.environment
                 AND v.refund_id=r.receipt_id AND v.order_id=r.order_id AND v.amount_minor=r.amount_minor
                WHERE r.order_id=? AND r.status IN ('AWAITING_RECEIPT','CONFIRMED')
                """, (row, n) -> new Allocation(row.getString(1), row.getString(2), row.getLong(3),
                row.getString(4), row.getString(5)), id);
        var channels = new HashSet<String>();
        long allocated = 0;
        for (var item : matched) {
            String state = switch (item.providerStatus()) {
                case "SUCCEEDED" -> "CONFIRMED";
                case "FAILED" -> "CONFIRMED".equals(item.status()) ? "REVERSED" : "FAILED";
                default -> item.status();
            };
            if (!item.status().equals(state)) db.update("""
                    UPDATE distribution_channel_refund SET status=?,resolved_at=CURRENT_TIMESTAMP(6) WHERE order_id=? AND id=?
                    """, state, id, item.request());
            if ("SUCCEEDED".equals(item.providerStatus())) {
                if (!channels.add(item.platform())) throw conflict("同一渠道存在重复有效退款。");
                allocated += item.amount();
            }
        }
        long settled = refunded(id);
        if (settled > payment.amount() || allocated > settled) throw conflict("退款金额待核对。");
        boolean pending = !db.queryForList("SELECT refund_id FROM distribution_refund WHERE order_id=? AND status='PENDING'", id).isEmpty();
        var state = settled == payment.amount() ? DistributionOrder.Payment.REFUNDED
                : settled > 0 ? DistributionOrder.Payment.PARTIALLY_REFUNDED : DistributionOrder.Payment.PAID;
        String summary = state == DistributionOrder.Payment.REFUNDED ? "REFUNDED" : pending ? "PENDING"
                : settled > 0 ? "PARTIALLY_REFUNDED" : receipts(id).isEmpty() ? "NONE" : "FAILED";
        db.update("UPDATE distribution_payment SET refund_status=?,refunded_minor=? WHERE order_id=?", summary, settled, id);
        distribution.recordVerifiedRefunds(payment.owner(), id, new DistributionFundsJournal(db).project(payment, state),
                Set.copyOf(channels), settled > 0 && settled == allocated);
    }

    private List<FundsEvent> fundsEvents(DistributionPayments.Order payment) {
        if (!new DistributionFundsJournal(db).installed()) return List.of();
        return db.query("""
                SELECT kind,resource_id,capture_id,currency,affected_minor,state,loss_minor,withdrawal_id,return_id,updated_at
                FROM distribution_payment_financial_event WHERE order_id=? AND provider=? AND merchant=? AND environment=?
                ORDER BY updated_at,kind,resource_id
                """, (r,n) -> new FundsEvent(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getString(6),r.getLong(7),r.getString(8),r.getString(9),r.getTimestamp(10).toInstant()),
                payment.id(),payment.provider(),payment.merchant(),payment.environment());
    }

    private boolean newRefundsAllowed(DistributionPayments.Order payment) {
        return new DistributionFundsJournal(db).project(payment, DistributionOrder.Payment.PAID) == DistributionOrder.Payment.PAID;
    }

    private Map<String, Integer> capturedPrices(DistributionPayments.Order payment, DistributionOrder order) {
        if (!"PAID".equals(payment.status()) || payment.intent() == null || payment.amount() <= 0) return Map.of();
        var snapshot = db.query("""
                SELECT a.platform_amounts FROM distribution_payment p JOIN distribution_payment_attempt a ON a.id=p.active_attempt_id
                WHERE p.order_id=? AND a.status='PAID' AND a.currency=p.currency AND a.amount_minor=p.amount_minor
                  AND a.provider=p.provider AND a.merchant=p.merchant AND a.environment=p.environment AND a.transaction_id=p.intent_id
                """, (row, n) -> row.getString(1), payment.id());
        var amounts = new LinkedHashMap<String, Integer>();
        if (snapshot.isEmpty()) {
            if (!db.queryForList("SELECT active_attempt_id FROM distribution_payment WHERE order_id=? AND active_attempt_id IS NOT NULL",
                    payment.id()).isEmpty() || !payment.currency().equals(order.currency())) return Map.of();
            order.platforms().forEach(channel -> amounts.put(channel.id(), channel.priceMinor()));
        } else {
            var data = json.readTree(snapshot.get(0));
            for (var entry : data.properties()) {
                if (!entry.getValue().isIntegralNumber() || !entry.getValue().canConvertToInt()) return Map.of();
                amounts.put(entry.getKey(), entry.getValue().asInt());
            }
        }
        if (!amounts.keySet().equals(order.platforms().stream().map(DistributionOrder.Platform::id).collect(java.util.stream.Collectors.toSet()))
                || amounts.values().stream().anyMatch(amount -> amount <= 0)
                || amounts.values().stream().mapToLong(Integer::longValue).sum() != payment.amount()) return Map.of();
        return amounts;
    }

    private Balance balance(String id, List<Request> requests) {
        long settled = refunded(id);
        long allocated = requests.stream().filter(request -> "CONFIRMED".equals(request.status())).mapToLong(Request::amountMinor).sum();
        long reserved = requests.stream().filter(request -> Set.of("REQUESTED", "APPROVED", "AWAITING_RECEIPT").contains(request.status()))
                .mapToLong(Request::amountMinor).sum();
        long unmatchedPending = db.queryForObject("""
                SELECT COALESCE(SUM(v.amount_minor),0) FROM distribution_refund v
                WHERE v.order_id=? AND v.status='PENDING' AND NOT EXISTS (
                  SELECT 1 FROM distribution_channel_refund r WHERE r.order_id=v.order_id
                  AND r.provider=v.provider AND r.merchant=v.merchant AND r.environment=v.environment
                  AND r.receipt_id=v.refund_id AND r.status='AWAITING_RECEIPT')
                """, Long.class, id);
        return new Balance(settled, reserved + unmatchedPending, Math.max(0, settled - allocated));
    }

    private long refunded(String id) {
        return db.queryForObject("SELECT COALESCE(SUM(amount_minor),0) FROM distribution_refund WHERE order_id=? AND status='SUCCEEDED'",
                Long.class, id);
    }

    private List<Receipt> receipts(String id) {
        return db.query("""
                SELECT refund_id,provider,amount_minor,status,updated_at FROM distribution_refund
                WHERE order_id=? ORDER BY updated_at DESC,refund_id
                """, (row, n) -> new Receipt(row.getString(1), row.getString(2), row.getLong(3), row.getString(4),
                row.getTimestamp(5).toInstant()), id);
    }

    private List<Attempt> attempts(DistributionPayments.Order payment) {
        var rows = db.query("""
                SELECT id,COALESCE(actual_method,method),provider,currency,amount_minor,status,
                       COALESCE(failure_code,CASE status WHEN 'EXPIRED' THEN 'CHECKOUT_EXPIRED'
                           WHEN 'FAILED' THEN 'PAYMENT_ATTEMPT_FAILED' WHEN 'CLOSED' THEN 'USER_CLOSED' END),
                       transaction_id,created_at,checked_at FROM distribution_payment_attempt WHERE order_id=? ORDER BY created_at DESC,id
                """, (row, n) -> new Attempt(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getLong(5), row.getString(6), row.getString(7), row.getString(8), at(row, 9), at(row, 10)), payment.id());
        if (!rows.isEmpty() || payment.session() == null) return rows;
        return db.query("""
                SELECT session_id,provider,currency,amount_minor,status,failure_code,intent_id,created_at,checked_at
                FROM distribution_payment WHERE order_id=?
                """, (row, n) -> new Attempt(row.getString(1), "LEGACY", row.getString(2), row.getString(3), row.getLong(4),
                row.getString(5), row.getString(6), row.getString(7), at(row, 8), at(row, 9)), payment.id());
    }

    private List<Check> checks(DistributionPayments.Order payment) {
        return db.query("""
                SELECT c.attempt_id,c.source,c.result,c.failure_code,c.checked_at
                FROM distribution_attempt_check c JOIN distribution_payment_attempt a ON a.id=c.attempt_id
                WHERE a.order_id=? ORDER BY c.checked_at DESC,c.id DESC LIMIT 200
                """, (row, n) -> new Check(row.getString(1), row.getString(2), row.getString(3), row.getString(4), at(row, 5)), payment.id());
    }

    private List<Request> requests(String orderId) {
        return db.query(REQUESTS + " ORDER BY requested_at DESC,id DESC", DistributionPaymentFinance::requestRow, orderId);
    }

    private Request requireRequest(String orderId, String refundId) {
        return db.query(REQUESTS + " AND id=?", DistributionPaymentFinance::requestRow, orderId, refundId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "退款申请不存在。"));
    }

    private static Request requestRow(ResultSet row, int n) throws SQLException {
        return new Request(row.getString(1), row.getString(2), row.getLong(3), row.getString(4), row.getString(5), row.getString(6),
                row.getString(7), at(row, 8), row.getString(9), at(row, 10), row.getString(11), row.getString(12), row.getString(13),
                at(row, 14), at(row, 15));
    }

    private static Instant at(ResultSet row, int index) throws SQLException {
        var time = row.getTimestamp(index);
        return time == null ? null : time.toInstant();
    }

    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN, "需要独立财务复核权限。"); }
}
