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
    private final JdbcTemplate db;
    private volatile boolean installed;

    public MembershipPaymentFunding(JdbcTemplate db) { this.db = db; }

    public boolean installed() {
        if (!installed) installed = Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) connection -> {
            var metadata = connection.getMetaData();
            String table = metadata.storesUpperCaseIdentifiers() ? "STRIPE_MEMBERSHIP_PAYMENT" : "stripe_membership_payment";
            try (var rows = metadata.getTables(connection.getCatalog(), connection.getSchema(), table, new String[]{"TABLE"})) {
                while (rows.next()) if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) return true;
                return false;
            }
        }));
        return installed;
    }

    /** Only a fully confirmed refund releases the calendar; a dispute or pending refund does not. */
    public String calendarPeriodFilter(String readLock) {
        return installed() ? " AND NOT EXISTS (" + FULL_STRIPE_REFUND + readLock + ")" : "";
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
        boolean paypal=Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) c->{
            String name=c.getMetaData().storesUpperCaseIdentifiers()?"PAYPAL_MEMBERSHIP_PAYMENT":"paypal_membership_payment";
            try(var rows=c.getMetaData().getTables(c.getCatalog(),null,name,new String[]{"TABLE"})){return rows.next();}
        }));
        boolean wechat=Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) c->{
            String name=c.getMetaData().storesUpperCaseIdentifiers()?"WECHAT_PAYMENT_QUOTE":"wechat_payment_quote";
            try(var rows=c.getMetaData().getTables(c.getCatalog(),null,name,new String[]{"TABLE"})){return rows.next();}
        }));
        return filter+(paypal?" AND NOT EXISTS (SELECT 1 FROM paypal_membership_payment f WHERE f.invoice_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.unfunded=TRUE) ":"")
            +(wechat?" AND NOT EXISTS (SELECT 1 FROM wechat_payment_quote f WHERE f.period_ref=p.invoice_ref AND f.owner_id=p.owner_id AND f.kind='MONTH' AND f.unfunded=TRUE) ":"");
    }
}
