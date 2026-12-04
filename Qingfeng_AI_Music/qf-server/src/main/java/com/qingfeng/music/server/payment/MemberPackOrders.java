package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Quotes and reserves the paid period shown at checkout. Settlement always uses the saved snapshot. */
final class MemberPackOrders {
    // Hosted Checkout requires at least 30 minutes. Leave a minute for the provider request.
    static final Duration STRIPE_WINDOW = Duration.ofMinutes(31);
    static final String LATE_RECEIPT = "MEMBER_PACK_EXPIRED_AT_SETTLEMENT";
    private final JdbcTemplate db;
    private final CreditsLedger ledger;

    MemberPackOrders(JdbcTemplate db, CreditsLedger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    record Quote(String reference, Instant endsAt, Instant salesUntil, boolean canBuy, int remainderCents) {}

    boolean customReady() {
        if (!(ledger instanceof JdbcFencedCreditsLedger fenced) || !fenced.hasMembershipPeriods()
                || !fenced.membershipPeriods().customPacksInstalled()) return false;
        try {
            return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='72' AND success=1
                    AND script='V72__member_pack_cent_carry.sql')
                """,Boolean.class));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return false;
        }
    }

    void requireCurrentOffer(String sku) {
        boolean ready = customReady();
        boolean custom = com.qingfeng.music.credits.CustomMemberPack.fromSku(sku).isPresent();
        if (ready && !custom)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"增量包报价已更新，请刷新后选择充值金额");
        if (!ready && custom)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"自定义增量包暂未开放");
        if (ready && custom) {
            long cents = com.qingfeng.music.credits.CustomMemberPack.fromSku(sku).orElseThrow().cents();
            if (cents < 1300 || cents > 13000 || cents % 1300 != 0)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择 13 至 130 美元的增量包，每档增加 13 美元");
        }
    }

    boolean schemaReady() {
        if (!(ledger instanceof JdbcFencedCreditsLedger fenced) || !fenced.hasMembershipPeriods()) return false;
        try {
            return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history
                    WHERE version='70' AND success=1 AND script='V70__member_credit_pack_orders.sql')
                  AND 7=(SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND ((table_name='payment_order' AND column_name IN ('topup_period_ref','topup_ends_at'))
                      OR (table_name='membership_period' AND column_name IN ('invoice_ref','owner_id','starts_at','ends_at'))
                      OR (table_name='p0_credit_batch' AND column_name='membership_period_ref')))
                """, Boolean.class));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return false;
        }
    }

    void requireSchema() {
        if (!schemaReady()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"增量包暂未开放购买");
    }

    Quote quote(String owner, Duration window) {
        if (owner == null || !(ledger instanceof JdbcFencedCreditsLedger fenced)) return null;
        return db.query("""
            SELECT p.invoice_ref, p.ends_at, CURRENT_TIMESTAMP(6) AS checked_at
            FROM membership_period p WHERE p.owner_id=? AND p.starts_at<=CURRENT_TIMESTAMP(6)
              AND CURRENT_TIMESTAMP(6)<p.ends_at
            """ + fenced.membershipPeriods().funding().eligiblePeriodFilter(), (rs, n) -> {
                Instant end = rs.getTimestamp("ends_at").toInstant();
                Instant until = end.minus(window);
                String invoice = rs.getString("invoice_ref");
                int remainder = fenced.membershipPeriods().packRemainder(owner,invoice,false);
                return new Quote(invoice, end, until, rs.getTimestamp("checked_at").toInstant().isBefore(until),remainder);
            }, owner).stream().findFirst().orElse(null);
    }

    Quote requireQuote(String owner, String expected, Duration window) {
        Quote quote = quote(owner, window);
        if (quote == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅有效会员可购买增量包");
        if (!quote.reference().equals(expected))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "会员周期已变更，请刷新并确认新的到期时间");
        if (!quote.canBuy()) throw new ResponseStatusException(HttpStatus.CONFLICT, "本期已临近结束，此支付方式暂时无法加购");
        return quote;
    }

    /** Called inside the order transaction, while the creator row is locked. */
    void reserve(String owner, String id, String sku, String expectedPeriod, Duration window) {
        Quote quote = requireQuote(owner, expectedPeriod, window);
        requireCurrentOffer(sku);
        var custom = com.qingfeng.music.credits.CustomMemberPack.fromSku(sku);
        if (custom.isPresent()) {
            int remainder = ((JdbcFencedCreditsLedger)ledger).membershipPeriods().packRemainder(owner,quote.reference(),true);
            if (custom.get().quotedRemainder()!=remainder)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"本期结转余数已变更，请刷新报价后确认");
        }
        Integer identities = db.queryForObject("""
            SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?)
                 + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)
                 + (SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)
            """, Integer.class, owner, owner, owner);
        if (identities == null || identities == 0) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先登录会员账号");
        if (db.update("UPDATE payment_order SET topup_period_ref=?,topup_ends_at=? WHERE id=? AND creator_id=? AND topup_period_ref IS NULL",
                quote.reference(), Timestamp.from(quote.endsAt()), id, owner) != 1)
            throw new IllegalStateException("Member pack order reservation missing");
    }

    static boolean isPack(Map<String,Object> row) {
        return PaymentCatalog.isMemberPack((String)row.get("package_id"));
    }

    static Instant end(Map<String,Object> row) {
        if (!(row.get("topup_ends_at") instanceof Timestamp end) || row.get("topup_period_ref") == null)
            throw new IllegalStateException("Member pack period snapshot missing");
        return end.toInstant();
    }

    static long checkoutDeadline(Map<String,Object> row) {
        long created = ((Timestamp)row.get("created_at")).toInstant().getEpochSecond();
        return Math.min(end(row).getEpochSecond(), created + Duration.ofHours(23).toSeconds());
    }

    boolean payable(Map<String,Object> row) {
        if (!isPack(row)) return true;
        Quote current = quote((String)row.get("creator_id"), Duration.ZERO);
        return current != null && current.reference().equals(row.get("topup_period_ref")) && current.endsAt().equals(end(row));
    }

    /** The provider has confirmed receipt. Native refunds and disputes target the same payment batch. */
    void credit(Map<String,Object> row) {
        String owner = (String)row.get("creator_id");
        String id = (String)row.get("id");
        long credits = ((Number)row.get("credits")).longValue();
        if (!isPack(row)) {
            if (row.get("topup_period_ref") != null) throw new IllegalStateException("Member pack SKU missing");
            ledger.credit(owner, credits, "payment:" + id);
            return;
        }
        if (!(ledger instanceof JdbcFencedCreditsLedger fenced)) throw new IllegalStateException("Member packs require the period ledger");
        end(row);
        fenced.membershipPeriods().creditPaidPack(owner, (String)row.get("topup_period_ref"), id, credits);
        // A first receipt verified after expiry is visible to support for a refund review.
        // A duplicate notification for an already delivered order must never open that review.
        db.update("""
            UPDATE payment_order SET failure_code=? WHERE id=? AND creator_id=? AND status<>'PAID'
              AND topup_ends_at<=CURRENT_TIMESTAMP(6)
            """, LATE_RECEIPT, id, owner);
    }

    void describe(Map<String,Object> view, Map<String,Object> row) {
        if (!isPack(row)) return;
        if("PAID".equals(row.get("status")) && MembershipChannelReservations.installed(db,"p0_credit_refund")
                && MembershipChannelReservations.installed(db,"p0_credit_refund_return")) {
            String id=(String)row.get("id"),owner=(String)row.get("creator_id");
            long net=db.queryForObject("""
                SELECT (SELECT COALESCE(SUM(amount_minor),0) FROM p0_credit_refund WHERE order_id=? AND owner_id=?)
                     - (SELECT COALESCE(SUM(amount_minor),0) FROM p0_credit_refund_return WHERE order_id=? AND owner_id=?)
                """,Long.class,id,owner,id,owner);
            long paid=((java.math.BigDecimal)row.get("amount")).movePointRight(2).longValueExact();
            var batches=db.queryForList("SELECT status,held FROM p0_credit_batch WHERE reference=? AND owner_id=?","payment:"+id,owner);
            boolean review=net<0 || net>paid || batches.stream().anyMatch(b->Set.of("REVIEW","UNFUNDED").contains(b.get("status")) || ((Number)b.get("held")).longValue()>0);
            view.put("refundMinor",Math.max(0,net));
            view.put("financialState",net==paid?"REFUNDED":review?"REVIEW":net>0?"PARTIAL_REFUND":"PAID");
        }
        Instant expires = end(row);
        var custom = com.qingfeng.music.credits.CustomMemberPack.fromSku((String)row.get("package_id"));
        if (custom.isPresent()) {
            long credits = "PAID".equals(row.get("status"))
                ? db.queryForObject("SELECT receipt_credits FROM membership_pack_payment WHERE order_id=?",Long.class,row.get("id"))
                : custom.get().quotedCredits();
            view.put("credits",credits);
            view.put("creditsExact",Long.toString(credits));
            view.put("amountExact",custom.get().amount().toPlainString());
        }
        view.put("topupEndsAt", expires.toString());
        // Older PayPal recovery could clear the marker. The original credit batch retains its booking time.
        boolean late = LATE_RECEIPT.equals(row.get("failure_code"))
            || ("PAID".equals(row.get("status")) && row.get("pack_credited_at") instanceof Timestamp booked
                && row.get("topup_period_ref").equals(row.get("credited_period")) && !booked.toInstant().isBefore(expires));
        view.put("lateTopupReceipt",late);
        if (late) {
            // Both tables contain verified provider facts; a reversed refund reopens the review.
            String id=(String)row.get("id"), owner=(String)row.get("creator_id");
            long net = db.queryForObject("""
                SELECT (SELECT COALESCE(SUM(amount_minor),0) FROM p0_credit_refund WHERE order_id=? AND owner_id=?)
                     - (SELECT COALESCE(SUM(amount_minor),0) FROM p0_credit_refund_return WHERE order_id=? AND owner_id=?)
                """, Long.class, id, owner, id, owner);
            long paid=((java.math.BigDecimal)row.get("amount")).movePointRight(2).longValueExact();
            view.put("topupRefundStatus", net == paid ? "REFUNDED" : net > 0 ? "PARTIAL" : "REVIEW");
        }
    }
}
