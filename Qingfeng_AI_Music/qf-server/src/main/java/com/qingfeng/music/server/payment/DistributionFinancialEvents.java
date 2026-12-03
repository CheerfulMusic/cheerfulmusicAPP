package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Financial routes return null only for a positively unrecognised release payment. */
@Component @Profile({"mysql","test"})
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="qingfeng.distribution.enabled",havingValue="true")
public final class DistributionFinancialEvents {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DistributionPayments payments;
    private final StripeCheckoutGateway stripe;
    private final PayPalPaymentService paypal;
    private final DistributionFundsJournal journal;
    private final boolean enabled;
    private final ObjectMapper json = new ObjectMapper();

    DistributionFinancialEvents(JdbcTemplate db, TransactionTemplate tx, DistributionPayments payments,
            StripeCheckoutGateway stripe, PayPalPaymentService paypal,
            @Value("${qingfeng.distribution.financial-events-enabled:false}") boolean enabled) {
        this.db=db; this.tx=tx; this.payments=payments; this.stripe=stripe; this.paypal=paypal;
        this.journal=new DistributionFundsJournal(db); this.enabled=enabled;
    }
    private record Located(DistributionPayments.Order payment, boolean originalPaid, String remote, boolean writable) {}

    StripePaymentService.Resolution stripeDispute(JsonNode dispute, String intent) {
        Located located = stripeOrder(intent);
        if (located==null) return null;
        var payment=located.payment();
        if (!located.writable()) return deferred(payment,"release-original-attempt-superseded");
        if (!enabled || !journal.installed()) return deferred(payment,"release-financial-feature-disabled");
        String id=text(dispute,"id"),currency=text(dispute,"currency").toUpperCase(java.util.Locale.ROOT);
        long amount=integer(dispute.path("amount"));
        require(id.matches("(?:dp|du)_[A-Za-z0-9_]{1,125}") && dispute.path("livemode").isBoolean()
            && dispute.path("livemode").asBoolean()==stripe.isLive() && intent.equals(reference(dispute.path("payment_intent")))
            && payment.currency().equals(currency) && amount>0 && amount<=payment.amount(),"release dispute identity");
        String state="UNKNOWN",withdrawal=null,returned=null,proof=null;
        long loss=0,version=Instant.now().toEpochMilli();
        var saved=journal.saved(payment,"DISPUTE",id);
        String status=text(dispute,"status");
        try {
            if (Set.of("needs_response","under_review","warning_needs_response","warning_under_review").contains(status)) state="UNDER_REVIEW";
            else if ("lost".equals(status)) {
                var verified=StripePrincipalProof.loss(stripeScope(),stripeOriginal(payment,intent),stripeEvidence(dispute));
                loss=verified.lossMinor(); withdrawal=verified.withdrawalId(); proof=json.writeValueAsString(verified); state="LOST";
            } else if (Set.of("won","prevented","warning_closed").contains(status)) {
                if (saved!=null && saved.withdrawal()!=null && saved.proof()!=null) {
                    var original=json.readValue(saved.proof(),StripePrincipalProof.Loss.class);
                    var verified=StripePrincipalProof.returned(stripeScope(),stripeOriginal(payment,intent),stripeEvidence(dispute),original);
                    if (verified.available()) { state="WON";withdrawal=original.withdrawalId();returned=verified.transactionId();proof=saved.proof(); }
                } else if (dispute.path("balance_transactions").isArray() && dispute.path("balance_transactions").isEmpty()) state="WON";
            }
        } catch (RuntimeException ambiguous) { state="UNKNOWN"; }
        if (saved!=null && withdrawal==null) { loss=saved.loss();withdrawal=saved.withdrawal();returned=saved.returned();proof=saved.proof(); }
        var fact=new DistributionFundsJournal.Fact("DISPUTE",id,intent,currency,amount,version,state,loss,withdrawal,returned,proof);
        return resolution(located,fact,"UNKNOWN".equals(state));
    }

