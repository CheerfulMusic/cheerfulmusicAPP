package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** Order-scoped funds facts. Refund receipts remain in their independent cash-refund ledger. */
final class DistributionFundsJournal {
    private final JdbcTemplate db;
    DistributionFundsJournal(JdbcTemplate db) { this.db = db; }
    record Fact(String kind, String resource, String capture, String currency, long affected, long version,
                String state, long loss, String withdrawal, String returned, String proof) {}
    record Saved(String capture, String currency, long paid, long affected, long version, String state, long loss,
                 String withdrawal, String returned, String proof) {}
    private static final String KEY = "provider=? AND merchant=? AND environment=? AND kind=? AND resource_id=?";

    boolean installed() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
            var metadata = connection.getMetaData();
            String name = metadata.storesUpperCaseIdentifiers() ? "DISTRIBUTION_PAYMENT_FINANCIAL_EVENT" : "distribution_payment_financial_event";
            try (var tables = metadata.getTables(connection.getCatalog(), connection.getSchema(), name, new String[]{"TABLE"})) {
                return tables.next();
            }
        }));
    }
    Saved saved(DistributionPayments.Order payment, String kind, String resource) {
        return saved(payment, kind, resource, false);
    }
    private Saved saved(DistributionPayments.Order payment, String kind, String resource, boolean lock) {
        if (!installed()) return null;
        return db.query("""
                SELECT capture_id,currency,paid_minor,affected_minor,version,state,loss_minor,withdrawal_id,return_id,proof_json
                FROM distribution_payment_financial_event WHERE
                """ + KEY + " AND order_id=?" + (lock ? " FOR UPDATE" : ""), (r,n) -> new Saved(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),
                r.getLong(5),r.getString(6),r.getLong(7),r.getString(8),r.getString(9),r.getString(10)),
                payment.provider(),payment.merchant(),payment.environment(),kind,resource,payment.id()).stream().findFirst().orElse(null);
    }

    /** Caller holds the original order lock and has independently re-read the financial resource. */
    void record(DistributionPayments.Order payment, Fact fact) {
        if (!installed()) throw new IllegalStateException("Distribution financial schema unavailable");
        if (!List.of("DISPUTE", "CAPTURE", "RECEIPT").contains(fact.kind()) || fact.resource()==null || fact.resource().isBlank()
                || fact.resource().length()>128 || fact.capture()==null || fact.capture().isBlank()
                || !payment.currency().equals(fact.currency()) || fact.affected()<=0 || fact.affected()>payment.amount()
                || fact.loss()<0 || fact.loss()>fact.affected() || fact.version()<=0
                || fact.loss()>0 && (fact.withdrawal()==null || fact.withdrawal().isBlank() || fact.proof()==null || fact.proof().isBlank())
                || !List.of("UNKNOWN", "UNDER_REVIEW", "LOST", "WON").contains(fact.state())
                || payment.intent()!=null && !payment.intent().equals(fact.capture()))
            throw new IllegalStateException("Distribution funds identity mismatch");
        var existing = db.queryForList("SELECT order_id FROM distribution_payment_financial_event WHERE " + KEY + " FOR UPDATE",
                payment.provider(),payment.merchant(),payment.environment(),fact.kind(),fact.resource());
        if (!existing.isEmpty() && !payment.id().equals(existing.get(0).get("order_id")))
            throw new IllegalStateException("Financial resource belongs to another release");
        Saved before = saved(payment, fact.kind(), fact.resource(), true);
        if (before!=null) {
            if (!before.capture().equals(fact.capture()) || !before.currency().equals(fact.currency())
                    || before.paid()!=payment.amount() || before.affected()!=fact.affected())
                throw new IllegalStateException("Original release financial identity changed");
            if (fact.version()<before.version()) return;
            if (before.loss()>0 && fact.loss()<before.loss()
                    && (fact.returned()==null || fact.returned().isBlank() || !Objects.equals(before.withdrawal(),fact.withdrawal())))
                throw new IllegalStateException("Verified original principal return required");
            if (before.loss()>0 && fact.loss()>0 && (before.loss()!=fact.loss()
                    || !Objects.equals(before.withdrawal(),fact.withdrawal())))
                throw new IllegalStateException("Recorded release principal loss changed");
            if (before.state().equals(fact.state()) && before.loss()==fact.loss()
                    && Objects.equals(before.proof(),fact.proof()) && Objects.equals(before.returned(),fact.returned())) {
                if (fact.version()>before.version()) db.update("UPDATE distribution_payment_financial_event SET version=?,updated_at=CURRENT_TIMESTAMP(6) WHERE " + KEY,
                    fact.version(),payment.provider(),payment.merchant(),payment.environment(),fact.kind(),fact.resource());
                return;
            }
            if (fact.version()==before.version()) throw new IllegalStateException("Financial state changed without a newer version");
            db.update("""
                    UPDATE distribution_payment_financial_event SET state=?,version=?,loss_minor=?,withdrawal_id=?,return_id=?,
                      proof_json=?,updated_at=CURRENT_TIMESTAMP(6) WHERE
                    """ + KEY, fact.state(),fact.version(),fact.loss(),fact.withdrawal(),fact.returned(),fact.proof(),
                    payment.provider(),payment.merchant(),payment.environment(),fact.kind(),fact.resource());
        } else {
            db.update("""
                    INSERT INTO distribution_payment_financial_event(provider,merchant,environment,kind,resource_id,order_id,
                      capture_id,currency,paid_minor,affected_minor,state,version,loss_minor,withdrawal_id,return_id,proof_json,updated_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                    """, payment.provider(),payment.merchant(),payment.environment(),fact.kind(),fact.resource(),payment.id(),
                    fact.capture(),fact.currency(),payment.amount(),fact.affected(),fact.state(),fact.version(),fact.loss(),
                    fact.withdrawal(),fact.returned(),fact.proof());
        }
    }

    DistributionOrder.Payment project(DistributionPayments.Order payment, DistributionOrder.Payment refunded) {
        if (!installed()) return refunded;
        var states = db.query("""
                SELECT state,loss_minor FROM distribution_payment_financial_event
                WHERE order_id=? AND provider=? AND merchant=? AND environment=?
                """, (r,n) -> new State(r.getString(1),r.getLong(2)),payment.id(),payment.provider(),payment.merchant(),payment.environment());
        if (states.stream().anyMatch(state -> state.loss()>0)) return DistributionOrder.Payment.FUNDS_LOST;
        if (states.stream().anyMatch(state -> !"WON".equals(state.state()))) return DistributionOrder.Payment.PAYMENT_REVIEW;
        return refunded;
    }
    private record State(String state,long loss) {}
}
