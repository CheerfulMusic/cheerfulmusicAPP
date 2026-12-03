package com.qingfeng.music.server.payment;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/** A current merchant-side snapshot of the original subscription charge. */
final class StripeMembershipFunds {
    private static final Set<String> IN_PROGRESS = Set.of("needs_response", "under_review",
            "warning_needs_response", "warning_under_review");
    private static final Set<String> CLOSED = Set.of("won", "lost", "warning_closed");
    private static final Set<String> REFUND_PENDING = Set.of("pending", "requires_action");
    private static final Set<String> REFUND_FAILED = Set.of("failed", "canceled");
    private final StripeCheckoutGateway gateway;

    StripeMembershipFunds(StripeCheckoutGateway gateway) { this.gateway = gateway; }

    record Payment(String invoice, String owner, String customer, String intent, String charge, long amount) {}
    record Evidence(Map<String, Long> refunds, Map<String, Long> refundsForReview, Set<String> fullRefundBasis,
                    Map<String, String> disputes, String lostDispute,
                    StripePrincipalProof.Loss loss, Map<String, String> returns, Map<String, String> disputeReturns) {
        static Evidence empty() { return new Evidence(Map.of(), Map.of(), Set.of(), Map.of(), "", null, Map.of(), Map.of()); }
    }
    record Snapshot(long refundMinor, long refundReviewMinor, String disputeStatus, boolean unfunded, boolean reviewRequired,
                    boolean pending, Evidence evidence) {
        static Snapshot funded() { return new Snapshot(0, 0, "none", false, false, false, Evidence.empty()); }
    }
    private record Refunds(Map<String, Long> amounts, Map<String, String> returns, Map<String, Long> forReview) {
        long total() { return sum(amounts); }
        long pendingMinor() { return sum(forReview); }
        boolean pending() { return !forReview.isEmpty(); }
        private static long sum(Map<String,Long> amounts) {
            return amounts.values().stream().mapToLong(Long::longValue).reduce(0, Math::addExact);
        }
    }
    private record Disputes(String status, Map<String, String> facts, String lostId,
                            StripePrincipalProof.Loss loss, boolean review, boolean pending,
                            String returnedId, String returnedProof) {
        Disputes(String status, Map<String, String> facts, String lostId,
                 StripePrincipalProof.Loss loss, boolean review, boolean pending) {
            this(status, facts, lostId, loss, review, pending, "", "");
        }
    }

    Snapshot inspect(Payment payment, JsonNode charge, Evidence previous, String eventType, JsonNode resource) {
        verifyCharge(payment, charge);
        check(charge.path("disputed").isBoolean() && integer(charge.path("amount_refunded")) >= 0);
        boolean refundEvent = eventType.startsWith("refund.");
        boolean disputeEvent = eventType.startsWith("charge.dispute.");
        check(!refundEvent && !disputeEvent || !ref(resource).isBlank());
        boolean refundsExist = refundEvent || disputeEvent || integer(charge.path("amount_refunded")) > 0
                || !previous.refunds().isEmpty() || !previous.refundsForReview().isEmpty();
        boolean disputesExist = disputeEvent || charge.path("disputed").asBoolean() || !previous.disputes().isEmpty();
        JsonNode refundPage = refundsExist ? gateway.refundsForCharge(payment.charge()) : null;
        JsonNode disputePage = disputesExist ? gateway.disputesForCharge(payment.charge()) : null;
        var refunds = reconcileRefunds(payment, charge, refundPage, previous, refundEvent ? ref(resource) : "");
        var disputes = reconcileDisputes(payment, charge, refundPage, disputePage, previous, disputeEvent ? ref(resource) : "");
        long refunded = refunds.total();
        check(refunded <= payment.amount());
        var outstandingFullRefund = new java.util.TreeSet<>(previous.fullRefundBasis());
        outstandingFullRefund.retainAll(refunds.amounts().keySet());
        if (refunded == payment.amount()) outstandingFullRefund.addAll(refunds.amounts().keySet());
        boolean unfunded = !outstandingFullRefund.isEmpty() || disputes.loss() != null;
        boolean review = disputes.review() || refunds.pending() || refunded > 0 && refunded < payment.amount();
        var disputeReturns = new TreeMap<>(previous.disputeReturns());
        if (!disputes.returnedProof().isBlank())
            disputeReturns.put(disputes.returnedId(), disputes.returnedProof());
        var evidence = new Evidence(refunds.amounts(), refunds.forReview(), outstandingFullRefund, disputes.facts(), disputes.lostId(), disputes.loss(),
                refunds.returns(), disputeReturns);
        return new Snapshot(refunded, refunds.pendingMinor(), disputes.status(), unfunded, review,
                refunds.pending() || disputes.pending(), evidence);
    }