    StripePaymentService.Resolution paypal(String type,String resource) {
        var gateway=paypal.gateway();
        boolean refund=type.equals("PAYMENT.CAPTURE.REFUNDED"),disputed=type.startsWith("CUSTOMER.DISPUTE.");
        if (!refund && !disputed && !Set.of("PAYMENT.CAPTURE.REVERSED","PAYMENT.CAPTURE.STATUS_RISK").contains(type)) return null;
        JsonNode nativeResource=refund?gateway.retrieveRefund(resource):disputed?gateway.retrieveDispute(resource):gateway.retrieveCapture(resource);
        var refundFact=refund?PayPalEntitlementAdapter.refund(nativeResource,paypal.discoveryEnvironment()):null;
        var disputeFact=disputed?PayPalEntitlementAdapter.dispute(nativeResource):null;
        String captureId=refund?refundFact.capture():disputed?disputeFact.capture():resource;
        if (corePayment(paypal.provider(),captureId)) return null;
        JsonNode capture=refund||disputed?gateway.retrieveCapture(captureId):nativeResource;
        require(captureId.equals(text(capture,"id")),"capture identity");
        String remote=text(capture.path("supplementary_data").path("related_ids"),"order_id");
        var snapshot=gateway.retrieve(remote);
        Located located=paypalOrder(snapshot,capture);
        if (located==null) return null;
        var payment=located.payment();
        if (!located.writable()) return deferred(payment,"release-original-attempt-superseded");
        if (!enabled || !journal.installed()) return deferred(payment,"release-financial-feature-disabled");
        if (refund) {
            require(refundFact.id().equals(resource) && payment.currency().equals(refundFact.currency())
                && refundFact.amount()>0 && refundFact.amount()<=payment.amount(),"refund principal");
            if (!located.originalPaid()) return resolution(located,new DistributionFundsJournal.Fact("RECEIPT",captureId,captureId,
                payment.currency(),payment.amount(),version(capture),"UNKNOWN",0,null,null,null),true);
            String state=switch(refundFact.state()) {case "COMPLETED" -> "SUCCEEDED";case "PENDING" -> "PENDING";
                case "FAILED","CANCELLED" -> "FAILED";default -> throw new IllegalStateException("Unknown refund state");};
            boolean waiting="PENDING".equals(state) || !"SUCCEEDED".equals(state) && succeededRefund(payment,resource);
            return new StripePaymentService.Resolution(true,"release-refund:"+resource+":"+state,()->tx.executeWithoutResult(transaction->{
                var current=receipt(payment,captureId,located.originalPaid(),located.remote());
                payments.applyVerifiedRefund(current,resource,refundFact.amount(),state,false);
            }),payment.owner(),waiting);
        }
        String id=disputed?disputeFact.id():captureId;
        long affected=disputed?disputeFact.amount():payment.amount();
        require(payment.currency().equals(disputed?disputeFact.currency():text(capture.path("amount"),"currency_code"))
            && affected>0 && affected<=payment.amount(),"financial currency and amount");
        String kind=disputed?"DISPUTE":"CAPTURE",state=disputed?disputeFact.state():"UNKNOWN";
        String withdrawal=null,returned=null,proof=null;long loss=0;
        var saved=journal.saved(payment,kind,id);
        try {
            if (disputed && Set.of("OPEN","UNDER_REVIEW").contains(state)) state="UNDER_REVIEW";
            else if (disputed && Set.of("LOST","WON").contains(state)) {
                var original=new PayPalFundsProof.Order(snapshot.reference(),captureId,snapshot.orderId(),payment.currency(),payment.amount());
                var scope=new PayPalFundsProof.Scope(payment.merchant(),payment.environment());
                var evidence=new PayPalFundsProof.Evidence(scope,capture,nativeResource,gateway.disputesForCapture(captureId),report(capture));
                if ("LOST".equals(state)) {
                    var verified=PayPalFundsProof.loss(scope,original,evidence);
                    loss=verified.lossMinor();withdrawal=verified.withdrawalId();proof=json.writeValueAsString(verified);
                } else if (saved!=null && saved.withdrawal()!=null && saved.proof()!=null) {
                    var originalLoss=json.readValue(saved.proof(),PayPalFundsProof.Loss.class);
                    var verified=PayPalFundsProof.returned(scope,original,evidence,originalLoss);
                    withdrawal=originalLoss.withdrawalId();returned=verified.transactionId();proof=saved.proof();
                } else {
                    var verified=PayPalFundsProof.review(scope,original,evidence);
                    require(verified.refundedMinor()==cashRefunded(payment),"refund ledger requires reconciliation");
                }
                require(nativeResource.equals(gateway.retrieveDispute(resource)) && capture.equals(gateway.retrieveCapture(captureId)),"financial resources changed during verification");
            } else if (!disputed && !"REVERSED".equals(text(capture,"status"))) {
                var verified=PayPalFundsProof.review(new PayPalFundsProof.Scope(payment.merchant(),payment.environment()),
                    new PayPalFundsProof.Order(snapshot.reference(),captureId,snapshot.orderId(),payment.currency(),payment.amount()),
                    capture,gateway.disputesForCapture(captureId),report(capture));
                require(verified.refundedMinor()==cashRefunded(payment),"refund ledger requires reconciliation");
                state="WON";
            } else state="UNKNOWN";
        } catch (RuntimeException incomplete) { state="UNKNOWN";loss=0;withdrawal=null;returned=null;proof=null; }
        if (saved!=null && withdrawal==null) {loss=saved.loss();withdrawal=saved.withdrawal();returned=saved.returned();proof=saved.proof();}
        var fact=new DistributionFundsJournal.Fact(kind,id,captureId,payment.currency(),affected,
            disputed?disputeFact.version():version(capture),state,loss,withdrawal,returned,proof);
        return resolution(located,fact,"UNKNOWN".equals(state));
    }

