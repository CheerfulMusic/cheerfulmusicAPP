package com.qingfeng.music.server.web.app;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Read model over the order and membership ledgers. Each provider lifecycle contributes one row. */
final class AnalyticsRechargeQueries {
    private static final String STRIPE = "'STRIPE_MEMBERSHIP'";
    private static final String PAYPAL = "'PAYPAL_MEMBERSHIP'";
    private final boolean mysql;
    private final Set<String> tables;

    private AnalyticsRechargeQueries(boolean mysql, Set<String> tables) {
        this.mysql = mysql;
        this.tables = tables;
    }

    static String source(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) connection -> {
            var meta = connection.getMetaData();
            boolean mysql = Set.of("MySQL", "MariaDB").contains(meta.getDatabaseProductName());
            var tables = new HashSet<String>();
            try (var rows = meta.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE", "BASE TABLE"})) {
                while (rows.next()) tables.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
            }
            return new AnalyticsRechargeQueries(mysql, tables).source();
        });
    }

    private String source() {
        var ledgers = new ArrayList<String>();
        ledgers.add("""
                SELECT id,creator_id,package_id,amount,currency,credits,status,created_at,'ORDER' source
                  FROM payment_order
                """);
        if (has("membership_period")) ledgers.add(periods());
        if (has("stripe_membership_invoice")) ledgers.add(stripeInvoices());
        if (has("stripe_membership_checkout")) ledgers.add(checkouts(false));
        if (has("paypal_membership_checkout")) ledgers.add(checkouts(true));
        if (has("paypal_membership_checkout") && has("paypal_checkout_refund")) ledgers.add(paypalCancellationRefunds());
        if (has("stripe_membership_upgrade")) ledgers.add(upgrades());
        if (mysql) ledgers.replaceAll(this::normalize);
        return "(" + String.join(" UNION ALL ", ledgers) + ") ";
    }

    private String periods() {
        boolean stripe = has("stripe_membership_payment");
        boolean paypal = has("paypal_membership_payment");
        String state = """
                CASE
                """ + (stripe ? """
                    WHEN s.unfunded=TRUE THEN 'REFUNDED'
                    WHEN s.review_required=TRUE THEN 'REVIEW'
                    WHEN s.refund_minor>0 THEN 'PARTIAL_REFUND'
                """ : "") + (paypal ? " WHEN pp.unfunded=TRUE THEN 'REFUNDED' " : "") + " ELSE 'PAID' END";
        String timestamp = paypal ? "COALESCE(pp.paid_at,p.starts_at)" : "p.starts_at";
        return "SELECT p.invoice_ref id,p.owner_id creator_id,p.plan_code package_id,"
                + "p.price_minor/100.00 amount,p.currency,p.monthly_credits credits," + state + " status,"
                + timestamp + " created_at, CASE WHEN p.invoice_ref LIKE 'paypal:%' THEN " + PAYPAL
                + " ELSE " + STRIPE + " END source FROM membership_period p "
                + (stripe ? "LEFT JOIN stripe_membership_payment s ON " + eq("s.invoice_ref", "p.invoice_ref")
                        + " AND " + eq("s.owner_id", "p.owner_id") + " " : "")
                + (paypal ? "LEFT JOIN paypal_membership_payment pp ON " + eq("pp.invoice_ref", "p.invoice_ref")
                        + " AND " + eq("pp.owner_id", "p.owner_id") + " " : "")
                // WeChat membership periods already have their original payment_order rows.
                + "WHERE (p.invoice_ref LIKE 'acct%:live:in_%' OR p.invoice_ref LIKE 'paypal:%:live:%')";
    }

    private String stripeInvoices() {
        String ref = "CONCAT(f.merchant,':',f.environment,':',f.invoice_id)";
        return "SELECT " + ref + " id,f.owner_id creator_id,f.plan_code package_id,f.amount_minor/100.00 amount,"
                + "f.currency,f.monthly_credits credits,CASE WHEN f.state='VOID' THEN 'CLOSED' "
                + "WHEN f.state='PAID' THEN 'PROCESSING' ELSE f.state END status,f.provider_created_at created_at,"
                + STRIPE + " source FROM stripe_membership_invoice f WHERE f.environment='live'"
                + (has("membership_period") ? " AND NOT EXISTS(SELECT 1 FROM membership_period p WHERE "
                        + eq("p.invoice_ref", ref) + " AND " + eq("p.owner_id", "f.owner_id") + ")" : "")
                + (has("stripe_membership_upgrade") ? " AND NOT EXISTS(SELECT 1 FROM stripe_membership_upgrade u WHERE "
                        + eq("u.invoice_id", "f.invoice_id") + " AND " + eq("u.owner_id", "f.owner_id")
                        + " AND " + eq("u.merchant", "f.merchant") + " AND " + eq("u.environment", "f.environment") + ")" : "");
    }

    private String checkouts(boolean paypal) {
        String channel = paypal ? "paypal" : "stripe";
        String ref = "CONCAT(" + (paypal ? "'paypal:'," : "") + "c.merchant,':',c.environment,':',c.subscription_id)";
        String state = paypal ? "c.state" : "UPPER(c.status)";
        if (paypal && has("paypal_checkout_lifecycle"))
            state = "CASE WHEN EXISTS(SELECT 1 FROM paypal_checkout_lifecycle l WHERE "
                    + eq("l.attempt_id", "c.id") + " AND " + eq("l.owner_id", "c.owner_id")
                    + " AND " + eq("l.merchant", "c.merchant") + " AND " + eq("l.environment", "c.environment")
                    + " AND l.phase='CANCELLED') THEN 'CANCELLED' ELSE c.state END";
        return "SELECT c.id,c.owner_id creator_id,c.plan_code package_id,c.price_minor/100.00 amount,"
                + "'USD' currency,c.monthly_credits credits,CASE WHEN " + state
                + " IN ('PAID','COMPLETED','COMPLETE','ACTIVE','ACTIVATED') THEN 'PROCESSING' ELSE "
                + state + " END status,c.created_at," + (paypal ? PAYPAL : STRIPE) + " source FROM "
                + channel + "_membership_checkout c WHERE c.environment='live'"
                + (has("membership_period") ? " AND NOT EXISTS(SELECT 1 FROM membership_period p WHERE "
                        + eq("p.subscription_ref", ref) + " AND " + eq("p.owner_id", "c.owner_id") + ")" : "")
                + (paypal && has("paypal_checkout_refund") ? " AND NOT EXISTS(SELECT 1 FROM paypal_checkout_refund r WHERE "
                        + samePaypalCheckout() + ")" : "")
                + (!paypal && has("stripe_membership_invoice") ? " AND NOT EXISTS(SELECT 1 FROM stripe_membership_invoice f WHERE "
                        + eq("f.subscription_id", "c.subscription_id") + " AND " + eq("f.owner_id", "c.owner_id")
                        + " AND " + eq("f.merchant", "c.merchant") + " AND " + eq("f.environment", "c.environment") + ")" : "");
    }

    private String paypalCancellationRefunds() {
        return """
                SELECT CONCAT('paypal:',r.merchant,':',r.environment,':',r.transaction_id) id,
                  r.owner_id creator_id,c.plan_code package_id,r.amount_minor/100.00 amount,'USD' currency,0 credits,
                  CASE r.state WHEN 'REFUNDED' THEN 'REFUNDED' WHEN 'REVIEW' THEN 'REVIEW' ELSE 'REFUND_PENDING' END status,
                  r.paid_at created_at,'PAYPAL_MEMBERSHIP' source
                  FROM paypal_checkout_refund r JOIN paypal_membership_checkout c ON
                """ + samePaypalCheckout() + " WHERE r.environment='live'"
                + (has("paypal_membership_payment") ? " AND NOT EXISTS(SELECT 1 FROM paypal_membership_payment p WHERE "
                        + eq("p.transaction_id", "r.transaction_id") + " AND " + eq("p.owner_id", "r.owner_id")
                        + " AND " + eq("p.environment", "r.environment") + " AND " + eq("p.merchant", "r.merchant") + ")" : "");
    }

    private String samePaypalCheckout() {
        return eq("r.attempt_id", "c.id") + " AND " + eq("r.owner_id", "c.owner_id")
                + " AND " + eq("r.merchant", "c.merchant") + " AND " + eq("r.environment", "c.environment");
    }

    private String upgrades() {
        // Receipt adjustment columns were installed with the Stripe invoice ledger (V80).
        boolean reconciliation = has("stripe_membership_invoice");
        String amount = reconciliation ? "COALESCE(total_minor,to_minor-from_minor)" : "to_minor-from_minor";
        String state = reconciliation ? "CASE WHEN unfunded=TRUE THEN 'REFUNDED' WHEN review_required=TRUE THEN 'REVIEW' ELSE state END" : "state";
        return "SELECT id,owner_id creator_id,to_plan package_id,(" + amount + ")/100.00 amount,'USD' currency,"
                + "to_credits-from_credits credits," + state + " status,created_at," + STRIPE
                + " source FROM stripe_membership_upgrade WHERE environment='live'";
    }

    private boolean has(String table) {
        return tables.contains(table);
    }

    private String eq(String left, String right) {
        return mysql ? collate(left) + "=" + collate(right) : left + "=" + right;
    }

    private String normalize(String query) {
        return "SELECT " + collate("src.id") + " id," + collate("src.creator_id") + " creator_id,"
                + collate("src.package_id") + " package_id,src.amount," + collate("src.currency")
                + " currency,src.credits," + collate("src.status") + " status,src.created_at,"
                + collate("src.source") + " source FROM (" + query + ") src";
    }

    private static String collate(String expression) {
        return "(CONVERT(" + expression + " USING utf8mb4) COLLATE utf8mb4_unicode_ci)";
    }
}