    void verifyCharge(Payment p, JsonNode charge) {
        check("charge".equals(str(charge, "object")) && p.charge().equals(ref(charge))
                && p.intent().equals(ref(charge.path("payment_intent"))) && p.customer().equals(ref(charge.path("customer")))
                && "succeeded".equals(str(charge, "status")) && charge.path("paid").asBoolean(false)
                && charge.path("captured").asBoolean(false) && "usd".equals(str(charge, "currency"))
                && p.amount() == integer(charge.path("amount")) && p.amount() == integer(charge.path("amount_captured")));
        verifyMode(charge);
    }

    private Refunds reconcileRefunds(Payment payment, JsonNode charge, JsonNode page, Evidence previous, String eventId) {
        var current = new TreeMap<String, Long>();
        var returns = new TreeMap<>(previous.returns());
        var seen = new java.util.HashSet<String>();
        var pending = new TreeMap<String, Long>();
        if (page != null) for (JsonNode refund : entries(page)) {
            String id = ref(refund);
            check("refund".equals(str(refund,"object")) && id.matches("re_[A-Za-z0-9_]{1,125}") && seen.add(id));
            long amount = checkedAmount(payment, refund);
            check(amount <= payment.amount());
            String status = str(refund, "status");
            Long priorAmount = previous.refunds().get(id);
            check(priorAmount == null || priorAmount == amount);
            if ("succeeded".equals(status)) {
                check(!returns.containsKey(id));
                current.put(id, amount);
            } else if (REFUND_FAILED.contains(status)) {
                if (priorAmount != null) {
                    String debit = ref(refund.path("balance_transaction"));
                    String credit = ref(refund.path("failure_balance_transaction"));
                    if (debit.isBlank() || credit.isBlank()) {
                        current.put(id, priorAmount);
                        pending.put(id, amount);
                    } else {
                        var restored = StripeRefundReturnProof.verify(gateway.isLive(), id, payment.intent(), amount, "USD",
                                payment.amount(), refund, charge, gateway.retrieveBalanceTransaction(debit),
                                gateway.retrieveBalanceTransaction(credit));
                        returns.put(id, restored.evidence());
                    }
                }
            } else {
                check(REFUND_PENDING.contains(status));
                if (priorAmount != null) current.put(id, priorAmount);
                pending.put(id, amount);
            }
        }
        check((eventId.isBlank() || seen.contains(eventId)) && seen.containsAll(previous.refunds().keySet())
                && seen.containsAll(previous.refundsForReview().keySet()));
        return new Refunds(current, returns, pending);
    }