    private JsonNode report(JsonNode capture) {
        return paypal.gateway().financialReport(Instant.parse(text(capture,"create_time")).minusSeconds(60),Instant.now().minusSeconds(3*3600+300));
    }
    private long cashRefunded(DistributionPayments.Order payment) {
        return db.queryForObject("SELECT COALESCE(SUM(amount_minor),0) FROM distribution_refund WHERE order_id=? AND status='SUCCEEDED'",Long.class,payment.id());
    }
    private boolean succeededRefund(DistributionPayments.Order payment,String resource) {
        return db.queryForObject("SELECT COUNT(*) FROM distribution_refund WHERE order_id=? AND refund_id=? AND status='SUCCEEDED'",Long.class,payment.id(),resource)>0;
    }
    private StripePaymentService.Resolution resolution(Located located,DistributionFundsJournal.Fact fact,boolean pending) {
        var payment=located.payment();
        return new StripePaymentService.Resolution(true,"release-financial:"+fact.kind()+":"+fact.resource()+":"+fact.state(),()->tx.executeWithoutResult(transaction->{
            var current=receipt(payment,fact.capture(),located.originalPaid(),located.remote());
            journal.record(current,fact);
            payments.finance().refresh(current);
        }),payment.owner(),pending || !located.originalPaid());
    }
    private DistributionPayments.Order receipt(DistributionPayments.Order payment,String capture,boolean paid,String remote) {
        return tx.execute(transaction -> {
            var current=payments.lockOrder(payment);
            if (paid) {
                payments.recoverFinancialReceipt(current,capture,remote);
                current=payments.financeOrder(payment.id());
                var early=journal.saved(current,"RECEIPT",capture);
                if (early!=null) journal.record(current,new DistributionFundsJournal.Fact("RECEIPT",capture,capture,
                    current.currency(),current.amount(),Math.max(Instant.now().toEpochMilli(),early.version()+1),"WON",0,null,null,null));
            }
            return current;
        });
    }
    private StripePaymentService.Resolution deferred(DistributionPayments.Order payment,String evidence) {
        return StripePaymentService.Resolution.pending(evidence,()->{},payment.owner());
    }
    private Located stripeOrder(String intent) {
        var known=lookup(stripe.provider(),stripe.merchantId(),stripe.environment(),intent);
        if (known!=null) return new Located(known,true,known.session(),true);
        if (corePayment(stripe.provider(),intent)) return null;
        JsonNode original=stripe.retrievePaymentIntent(intent);
        require(intent.equals(text(original,"id")),"original payment identity");
        String ref=text(original.path("metadata"),"order_id");
        if (ref.isBlank()) ref=text(original.path("metadata"),"distribution_wechat_qr");
        String order=orderForReference(ref,stripe.provider(),stripe.merchantId(),stripe.environment(),DistributionCheckoutAttempts.STRIPE_PREFIX);
        if (order==null) return null;
        var payment=payments.financeOrder(order);
        require(payment.currency().equalsIgnoreCase(text(original,"currency")) && integer(original.path("amount"))==payment.amount()
            && original.path("livemode").isBoolean() && original.path("livemode").asBoolean()==stripe.isLive(),"original release payment scope");
        boolean paid="succeeded".equals(text(original,"status")) && integer(original.path("amount_received"))==payment.amount();
        String remote=payment.session();
        if (remote==null) remote=db.queryForList("SELECT remote_id FROM distribution_payment_attempt WHERE order_id=? AND id=(SELECT active_attempt_id FROM distribution_payment WHERE order_id=?)",String.class,payment.id(),payment.id()).stream().filter(Objects::nonNull).findFirst().orElse(null);
        if (remote==null && !text(original.path("metadata"),"distribution_wechat_qr").isBlank()) remote=intent;
        return new Located(payment,paid && remote!=null,remote,currentReference(payment,ref));
    }
    private Located paypalOrder(PayPalCheckoutGateway.Snapshot snapshot,JsonNode capture) {
        require(snapshot.captureId().equals(text(capture,"id")),"capture and order disagree");
        String provider=paypal.provider(),merchant=paypal.discoveryMerchant(),environment=paypal.discoveryEnvironment();
        var payment=lookup(provider,merchant,environment,snapshot.captureId());
        if (payment==null) {
            String order=orderForReference(snapshot.reference(),provider,merchant,environment,DistributionCheckoutAttempts.PAYPAL_PREFIX);
            if (order==null) return null;
            payment=payments.financeOrder(order);
        }
        require(merchant.equals(snapshot.payeeId()) && merchant.equals(text(capture.path("payee"),"merchant_id"))
            && payment.currency().equals(snapshot.currency()) && BigDecimal.valueOf(payment.amount(),2).compareTo(snapshot.amount())==0
            && BigDecimal.valueOf(payment.amount(),2).compareTo(PayPalMoney.read(text(capture.path("amount"),"value"),false))==0
            && payment.currency().equals(text(capture.path("amount"),"currency_code"))
            && snapshot.orderId().equals(text(capture.path("supplementary_data").path("related_ids"),"order_id"))
            && "COMPLETED".equals(snapshot.orderStatus()) && capture.path("final_capture").asBoolean(false),"original release capture mismatch");
        boolean paid=Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED").contains(snapshot.captureStatus())
            && snapshot.captureStatus().equals(text(capture,"status"));
        return new Located(payment,paid,snapshot.orderId(),currentReference(payment,snapshot.reference()));
    }
    private boolean currentReference(DistributionPayments.Order payment,String reference) {
        String prefix=reference.startsWith(DistributionCheckoutAttempts.STRIPE_PREFIX)?DistributionCheckoutAttempts.STRIPE_PREFIX
            :reference.startsWith(DistributionCheckoutAttempts.PAYPAL_PREFIX)?DistributionCheckoutAttempts.PAYPAL_PREFIX:null;
        if (prefix==null) return reference.equals(DistributionPayments.REFERENCE_PREFIX+payment.id());
        return db.queryForObject("""
            SELECT COUNT(*) FROM distribution_payment p JOIN distribution_payment_attempt a ON a.id=p.active_attempt_id
            WHERE p.order_id=? AND a.id=? AND a.order_id=p.order_id AND a.provider=p.provider AND a.merchant=p.merchant
              AND a.environment=p.environment AND a.currency=p.currency AND a.amount_minor=p.amount_minor
            """,Long.class,payment.id(),reference.substring(prefix.length()))==1;
    }
    private boolean corePayment(String provider,String capture) {
        return db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE provider=? AND provider_capture_id=?",Long.class,provider,capture)>0;
    }
    private DistributionPayments.Order lookup(String provider,String merchant,String environment,String capture) {
        var matches=db.queryForList("SELECT order_id FROM distribution_payment WHERE provider=? AND merchant=? AND environment=? AND intent_id=?",
            String.class,provider,merchant,environment,capture);
        require(matches.size()<=1,"ambiguous original release payment");
        return matches.isEmpty()?null:payments.financeOrder(matches.get(0));
    }
    private String orderForReference(String ref,String provider,String merchant,String environment,String prefix) {
        if (ref.startsWith(DistributionPayments.REFERENCE_PREFIX)) {
            String id=ref.substring(DistributionPayments.REFERENCE_PREFIX.length());
            var matches=db.queryForList("SELECT order_id FROM distribution_payment WHERE order_id=? AND provider=? AND merchant=? AND environment=?",String.class,id,provider,merchant,environment);
            require(matches.size()==1,"release reference scope mismatch");return matches.get(0);
        }
        if (!ref.matches(prefix+"[0-9a-f]{32}")) return null;
        var matches=db.queryForList("SELECT order_id FROM distribution_payment_attempt WHERE id=? AND provider=? AND merchant=? AND environment=?",String.class,ref.substring(prefix.length()),provider,merchant,environment);
        require(matches.size()==1,"release attempt scope mismatch");return matches.get(0);
    }
    private StripePrincipalProof.Scope stripeScope() {return new StripePrincipalProof.Scope(stripe.merchantId(),stripe.environment(),stripe.isLive());}
    private StripePrincipalProof.Order stripeOriginal(DistributionPayments.Order payment,String intent) {return new StripePrincipalProof.Order(payment.id(),intent,payment.currency(),payment.amount());}
    private StripePrincipalProof.Evidence stripeEvidence(JsonNode dispute) {
        String chargeId=reference(dispute.path("charge"));var charge=stripe.retrieveCharge(chargeId);
        return new StripePrincipalProof.Evidence(stripeScope(),dispute,charge,stripe.retrieveBalanceTransaction(reference(charge.path("balance_transaction"))),stripe.refundsForCharge(chargeId),stripe.disputesForCharge(chargeId));
    }
    private static long version(JsonNode value) {return Instant.parse(text(value,"update_time")).toEpochMilli();}
    private static long integer(JsonNode value) {require(value.isIntegralNumber(),"integer principal required");return new java.math.BigInteger(value.toString()).longValueExact();}
    private static String text(JsonNode node,String key) {return node.path(key).asString("");}
    private static String reference(JsonNode node) {return node.isString()?node.asString(""):text(node,"id");}
    private static void require(boolean valid,String reason) {if(!valid)throw new IllegalStateException("Unverified "+reason);}
}
