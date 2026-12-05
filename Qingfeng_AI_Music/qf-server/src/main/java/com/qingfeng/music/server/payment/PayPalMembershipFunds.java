package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Independent funding observations; receipt settlement must never wait for an older payment's HTTP reads. */
final class PayPalMembershipFunds {
    record Evidence(boolean refund,boolean reversal,boolean legacyHold,Map<String,String> disputes) {
        static Evidence initial(String state) {return new Evidence(Set.of("REFUNDED","PARTIALLY_REFUNDED").contains(state),"REVERSED".equals(state),false,Map.of());}
    }
    private final JdbcTemplate db;private final TransactionTemplate tx;private final PayPalCheckoutGateway gateway;
    private final MembershipCreditPeriods periods;private final String merchant,environment;
    private final ObjectMapper json=new ObjectMapper();
    record Observation(Evidence evidence,boolean unfunded) {}
    private record Cases(Map<String,String> facts,boolean hold,boolean positive) {}
    PayPalMembershipFunds(JdbcTemplate db,TransactionTemplate tx,PayPalCheckoutGateway gateway,MembershipCreditPeriods periods,String merchant,String environment) {
        this.db=db;this.tx=tx;this.gateway=gateway;this.periods=periods;this.merchant=merchant;this.environment=environment;
    }
    boolean installed() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(var r=c.getMetaData().getColumns(c.getCatalog(),null,"paypal_membership_payment","financial_evidence")){return r.next();}}));
    }
    private List<Map<String,Object>> payment(String sale) {
        return db.queryForList("SELECT f.*,p.price_minor FROM paypal_membership_payment f JOIN membership_period p ON p.invoice_ref=f.invoice_ref AND p.owner_id=f.owner_id WHERE f.merchant=? AND f.environment=? AND f.transaction_id=?",merchant,environment,sale);
    }
    Observation initial(String sale,String state) {
        var evidence=Evidence.initial(state);var cases=cases(sale,Map.of(),null);
        return new Observation(new Evidence(evidence.refund(),evidence.reversal(),false,cases.facts()),
            evidence.refund()||evidence.reversal()||cases.hold());
    }
    private Cases cases(String sale,Map<String,String> known,String eventDispute) {
        var ids=new TreeSet<>(known.keySet());if(eventDispute!=null&&!eventDispute.isBlank())ids.add(eventDispute);
        // Completion status does not disclose an open dispute. Discover cases even when its webhook was missed.
        var disputes=gateway.disputesForCapture(sale);require(disputes!=null&&disputes.path("items").isArray());
        require(text(disputes,"next_page_token").isBlank());
        for(var link:disputes.path("links"))require(!"next".equals(text(link,"rel")));
        for(var dispute:disputes.path("items"))ids.add(text(dispute,"dispute_id"));
        require(ids.size()<=50);
        var facts=new TreeMap<String,String>();boolean hold=false,positive=false;
        for(String id:ids) {
            require(id.matches("[A-Za-z0-9-]{1,128}"));var dispute=gateway.retrieveDispute(id);
            require(id.equals(text(dispute,"dispute_id")));boolean linked=false;
            for(var item:dispute.path("disputed_transactions"))if(sale.equals(text(item,"seller_transaction_id")))linked=true;
            require(linked);
            String status=text(dispute,"status"),outcome=text(dispute.path("dispute_outcome"),"outcome_code");
            boolean cleared="RESOLVED".equals(status)&&Set.of("RESOLVED_SELLER_FAVOUR","CANCELED_BY_BUYER").contains(outcome);
            hold|=!cleared;positive|=cleared;facts.put(id,status+":"+outcome);
        }
        return new Cases(facts,hold,positive);
    }
    void reconcile(String sale,String eventDispute) {
        require(installed());
        var found=payment(sale);require(found.size()==1);var p=found.get(0);
        String owner=(String)p.get("owner_id"),subscription=(String)p.get("subscription_id"),invoice=(String)p.get("invoice_ref");
        Instant paid=((java.sql.Timestamp)p.get("paid_at")).toInstant();long amount=((Number)p.get("price_minor")).longValue(),revision=((Number)p.get("revision")).longValue();
        var previous=p.get("financial_evidence")==null?new Evidence(false,false,Boolean.TRUE.equals(p.get("unfunded")),Map.of()):json.readValue((String)p.get("financial_evidence"),Evidence.class);
        JsonNode transaction=null;var page=gateway.membershipTransactions(subscription,paid.minusSeconds(1),paid.plusSeconds(1));
        require(page.path("transactions").isArray()&&page.path("total_pages").asInt(1)<=1);
        for(var link:page.path("links"))require(!"next".equals(text(link,"rel")));
        for(var candidate:page.path("transactions"))if(sale.equals(text(candidate,"id"))){require(transaction==null);transaction=candidate;}
        require(transaction!=null&&paid.equals(Instant.parse(text(transaction,"time")))&&minor(transaction.path("amount_with_breakdown").path("gross_amount"))==amount);
        String state=text(transaction,"status");require(Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(state));
        boolean legacy=previous.legacyHold();
        var cases=cases(sale,previous.disputes(),eventDispute);
        boolean refund=previous.refund()||Set.of("REFUNDED","PARTIALLY_REFUNDED").contains(state);
        boolean reversal=previous.reversal()||"REVERSED".equals(state);
        if((legacy||reversal)&&!cases.hold()&&cases.positive()&&"COMPLETED".equals(state)&&!refund) {
            var nativeSale=gateway.membershipSale(sale);
            require(sale.equals(text(nativeSale,"id"))&&"completed".equals(text(nativeSale,"state"))
                &&"USD".equals(text(nativeSale.path("amount"),"currency"))
                &&new BigDecimal(text(nativeSale.path("amount"),"total")).movePointRight(2).longValueExact()==amount);
            legacy=false;reversal=false;
        }
        var next=new Evidence(refund,reversal,legacy,cases.facts());boolean unfunded=refund||reversal||legacy||cases.hold();
        tx.executeWithoutResult(t->{
            require(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()==1);
            var current=payment(sale);require(current.size()==1&&owner.equals(current.get(0).get("owner_id"))&&invoice.equals(current.get(0).get("invoice_ref")));
            require(((Number)current.get(0).get("revision")).longValue()==revision);
            require(db.update("UPDATE paypal_membership_payment SET unfunded=?,financial_evidence=?,revision=revision+1,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND transaction_id=? AND revision=?",unfunded,json.writeValueAsString(next),merchant,environment,sale,revision)==1);
            periods.setStripePaymentUnfunded(owner,invoice,unfunded);
        });
    }
    /** Verified native v1 refunds remain authoritative even if the transaction list is stale/offline. */
    void confirmRefund(String sale,JsonNode refund,JsonNode original) {
        require(installed()&&sale.equals(text(refund,"sale_id"))&&"completed".equals(text(refund,"state")));
        var found=payment(sale);require(found.size()==1);var p=found.get(0);
        String owner=(String)p.get("owner_id"),subscription=(String)p.get("subscription_id"),invoice=(String)p.get("invoice_ref");
        long price=((Number)p.get("price_minor")).longValue();
        require(sale.equals(text(original,"id"))&&subscription.equals(text(original,"billing_agreement_id"))
            &&"USD".equals(text(original.path("amount"),"currency"))
            &&new BigDecimal(text(original.path("amount"),"total")).movePointRight(2).longValueExact()==price);
        require("USD".equals(text(refund.path("amount"),"currency")));
        long refunded=new BigDecimal(text(refund.path("amount"),"total")).movePointRight(2).longValueExact();
        require(refunded>0&&refunded<=price);
        tx.executeWithoutResult(t->{
            require(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()==1);
            var current=payment(sale);require(current.size()==1);var row=current.get(0);
            require(owner.equals(row.get("owner_id"))&&subscription.equals(row.get("subscription_id"))&&invoice.equals(row.get("invoice_ref")));
            var previous=row.get("financial_evidence")==null?new Evidence(false,false,Boolean.TRUE.equals(row.get("unfunded")),Map.of())
                :json.readValue((String)row.get("financial_evidence"),Evidence.class);
            var next=new Evidence(true,previous.reversal(),previous.legacyHold(),previous.disputes());
            long revision=((Number)row.get("revision")).longValue();
            require(db.update("UPDATE paypal_membership_payment SET unfunded=TRUE,financial_evidence=?,revision=revision+1,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND transaction_id=? AND revision=?",json.writeValueAsString(next),merchant,environment,sale,revision)==1);
            periods.setStripePaymentUnfunded(owner,invoice,true);
        });
    }
    private static long minor(JsonNode value){require("USD".equals(text(value,"currency_code")));return new BigDecimal(text(value,"value")).movePointRight(2).longValueExact();}
    private static String text(JsonNode value,String key){return value.path(key).asString("");}
    private static void require(boolean valid){if(!valid)throw new IllegalStateException("PayPal membership funding evidence requires reconciliation");}
}