    private Disputes reconcileDisputes(Payment payment, JsonNode charge, JsonNode refunds, JsonNode page,
                                        Evidence previous, String eventId) {
        if (page == null) return new Disputes("none", Map.of(), "", null, false, false);
        var data = entries(page);
        var facts = new TreeMap<String, String>();
        for (JsonNode dispute : data) {
            String id = ref(dispute), status = str(dispute, "status");
            check("dispute".equals(str(dispute,"object")) && id.matches("(?:du|dp)_[A-Za-z0-9_]{1,124}")
                    && (IN_PROGRESS.contains(status) || CLOSED.contains(status)));
            verifyMode(dispute);
            long amount = checkedAmount(payment, dispute);
            check(facts.put(id, status + ":" + amount) == null);
        }
        check((eventId.isBlank() || facts.containsKey(eventId)) && facts.keySet().containsAll(previous.disputes().keySet()));
        if (data.isEmpty()) {
            check(!charge.path("disputed").asBoolean());
            return new Disputes("none", facts, "", null, false, false);
        }
        boolean multiple = data.size() > 1;
        boolean open = data.stream().anyMatch(item -> IN_PROGRESS.contains(str(item,"status")));
        if (multiple && previous.loss() == null) {
            boolean staleReturn = data.stream().anyMatch(item -> previous.disputeReturns().containsKey(ref(item))
                    && !"won".equals(str(item,"status")));
            return unsettled(staleReturn ? "returned_conflict" : "multiple", facts, previous, open);
        }
        JsonNode listed = multiple ? data.stream().filter(item -> previous.lostDispute().equals(ref(item))).findFirst().orElseThrow()
                : data.get(0);
        String status = str(listed, "status"), id = ref(listed);
        String previousReturn = previous.disputeReturns().get(id);
        if (previousReturn != null) {
            if (!"won".equals(status)) return unsettled("returned_conflict", facts, previous, false);
            facts.put(id, previousReturn);
            return new Disputes(status, facts, "", null, false, false);
        }
        if (IN_PROGRESS.contains(status)) return unsettled(multiple ? "multiple" : status, facts, previous, true);
        if ("lost".equals(status)) {
            if (previous.loss() != null) return new Disputes(multiple ? "multiple" : status, facts, previous.lostDispute(),
                    previous.loss(), multiple, open);
            if ((refunds != null && !entries(refunds).isEmpty()) || integer(listed.path("amount")) != payment.amount())
                return unsettled(status, facts, previous, false);
            var proof = disputeEvidence(charge, listed, refunds, page);
            try {
                var loss = StripePrincipalProof.loss(scope(), order(payment), proof);
                return new Disputes(status, facts, id, loss, false, false);
            } catch (IllegalStateException incomplete) {
                return unsettled(status, facts, previous, true);
            }
        }
        if (previous.loss() == null)
            return "won".equals(status) ? new Disputes(status, facts, "", null, false, false, id, facts.get(id))
                    : new Disputes(status, facts, "", null, false, false);
        if (!"won".equals(status) || !previous.lostDispute().equals(id))
            return unsettled(status, facts, previous, false);
        var proof = disputeEvidence(charge, listed, refunds, page);
        try {
            var restored = StripePrincipalProof.membershipReturnParts(scope(), order(payment), proof, previous.loss());
            if (restored.availableMinor() > 0)
                facts.put(id, facts.get(id) + ":" + restored.currency() + ":" + restored.availableMinor()
                        + ":" + restored.transactions());
            if (restored.complete()) {
                return new Disputes(multiple ? "multiple" : status, facts, "", null, multiple, open, id, facts.get(id));
            }
        } catch (IllegalStateException incomplete) {
            // Retain the loss until the exact native principal return can be proven.
        }
        return unsettled(status, facts, previous, true);
    }

    private Disputes unsettled(String status, Map<String, String> facts, Evidence previous, boolean pending) {
        return new Disputes(status, facts, previous.lostDispute(), previous.loss(), true, pending);
    }

    private StripePrincipalProof.Evidence disputeEvidence(JsonNode charge, JsonNode listed, JsonNode refunds, JsonNode disputes) {
        var detail = gateway.retrieveDispute(ref(listed));
        String original = ref(charge.path("balance_transaction"));
        check(original.matches("txn_[A-Za-z0-9_]{1,124}"));
        return new StripePrincipalProof.Evidence(scope(), detail, charge, gateway.retrieveBalanceTransaction(original),
                refunds == null ? gateway.refundsForCharge(ref(charge)) : refunds, disputes);
    }

    private StripePrincipalProof.Order order(Payment p) {
        return new StripePrincipalProof.Order(p.invoice(), p.intent(), "USD", p.amount());
    }

    private StripePrincipalProof.Scope scope() {
        return new StripePrincipalProof.Scope(gateway.merchantId(), gateway.environment(), gateway.isLive());
    }

    private long checkedAmount(Payment payment, JsonNode resource) {
        long amount = integer(resource.path("amount"));
        String intent = ref(resource.path("payment_intent"));
        check(amount > 0 && "usd".equals(str(resource, "currency")) && payment.charge().equals(ref(resource.path("charge")))
                && (intent.isBlank() || payment.intent().equals(intent)));
        if (resource.has("livemode")) verifyMode(resource);
        return amount;
    }

    private void verifyMode(JsonNode resource) {
        check(resource.path("livemode").isBoolean() && resource.path("livemode").asBoolean() == gateway.isLive());
    }

    static List<JsonNode> entries(JsonNode page) {
        check("list".equals(str(page,"object")) && page.path("has_more").isBoolean() && !page.path("has_more").asBoolean()
                && page.path("data") instanceof ArrayNode && page.path("data").size() <= 100);
        var data = new java.util.ArrayList<JsonNode>();
        page.path("data").forEach(data::add);
        return data;
    }

    private static long integer(JsonNode value) {
        check(value.isIntegralNumber() && value.canConvertToLong());
        return value.asLong();
    }

    static String ref(JsonNode value) { return value.isString() ? value.asString() : str(value,"id"); }
    private static String str(JsonNode value, String key) { return value.path(key).asString(""); }
    private static void check(boolean valid) {
        if (!valid) throw new IllegalStateException("Stripe membership financial evidence mismatch");
    }
}
