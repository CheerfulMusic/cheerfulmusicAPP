package com.qingfeng.music.infrastructure.persistence.credits;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/** Eligibility for the existing period reads, including databases upgraded from before financial tracking. */
public final class MembershipPaymentFunding {
    private static final String FULL_STRIPE_REFUND = """
        SELECT 1 FROM stripe_membership_payment f
            WHERE f.invoice_ref=p.invoice_ref AND f.owner_id=p.owner_id
              AND f.unfunded=TRUE AND f.refund_minor=p.price_minor
              AND f.refund_review_minor=0 AND f.review_required=FALSE AND f.dispute_status='none'
        """;
    // WeChat keeps review_required after a verified refund. Only the confirmed native amount releases its month.
    private static final String FULL_WECHAT_REFUND = """
        SELECT 1 FROM wechat_payment_quote f JOIN payment_order o ON o.id=f.order_id
            WHERE f.period_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.kind='MONTH'
              AND f.unfunded=TRUE AND f.cny_minor>0 AND f.refund_minor=f.cny_minor
              AND p.currency='CNY' AND p.price_minor=f.cny_minor
              AND o.creator_id=p.owner_id AND o.status='PAID' AND o.currency='CNY'
              AND o.amount*100=f.cny_minor
        """;
    private static final String FULL_USD_PASS_REFUND = """
        SELECT 1 FROM wechat_payment_quote f JOIN payment_order o ON o.id=f.order_id
            WHERE f.period_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.kind='MONTH'
              AND f.pass_method IS NOT NULL AND f.unfunded=TRUE AND f.usd_minor>0 AND f.refund_minor=f.usd_minor
              AND p.currency='USD' AND p.price_minor=f.usd_minor
              AND o.creator_id=p.owner_id AND o.status='PAID' AND o.currency='USD' AND o.amount*100=f.usd_minor
        """;
    private final JdbcTemplate db;
    private volatile boolean installed;

    public MembershipPaymentFunding(JdbcTemplate db) { this.db = db; }

    public boolean installed() {
        if (!installed) installed = hasTable("stripe_membership_payment");
        return installed;
    }

    private boolean hasTable(String name) {
        return Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) connection -> {
            var metadata = connection.getMetaData();
            String table = metadata.storesUpperCaseIdentifiers() ? name.toUpperCase(java.util.Locale.ROOT) : name;
            try (var rows = metadata.getTables(connection.getCatalog(), connection.getSchema(), table, new String[]{"TABLE"})) {
                while (rows.next()) if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) return true;
                return false;
            }
        }));
    }

    /** Only a fully confirmed refund releases the calendar; a dispute or pending refund does not. */
    public String calendarPeriodFilter(String readLock) {
        return (installed() ? " AND NOT EXISTS (" + FULL_STRIPE_REFUND + readLock + ")" : "")
            + (hasTable("membership_pass_refund") ? " AND NOT EXISTS (" + FULL_USD_PASS_REFUND + readLock + ")" : "")
            + (hasTable("wechat_payment_quote") ? " AND NOT EXISTS (" + FULL_WECHAT_REFUND + readLock + ")" : "");
    }

    public boolean fullyRefundedStripePeriod(String owner,String invoice) {
        return installed() && db.queryForObject("SELECT COUNT(*) FROM membership_period p WHERE p.owner_id=? AND p.invoice_ref=? AND EXISTS ("
            + FULL_STRIPE_REFUND+")",Integer.class,owner,invoice)==1;
    }

    /** The calling query aliases membership_period as p. */
    public String eligiblePeriodFilter() {
        String filter=installed() ? """
             AND NOT EXISTS (SELECT 1 FROM stripe_membership_payment f
                 WHERE f.invoice_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.unfunded=TRUE)
            """ : "";
        boolean paypal=hasTable("paypal_membership_payment");
        boolean wechat=hasTable("wechat_payment_quote");
        return filter+(paypal?" AND NOT EXISTS (SELECT 1 FROM paypal_membership_payment f WHERE f.invoice_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.unfunded=TRUE) ":"")
            +(wechat?" AND NOT EXISTS (SELECT 1 FROM wechat_payment_quote f WHERE f.period_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.kind='MONTH' AND f.unfunded=TRUE) ":"");
    }
}
