package com.qingfeng.music.infrastructure.persistence.credits;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.JdbcTemplate;

/** Internal entry points for verified payments. All mutations run under the ledger's owner lock. */
public final class MembershipCreditPeriods {
    public enum Supplement { TOPUP, UPGRADE }
    private static final int MONTHS_PER_YEAR = 12;
    public static final int MONTHS_PER_QUARTER = 3;

    /** priceMinor is the verified payment total, including any tax; the checkout retains the base plan price. */
    public record Period(String invoice, String subscription, String plan, Instant start, Instant end,
                         long credits, long priceMinor, String currency) {
        public static final String ANNUAL_SUFFIX = "-annual";
        public static final String QUARTERLY_SUFFIX = "-quarterly";

        public Period {
            checkKey(invoice, 120);
            checkKey(subscription, 120);
            checkKey(plan, 40);
            if (currency == null || !currency.matches("[A-Z]{3}") || priceMinor <= 0 || credits <= 0
                    || !start.isBefore(end) || start.getNano() % 1000 != 0 || end.getNano() % 1000 != 0)
                throw new IllegalArgumentException("Invalid paid membership period");
        }

        public boolean annual() { return plan.endsWith(ANNUAL_SUFFIX); }
        public boolean quarterly() { return plan.endsWith(QUARTERLY_SUFFIX); }

        public String basePlan() {
            if (annual()) return plan.substring(0, plan.length() - ANNUAL_SUFFIX.length());
            if (quarterly()) return plan.substring(0, plan.length() - QUARTERLY_SUFFIX.length());
            return plan;
        }
    }

    private static final RowMapper<Period> PERIOD = (rs, n) -> new Period(rs.getString("invoice_ref"),
        rs.getString("subscription_ref"), rs.getString("plan_code"), rs.getTimestamp("starts_at").toInstant(),
        rs.getTimestamp("ends_at").toInstant(), rs.getLong("monthly_credits"), rs.getLong("price_minor"),
        rs.getString("currency"));
    private final JdbcFencedCreditsLedger ledger;
    private final JdbcTemplate db;
    private final String readLock;
    private final MembershipPaymentFunding funding;

    MembershipCreditPeriods(JdbcFencedCreditsLedger ledger, JdbcTemplate db, boolean mysql) {
        this.ledger = ledger;
        this.db = db;
        this.funding = new MembershipPaymentFunding(db);
        // The creator row already serializes writes. MySQL only requires SELECT for a shared current read.
        this.readLock = mysql ? " FOR SHARE" : " FOR UPDATE";
    }

    private static void checkKey(String key, int max) {
        if (key == null || key.isBlank() || key.length() > max) throw new IllegalArgumentException("Invalid membership key");
    }

    public Optional<Period> active(String owner) {
        return db.query("""
            SELECT p.* FROM membership_period p WHERE p.owner_id=?
            AND p.starts_at<=CURRENT_TIMESTAMP(6) AND CURRENT_TIMESTAMP(6)<p.ends_at
            """ + funding.eligiblePeriodFilter(), PERIOD, owner).stream().findFirst();
    }

    public MembershipPaymentFunding funding() { return funding; }

    public boolean annualInstalled() { return ledger.creditWindowsInstalled; }

    /** Fully refunded periods retain their receipts and expiry but no longer reserve a new purchase. */
    public Optional<Instant> nextNonOverlappingStart(String owner) {
        return db.query("""
            SELECT p.ends_at FROM membership_period p WHERE p.owner_id=? AND p.ends_at>CURRENT_TIMESTAMP(6)
            """ + funding.calendarPeriodFilter(readLock) + " ORDER BY p.ends_at DESC LIMIT 1" + readLock,
            (row,n)->row.getTimestamp("ends_at").toInstant(),owner).stream().findFirst();
    }

    public boolean customPacksInstalled() { return ledger.packCarry.installed(); }
    public int packRemainder(String owner, String invoice, boolean lock) { return ledger.packCarry.remainder(owner,invoice,lock); }

