package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.credits.MembershipPaymentFunding;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@Profile({"mysql","test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled", havingValue="true")
@RequestMapping("/api/admin/membership-payment-reviews")
class MembershipFinanceController {
    private static final int PAGE_SIZE = 20;
    private final OpsStaff staff;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MembershipPaymentFunding funding;
    private final ObjectMapper json = new ObjectMapper();
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.qingfeng.music.server.payment.MembershipRecoveryService recovery;

    MembershipFinanceController(OpsStaff staff, JdbcTemplate db, TransactionTemplate tx) {
        this.staff = staff;
        this.db = db;
        this.tx = tx;
        this.funding = new MembershipPaymentFunding(db);
    }

    record Case(String invoice, String owner, String intent, String charge, String environment, long amountMinor,
                long refundMinor, long refundReviewMinor, String currency, String disputeStatus, boolean unfunded,
                boolean needsReview, long revision,
                Instant checkedAt, List<Dispute> disputes, Review latestReview) {}
    record Dispute(String id, String status, long amountMinor) {}
    record Review(long revision, String employee, String note, Instant reviewedAt) {}
    record Page(List<Case> items, boolean hasMore) {}
    record RecordReview(@NotNull @Min(0) Long revision, @NotBlank @Size(min=10,max=500) String note) {}

    record RecoveryRequest(@NotBlank String kind,@NotBlank @Size(max=128) String id,@Min(0) long revision,
                           String eventType,String fingerprint,@Size(max=128) String remoteId,
                           @NotBlank @Size(min=10,max=1000) String note) {}
    @GetMapping("/recovery")
    Object recovery(Authentication auth,@RequestParam(defaultValue="INBOX") String kind,
                    @RequestParam(defaultValue="0") @Min(0) @Max(1000) int page) {
        requireFinance(auth);
        if(recovery==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return recovery.list(kind,page);
    }
    @PutMapping("/recovery") @ResponseStatus(HttpStatus.NO_CONTENT)
    void recover(Authentication auth,@Valid @RequestBody RecoveryRequest body) {
        var actor=requireFinance(auth);
        if(recovery==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        recovery.recover(body.kind(),body.id(),body.revision(),body.eventType(),body.fingerprint(),body.remoteId(),actor.id(),body.note());
    }

    @GetMapping
    Page list(Authentication auth, @RequestParam(defaultValue="0") @Min(0) @Max(1000) int page,
              @RequestParam(defaultValue="false") boolean reviewed) {
        requireFinance(auth);
        var rows = db.query("""
            SELECT f.invoice_ref,f.owner_id,f.payment_intent_id,f.charge_id,f.environment,p.price_minor,
                   f.refund_minor,f.refund_review_minor,p.currency,f.dispute_status,f.unfunded,f.review_required,
                   f.revision,f.checked_at,f.financial_evidence,r.financial_revision,
                   r.employee_id,r.note,r.reviewed_at
            FROM stripe_membership_payment f
            JOIN membership_period p ON p.invoice_ref=f.invoice_ref AND p.owner_id=f.owner_id
            LEFT JOIN stripe_membership_payment_review r ON r.invoice_ref=f.invoice_ref AND r.financial_revision=(
                SELECT MAX(prior.financial_revision) FROM stripe_membership_payment_review prior WHERE prior.invoice_ref=f.invoice_ref)
            WHERE
            """ + (reviewed ? "r.invoice_ref IS NOT NULL " : """
                f.review_required=TRUE AND (r.invoice_ref IS NULL OR r.financial_revision<>f.revision)
                """) + """
            ORDER BY f.checked_at DESC,f.invoice_ref ASC LIMIT ? OFFSET ?
            """, (row, n) -> {
            long revision = row.getLong("revision");
            var at = row.getTimestamp("reviewed_at");
            long reviewedRevision = row.getLong("financial_revision");
            Review review = at == null || !reviewed && reviewedRevision != revision ? null : new Review(reviewedRevision, row.getString("employee_id"),
                    row.getString("note"), at.toInstant());
            var disputes = new ArrayList<Dispute>();
            for (var fact : json.readTree(row.getString("financial_evidence")).path("disputes").properties()) {
                String[] evidence = fact.getValue().asString().split(":",3);
                disputes.add(new Dispute(fact.getKey(),evidence[0],Long.parseLong(evidence[1])));
            }
            return new Case(row.getString("invoice_ref"),row.getString("owner_id"),row.getString("payment_intent_id"),
                    row.getString("charge_id"),row.getString("environment"),row.getLong("price_minor"),
                    row.getLong("refund_minor"),row.getLong("refund_review_minor"),row.getString("currency"),row.getString("dispute_status"),
                    row.getBoolean("unfunded"),row.getBoolean("review_required"),revision,row.getTimestamp("checked_at").toInstant(),
                    List.copyOf(disputes),review);
        }, PAGE_SIZE+1, page*PAGE_SIZE);
        return new Page(rows.stream().limit(PAGE_SIZE).toList(), rows.size()>PAGE_SIZE);
    }

    @GetMapping("/{invoice}/history")
    List<Review> history(Authentication auth, @PathVariable @Size(max=120) String invoice) {
        requireFinance(auth);
        return db.query("""
            SELECT financial_revision,employee_id,note,reviewed_at FROM stripe_membership_payment_review
            WHERE invoice_ref=? ORDER BY financial_revision DESC LIMIT 50
            """, (row, n) -> new Review(row.getLong(1),row.getString(2),row.getString(3),row.getTimestamp(4).toInstant()),invoice);
    }

    @PutMapping("/{invoice}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void review(Authentication auth, @PathVariable @Size(max=120) String invoice, @Valid @RequestBody RecordReview body) {
        var employee = requireFinance(auth);
        String note = body.note().strip();
        if (note.length() < 10) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请填写至少 10 字的实际核对记录。");
        boolean mysql = Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>)
                connection -> "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        var owners = db.queryForList("SELECT owner_id FROM stripe_membership_payment WHERE invoice_ref=?",String.class,invoice);
        if (owners.size()!=1) throw changed();
        String owner = owners.get(0);
        try {
            tx.executeWithoutResult(status -> {
                // Match the settlement order: cache the immutable owner identity, lock the owner, then read current funds.
                if (db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner).size()!=1) throw changed();
                var revisions = db.queryForList("""
                    SELECT revision FROM stripe_membership_payment WHERE invoice_ref=? AND owner_id=? AND review_required=TRUE
                    """ + (mysql ? " FOR SHARE" : " FOR UPDATE"),Long.class,invoice,owner);
                if (revisions.size()!=1 || !body.revision().equals(revisions.get(0))) throw changed();
                var previous = db.queryForList("""
                    SELECT employee_id,note FROM stripe_membership_payment_review WHERE invoice_ref=? AND financial_revision=?
                    """,invoice,body.revision());
                if (!previous.isEmpty()) {
                    if (employee.id().equals(previous.get(0).get("employee_id")) && note.equals(previous.get(0).get("note"))) return;
                    throw alreadyReviewed();
                }
                db.update("""
                    INSERT INTO stripe_membership_payment_review(invoice_ref,financial_revision,employee_id,note) VALUES(?,?,?,?)
                    """,invoice,body.revision(),employee.id(),note);
            });
        } catch (DuplicateKeyException duplicate) {
            throw alreadyReviewed();
        }
    }

    private OpsStaff.Profile requireFinance(Authentication auth) {
        var employee = staff.require(auth);
        if (!employee.canViewPayments() || !(employee.rbacManaged() ? employee.canReviewRefunds() : legacyReviewer(employee.id())))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!funding.installed()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return employee;
    }

    private boolean legacyReviewer(String employee) {
        try {
            return !db.queryForList("SELECT staff_id FROM distribution_refund_staff WHERE staff_id=?", employee).isEmpty();
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    private static ResponseStatusException alreadyReviewed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"这次资金变化已有复核记录。");
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"账单资金状态已更新，请刷新后重新核对。");
    }
}
