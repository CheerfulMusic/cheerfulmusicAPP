package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.server.payment.StripeMembershipFunds.Evidence;
import com.qingfeng.music.server.payment.StripeMembershipFunds.Payment;
import com.qingfeng.music.server.payment.StripeMembershipFunds.Snapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Stores transaction identity and the latest verified financial state alongside the immutable period. */
final class StripeMembershipPayments {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MembershipCreditPeriods periods;
    private final String merchant;
    private final String environment;
    private final ObjectMapper json = new ObjectMapper();

    StripeMembershipPayments(JdbcTemplate db, TransactionTemplate tx, MembershipCreditPeriods periods,
                             String merchant, String environment) {
        this.db = db;
        this.tx = tx;
        this.periods = periods;
        this.merchant = merchant;
        this.environment = environment;
    }

    record Binding(Payment payment, Evidence evidence, long refunded, long refundReview, String dispute, boolean unfunded,
                   boolean review, long revision) {
        boolean matches(Snapshot snapshot) {
            return refunded == snapshot.refundMinor() && refundReview == snapshot.refundReviewMinor() && dispute.equals(snapshot.disputeStatus())
                    && unfunded == snapshot.unfunded() && review == snapshot.reviewRequired() && evidence.equals(snapshot.evidence());
        }
    }

    Binding find(String intent) {
        return db.query("""
            SELECT f.*,p.price_minor FROM stripe_membership_payment f
            JOIN membership_period p ON p.invoice_ref=f.invoice_ref AND p.owner_id=f.owner_id
            WHERE f.merchant=? AND f.environment=? AND f.payment_intent_id=?
            """, (row, n) -> new Binding(new Payment(row.getString("invoice_ref"), row.getString("owner_id"),
                    row.getString("customer_id"), row.getString("payment_intent_id"), row.getString("charge_id"),
                    row.getLong("price_minor")), json.readValue(row.getString("financial_evidence"), Evidence.class),
                    row.getLong("refund_minor"), row.getLong("refund_review_minor"), row.getString("dispute_status"), row.getBoolean("unfunded"),
                    row.getBoolean("review_required"), row.getLong("revision")), merchant, environment, intent)
                .stream().findFirst().orElse(null);
    }

    boolean hasInvoice(String owner, String scopedInvoice) {
        return !db.queryForList("""
            SELECT invoice_ref FROM stripe_membership_payment
            WHERE merchant=? AND environment=? AND owner_id=? AND invoice_ref=?
            """, merchant, environment, owner, scopedInvoice).isEmpty();
    }

    void recordInvoice(Period period, Payment payment, Snapshot initial, boolean financialEvent) {
        tx.executeWithoutResult(status -> {
            check(period.invoice().equals(payment.invoice()) && period.priceMinor() == payment.amount());
            lockOwner(payment);
            periods.open(payment.owner(), period);
            var current = find(payment.intent());
            if (current != null) {
                check(current.payment().equals(payment));
                if (financialEvent) throw new IllegalStateException("Membership payment linked during financial read");
                return;
            }
            db.update("""
                INSERT INTO stripe_membership_payment(merchant,environment,payment_intent_id,charge_id,customer_id,invoice_ref,owner_id,
                    refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, merchant, environment, payment.intent(), payment.charge(), payment.customer(), payment.invoice(), payment.owner(),
                    initial.refundMinor(), initial.refundReviewMinor(), initial.disputeStatus(), initial.unfunded(), initial.reviewRequired(),
                    json.writeValueAsString(initial.evidence()));
            if (initial.unfunded()) periods.setStripePaymentUnfunded(payment.owner(), payment.invoice(), true);
            scheduleRefundedCancellation(payment,initial);
        });
    }

    void recordFinancial(Binding expected, Snapshot snapshot) {
        tx.executeWithoutResult(status -> {
            var p = expected.payment();
            lockOwner(p);
            var current = find(p.intent());
            check(current != null && current.payment().equals(p));
            scheduleRefundedCancellation(p,snapshot);
            if (current.matches(snapshot)) return;
            // If another reader committed a different observation while the provider GETs ran, reread the provider.
            if (current.revision() != expected.revision()) throw new IllegalStateException("Membership financial state changed during provider read");
            check(db.update("""
                UPDATE stripe_membership_payment SET refund_minor=?,refund_review_minor=?,dispute_status=?,unfunded=?,review_required=?,
                    financial_evidence=?,revision=revision+1,checked_at=CURRENT_TIMESTAMP(6)
                WHERE merchant=? AND environment=? AND payment_intent_id=? AND revision=?
                """, snapshot.refundMinor(), snapshot.refundReviewMinor(), snapshot.disputeStatus(), snapshot.unfunded(), snapshot.reviewRequired(),
                    json.writeValueAsString(snapshot.evidence()), merchant, environment, p.intent(), current.revision()) == 1);
            if (current.unfunded() != snapshot.unfunded())
                periods.setStripePaymentUnfunded(p.owner(), p.invoice(), snapshot.unfunded());
        });
    }

    private void scheduleRefundedCancellation(Payment payment,Snapshot snapshot) {
        if(snapshot.unfunded() && !snapshot.reviewRequired() && snapshot.refundReviewMinor()==0
            && snapshot.refundMinor()==payment.amount() && "none".equals(snapshot.disputeStatus()))
            db.update("""
                UPDATE stripe_membership_checkout SET next_check=LEAST(next_check,TIMESTAMPADD(MINUTE,1,CURRENT_TIMESTAMP))
                WHERE owner_id=? AND active_owner=? AND cancel_at_end=TRUE
                """,payment.owner(),payment.owner());
    }

    private void lockOwner(Payment payment) {
        check(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE", payment.owner()).size() == 1);
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalStateException("Stripe membership payment identity mismatch");
    }
}