    public void open(String owner, Period period) {
        ledger.write(owner, () -> {
            List<Period> existing = db.query("""
                SELECT * FROM membership_period WHERE invoice_ref=? AND owner_id=?
                """ + readLock, PERIOD, period.invoice(), owner);
            if (!existing.isEmpty()) {
                if (!existing.get(0).equals(period)) throw new IllegalStateException("Conflicting membership invoice");
                return;
            }
            db.update("""
                INSERT INTO membership_subscription(subscription_ref,owner_id) VALUES(?,?)
                ON DUPLICATE KEY UPDATE subscription_ref=membership_subscription.subscription_ref
                """, period.subscription(), owner);
            var start = Timestamp.from(period.start());
            var end = Timestamp.from(period.end());
            if (!db.queryForList("""
                SELECT p.invoice_ref FROM membership_period p WHERE p.owner_id=? AND p.starts_at<? AND p.ends_at>?
                """ + funding.calendarPeriodFilter(readLock) + readLock, owner, end, start).isEmpty()) throw new IllegalStateException("Overlapping membership period");
            db.update("""
                INSERT INTO membership_period(invoice_ref,owner_id,subscription_ref,plan_code,starts_at,ends_at,
                                              monthly_credits,price_minor,currency)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, period.invoice(), owner, period.subscription(), period.plan(), start, end, period.credits(),
                period.priceMinor(), period.currency());
            if (period.annual()) grantMonthlyWindows(owner, period, MONTHS_PER_YEAR);
            else if (period.quarterly()) grantMonthlyWindows(owner, period, MONTHS_PER_QUARTER);
            else grant(owner, period.invoice(), "MONTHLY", period.invoice(), period.credits());
        });
    }

    private void grantMonthlyWindows(String owner, Period period, int months) {
        var anchor = period.start().atOffset(ZoneOffset.UTC);
        if (!annualInstalled() || !anchor.plusMonths(months - 1).toInstant().isBefore(period.end()))
            throw new IllegalStateException("Membership credit windows are unavailable or invalid");
        for (int month = 0; month < months; month++) {
            Instant from = anchor.plusMonths(month).toInstant();
            Instant until = month + 1 == months ? period.end() : anchor.plusMonths(month + 1).toInstant();
            String reference = "member:invoice:" + period.invoice() + ":" + month;
            ledger.insertPeriodCredit(owner, period.invoice(), "MONTHLY", period.invoice(), period.credits(), reference, from, until);
        }
    }

    public void supplement(String owner, String invoice, Supplement kind, String order, long amount) {
        checkKey(order, 120);
        Objects.requireNonNull(kind);
        if (amount <= 0) throw new IllegalArgumentException("Invalid membership credits");
        ledger.write(owner, () -> {
            String reference = "member:order:" + order;
            var existing = db.queryForList("""
                SELECT owner_id, membership_period_ref, source_type, original FROM p0_credit_batch WHERE reference=? FOR UPDATE
                """, reference);
            if (!existing.isEmpty()) {
                var row = existing.get(0);
                if (!owner.equals(row.get("owner_id")) || !invoice.equals(row.get("membership_period_ref"))
                        || !kind.name().equals(row.get("source_type")) || amount != ((Number) row.get("original")).longValue())
                    throw new IllegalStateException("Conflicting membership order");
                return;
            }
            if (db.queryForList("""
                SELECT p.invoice_ref FROM membership_period p WHERE p.invoice_ref=? AND p.owner_id=?
                AND p.starts_at<=CURRENT_TIMESTAMP(6) AND CURRENT_TIMESTAMP(6)<p.ends_at
                """ + funding.eligiblePeriodFilter() + readLock, invoice, owner).isEmpty())
                throw new IllegalStateException("Membership period is not active");
            grant(owner, invoice, kind.name(), order, amount);
        });
    }

    public void setStripePaymentUnfunded(String owner, String invoice, boolean unfunded) {
        ledger.write(owner, () -> {
            if (!unfunded && !db.queryForList("""
                SELECT p.invoice_ref FROM membership_period p JOIN membership_period original
                  ON p.owner_id=original.owner_id AND p.starts_at<original.ends_at AND p.ends_at>original.starts_at
                WHERE original.owner_id=? AND original.invoice_ref=? AND p.invoice_ref<>?
                """ + funding.calendarPeriodFilter(readLock) + readLock, owner, invoice, invoice).isEmpty())
                throw new IllegalStateException("Restored membership funds overlap a replacement period; financial review required");
            String batchMatch = " WHERE owner_id=? AND membership_period_ref=? AND source_type='MONTHLY'";
            var states = db.queryForList("SELECT status FROM p0_credit_batch" + batchMatch + " FOR UPDATE",
                    String.class, owner, invoice);
            String plan = db.queryForObject("SELECT plan_code FROM membership_period WHERE owner_id=? AND invoice_ref=?",
                String.class, owner, invoice);
            int expected = plan.endsWith(Period.ANNUAL_SUFFIX) ? MONTHS_PER_YEAR :
                plan.endsWith(Period.QUARTERLY_SUFFIX) ? MONTHS_PER_QUARTER : 1;
            String funded = expected > 1 ? "TIMED" : "ACTIVE";
            if (states.size() != expected
                    || states.stream().anyMatch(state -> !funded.equals(state) && !"UNFUNDED".equals(state)))
                throw new IllegalStateException("Unexpected monthly credit batch state");
            String next = unfunded ? "UNFUNDED" : funded;
            db.update("UPDATE p0_credit_batch SET status=?" + batchMatch + " AND status<>?", next, owner, invoice, next);
        });
    }

    public void setUpgradeUnfunded(String owner, String order, boolean unfunded) {
        checkKey(order, 120);
        ledger.write(owner, () -> db.update("""
            UPDATE p0_credit_batch SET status=? WHERE owner_id=? AND reference=? AND source_type='UPGRADE'
            AND status IN ('ACTIVE','UNFUNDED')
            """, unfunded ? "UNFUNDED" : "ACTIVE", owner, "member:order:" + order));
    }

    public void creditPaidPack(String owner, String invoice, String order, long amount) {
        checkKey(order, 36);
        checkKey(invoice, 120);
        if (amount <= 0) throw new IllegalArgumentException("Invalid member pack credits");
        String reference = "payment:" + order;
        ledger.write(owner, () -> {
            var orders = db.queryForList("""
                SELECT * FROM payment_order WHERE id=? AND creator_id=? AND topup_period_ref=? AND credits=?
                FOR UPDATE
                """, order, owner, invoice, amount);
            if (orders.size() != 1)
                throw new IllegalStateException("Member pack payment snapshot mismatch");
            var snapshot = orders.get(0);
            var custom = com.qingfeng.music.credits.CustomMemberPack.fromSku((String)snapshot.get("package_id"));
            long base = amount;
            if (custom.isPresent()) {
                var p = custom.get();
                boolean usd="USD".equals(snapshot.get("currency")) && p.amount().compareTo((java.math.BigDecimal)snapshot.get("amount"))==0;
                boolean converted=false;
                if("CNY".equals(snapshot.get("currency"))) {
                    var quotes=db.queryForList("SELECT usd_minor,cny_minor FROM wechat_payment_quote WHERE order_id=? AND owner_id=? AND kind='TOPUP' AND period_ref=?",order,owner,invoice);
                    converted=quotes.size()==1 && ((Number)quotes.get(0).get("usd_minor")).longValue()==p.cents()
                        && ((Number)quotes.get(0).get("cny_minor")).longValue()==((java.math.BigDecimal)snapshot.get("amount")).movePointRight(2).longValueExact();
                }
                if (p.quotedCredits() != amount || !(usd||converted))
                    throw new IllegalStateException("Custom member pack price mismatch");
                base = p.cents() / com.qingfeng.music.credits.CustomMemberPack.CENTS_PER_CREDIT;
            }
            var existing = db.queryForList("SELECT owner_id,membership_period_ref,source_type,original FROM p0_credit_batch WHERE reference=? FOR UPDATE", reference);
            if (existing.isEmpty()) {
                ledger.insertPeriodCredit(owner, invoice, "TOPUP", order, base, reference);
                if (custom.isPresent()) ledger.packCarry.register(owner,invoice,order,custom.get().cents());
                return;
            }
            var row = existing.get(0);
            if (!owner.equals(row.get("owner_id")) || !invoice.equals(row.get("membership_period_ref"))
                || !"TOPUP".equals(row.get("source_type")) || base != ((Number)row.get("original")).longValue())
                throw new IllegalStateException("Conflicting paid member pack");
        });
    }

    private void grant(String owner, String invoice, String kind, String source, long amount) {
        String reference = ("MONTHLY".equals(kind) ? "member:invoice:" : "member:order:") + source;
        ledger.insertPeriodCredit(owner, invoice, kind, source, amount, reference);
    }
}
