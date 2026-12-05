package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** A cancelled purchase is distinct from the provider contract. All writes use the creator lock. */
final class PayPalCheckoutLifecycle {
    record Control(String mode,String phase,Instant cancelledAt,boolean completionRequested) {
        boolean merchant() {return "MERCHANT".equals(mode);}
        boolean cancelled() {return "CANCELLED".equals(phase);}
        boolean activating() {return "ACTIVATING".equals(phase);}
    }
    private final JdbcTemplate db; private final TransactionTemplate tx; private final Supplier<PayPalCheckoutGateway> gatewaySupplier;
    private final String merchant,environment;
    PayPalCheckoutLifecycle(JdbcTemplate db,TransactionTemplate tx,Supplier<PayPalCheckoutGateway> gatewaySupplier,String merchant,String environment) {
        this.db=db;this.tx=tx;this.gatewaySupplier=gatewaySupplier;this.merchant=merchant;this.environment=environment;
    }
    boolean installed() {return MembershipChannelReservations.installed(db,"paypal_checkout_lifecycle")
        && MembershipChannelReservations.installed(db,"paypal_checkout_refund");}
    String cancelledAttemptCondition() {
        boolean mysql=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->Set.of("MySQL","MariaDB").contains(c.getMetaData().getDatabaseProductName())));
        String join=mysql?"(l.attempt_id COLLATE utf8mb4_bin)=(paypal_membership_checkout.id COLLATE utf8mb4_bin)":"l.attempt_id=paypal_membership_checkout.id";
        return "EXISTS(SELECT 1 FROM paypal_checkout_lifecycle l WHERE "+join+" AND l.phase='CANCELLED')";
    }
    Control control(String id,String owner) {
        if(!installed())return new Control("AUTOMATIC","OPEN",null,false);
        var found=db.query("SELECT activation_mode,phase,cancelled_at,completion_requested FROM paypal_checkout_lifecycle WHERE attempt_id=? AND owner_id=? AND merchant=? AND environment=?",
            (r,n)->new Control(r.getString(1),r.getString(2),r.getTimestamp(3)==null?null:r.getTimestamp(3).toInstant(),r.getBoolean(4)),id,owner,merchant,environment);
        return found.isEmpty()?new Control("AUTOMATIC","OPEN",null,false):found.get(0);
    }
    /** Caller holds the owner lock in the same transaction that inserts the purchase attempt. */
    void newPurchase(String id,String owner) {
        if(installed())db.update("INSERT INTO paypal_checkout_lifecycle(attempt_id,owner_id,merchant,environment,activation_mode) VALUES(?,?,?,?,'MERCHANT')",id,owner,merchant,environment);
    }
    boolean requestCompletion(String id,String owner) {
        return Boolean.TRUE.equals(tx.execute(t->{lock(owner);
            if(control(id,owner).cancelled()||db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE id=? AND owner_id=? AND merchant=? AND environment=? AND active_owner=? AND cancel_requested=FALSE",Integer.class,id,owner,merchant,environment,owner)!=1)return false;
            require(db.update("UPDATE paypal_checkout_lifecycle SET completion_requested=TRUE,revision=revision+1 WHERE attempt_id=? AND owner_id=? AND activation_mode='MERCHANT' AND phase<>'CANCELLED'",id,owner)==1);
            return true;
        }));
    }
    /** The activation claim and cancellation compete under the same owner lock. */
    boolean claimActivation(String id,String owner) {
        return Boolean.TRUE.equals(tx.execute(t->{
            lock(owner);
            if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE id=? AND owner_id=? AND merchant=? AND environment=? AND active_owner=? AND cancel_requested=FALSE",Integer.class,id,owner,merchant,environment,owner)!=1)return false;
            var c=control(id,owner);require(c.merchant());if(c.cancelled())return false;
            if(c.activating())return db.update("UPDATE paypal_checkout_lifecycle SET activation_started_at=CURRENT_TIMESTAMP(6),revision=revision+1 WHERE attempt_id=? AND owner_id=? AND phase='ACTIVATING' AND activation_started_at<=TIMESTAMPADD(MINUTE,-2,CURRENT_TIMESTAMP)",id,owner)==1;
            require(db.update("UPDATE paypal_checkout_lifecycle SET phase='ACTIVATING',activation_started_at=CURRENT_TIMESTAMP(6),revision=revision+1 WHERE attempt_id=? AND owner_id=? AND phase='OPEN'",id,owner)==1);
            return true;
        }));
    }
    /** Called under the owner lock, after the provider proof for legacy purchases has been read. */
    boolean cancelPurchase(String id,String owner,boolean unapprovedLegacy) {
        if(!installed())return false;
        var c=control(id,owner);if(c.cancelled())return true;
        if(c.activating()||!c.merchant()&&!unapprovedLegacy)return false;
        boolean mysql=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)connection->Set.of("MySQL","MariaDB").contains(connection.getMetaData().getDatabaseProductName())));
        if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment p JOIN paypal_membership_checkout a ON "+paymentReceiptJoin(mysql)+" WHERE a.id=? AND a.owner_id=?",Integer.class,id,owner)!=0)return false;
        if(!c.merchant())db.update("INSERT INTO paypal_checkout_lifecycle(attempt_id,owner_id,merchant,environment,activation_mode) VALUES(?,?,?,?,'AUTOMATIC')",id,owner,merchant,environment);
        require(db.update("UPDATE paypal_checkout_lifecycle SET phase='CANCELLED',cancelled_at=CURRENT_TIMESTAMP(6),revision=revision+1 WHERE attempt_id=? AND owner_id=? AND phase='OPEN'",id,owner)==1);
        require(db.update("UPDATE paypal_membership_checkout SET active_owner=NULL,cancel_requested=TRUE,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND owner_id=? AND merchant=? AND environment=?",id,owner,merchant,environment)==1);
        return true;
    }
    static String paymentReceiptJoin(boolean mysql) {
        return java.util.stream.Stream.of("subscription_id","merchant","environment","owner_id")
            .map(column->mysql?"(a."+column+" COLLATE utf8mb4_bin)=(p."+column+" COLLATE utf8mb4_bin)":"a."+column+"=p."+column)
            .collect(java.util.stream.Collectors.joining(" AND "));
    }
    /** Called in the receipt transaction instead of opening a paid period for a cancelled purchase. */
    void queueRefund(String id,String owner,String subscription,String sale,int amount,Instant paid) {
        require(control(id,owner).cancelled());
        var saved=refund(sale);
        if(!saved.isEmpty()) {
            var row=saved.get(0);require(id.equals(row.get("attempt_id"))&&owner.equals(row.get("owner_id"))&&subscription.equals(row.get("subscription_id"))
                &&amount==((Number)row.get("amount_minor")).intValue()&&paid.equals(((Timestamp)row.get("paid_at")).toInstant()));return;
        }
        // The first claim is eligible immediately, including on databases that round timestamp values differently.
        db.update("INSERT INTO paypal_checkout_refund(merchant,environment,transaction_id,attempt_id,owner_id,subscription_id,amount_minor,paid_at,request_id,next_check) VALUES(?,?,?,?,?,?,?,?,?,TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)))",
            merchant,environment,sale,id,owner,subscription,amount,Timestamp.from(paid),UUID.randomUUID().toString());
    }
    void enrichStatus(String owner,Map<String,Object> view) {
        if(!installed())return;
        var cancelled=db.queryForList("SELECT attempt_id FROM paypal_checkout_lifecycle WHERE owner_id=? AND merchant=? AND environment=? AND phase='CANCELLED' ORDER BY cancelled_at DESC LIMIT 1",owner,merchant,environment);
        if(!cancelled.isEmpty())view.put("cancelledPayPalCheckoutId",cancelled.get(0).get("attempt_id"));
        view.put("paypalRefundPending",db.queryForObject("SELECT COUNT(*) FROM paypal_checkout_refund WHERE owner_id=? AND merchant=? AND environment=? AND state IN ('NEW','SENDING','PENDING')",Integer.class,owner,merchant,environment)>0);
        view.put("paypalRefundReview",db.queryForObject("SELECT COUNT(*) FROM paypal_checkout_refund WHERE owner_id=? AND merchant=? AND environment=? AND state='REVIEW'",Integer.class,owner,merchant,environment)>0);
    }
    void reconcileRefunds() {
        if(!installed())return;
        for(var row:db.queryForList("SELECT transaction_id FROM paypal_checkout_refund WHERE merchant=? AND environment=? AND state IN ('NEW','SENDING','PENDING') AND next_check<=CURRENT_TIMESTAMP(6) ORDER BY next_check LIMIT 10",merchant,environment)) {
            try {reconcileRefund((String)row.get("transaction_id"));}
            catch(RuntimeException retry) {
                db.update("UPDATE paypal_checkout_refund SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP(6)) WHERE merchant=? AND environment=? AND transaction_id=? AND next_check<=CURRENT_TIMESTAMP(6) AND state IN ('NEW','SENDING','PENDING')",merchant,environment,row.get("transaction_id"));
            }
        }
    }
    void reconcileRefund(String sale) {
        var found=refund(sale);require(found.size()==1);var row=found.get(0);
        String state=(String)row.get("state"),owner=(String)row.get("owner_id");
        if(Set.of("REFUNDED","REVIEW").contains(state)||((Number)row.get("refund_due")).intValue()!=1)return;
        require(control((String)row.get("attempt_id"),owner).cancelled());
        // A native v1 sale is not a v2 capture. Never send its ID to the v2 refund API.
        var gateway=gatewaySupplier.get();
        var original=gateway.membershipSale(sale);verifySale(row,original);
        if("refunded".equals(text(original,"state"))) {finish(row,"REFUNDED",null);return;}
        if(row.get("refund_id")!=null) {observeRefund(row,gateway.membershipRefund((String)row.get("refund_id")));return;}
        if(!"completed".equals(text(original,"state"))) {finish(row,"REVIEW",null);return;}
        var disputes=gateway.disputesForCapture(sale);
        require(disputes!=null&&disputes.path("items").isArray()&&text(disputes,"next_page_token").isEmpty());
        for(var link:disputes.path("links"))require(!"next".equals(text(link,"rel")));
        if(!disputes.path("items").isEmpty()) {finish(row,"REVIEW",null);return;}
        var sent=(Timestamp)row.get("first_sent_at");
        // PayPal stores native v1 refund request keys for 30 days. Never replay outside that window.
        if(sent!=null&&sent.toInstant().isBefore(Instant.now().minus(29,ChronoUnit.DAYS))) {finish(row,"REVIEW",null);return;}
        long revision=((Number)row.get("revision")).longValue();
        boolean claimed=Boolean.TRUE.equals(tx.execute(t->{
            lock(owner);
            return db.update("UPDATE paypal_checkout_refund SET state='SENDING',first_sent_at=COALESCE(first_sent_at,CURRENT_TIMESTAMP(6)),next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP(6)),revision=revision+1 WHERE merchant=? AND environment=? AND transaction_id=? AND revision=? AND next_check<=CURRENT_TIMESTAMP(6) AND state IN ('NEW','SENDING')",
                merchant,environment,sale,revision)==1;
        }));
        if(!claimed)return;
        var response=gateway.refundMembershipSale(sale,(String)row.get("request_id"));
        observeRefund(refund(sale).get(0),response);
    }
    /** A verified refund event can settle an intent even if the original POST response was lost. */
    boolean observeLegacyRefundEvent(String sale,String subscription) {
        if(!installed())return false;
        var found=refund(sale);if(found.isEmpty())return false;
        var row=found.get(0);require(subscription==null||subscription.isBlank()||subscription.equals(row.get("subscription_id")));
        var original=gatewaySupplier.get().membershipSale(sale);verifySale(row,original);
        require("refunded".equals(text(original,"state")));
        finish(row,"REFUNDED",null);return true;
    }
    /** A verified refund event can settle an intent even if the original POST response was lost. */
    boolean observeRefundEvent(String sale,JsonNode refund,JsonNode original) {
        if(!installed())return false;
        var found=refund(sale);if(found.isEmpty())return false;
        var row=found.get(0);verifySale(row,original);
        require(sale.equals(text(refund,"sale_id")));
        if("refunded".equals(text(original,"state"))) {finish(row,"REFUNDED",null);return true;}
        observeRefund(row,refund);return true;
    }
    private void observeRefund(Map<String,Object> row,JsonNode refund) {
        require(refund!=null&&text(refund,"id").matches("[A-Za-z0-9]{1,32}")&&(row.get("refund_id")==null||row.get("refund_id").equals(text(refund,"id")))
            &&row.get("transaction_id").equals(text(refund,"sale_id"))&&minor(refund.path("amount"))==((Number)row.get("amount_minor")).longValue());
        String state=text(refund,"state");require(Set.of("pending","completed","failed","cancelled").contains(state));
        finish(row,"completed".equals(state)?"REFUNDED":"pending".equals(state)?"PENDING":"REVIEW",text(refund,"id"));
    }
    private void verifySale(Map<String,Object> row,JsonNode sale) {
        require(sale!=null&&row.get("transaction_id").equals(text(sale,"id"))&&row.get("subscription_id").equals(text(sale,"billing_agreement_id"))
            &&minor(sale.path("amount"))==((Number)row.get("amount_minor")).longValue()
            &&((Timestamp)row.get("paid_at")).toInstant().equals(Instant.parse(text(sale,"create_time"))));
    }
    private void finish(Map<String,Object> row,String state,String refundId) {
        tx.executeWithoutResult(t->{
            lock((String)row.get("owner_id"));
            db.update("UPDATE paypal_checkout_refund SET state=?,refund_id=COALESCE(refund_id,?),next_check=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(6)),revision=revision+1 WHERE merchant=? AND environment=? AND transaction_id=? AND revision=? AND state<>'REFUNDED' AND (state<>'REVIEW' OR ?='REFUNDED')",
                state,refundId,merchant,environment,row.get("transaction_id"),row.get("revision"),state);
        });
    }
    private List<Map<String,Object>> refund(String sale) {
        return db.queryForList("""
            SELECT *,CASE WHEN next_check<=CURRENT_TIMESTAMP(6) THEN 1 ELSE 0 END AS refund_due
            FROM paypal_checkout_refund WHERE merchant=? AND environment=? AND transaction_id=?
            """,merchant,environment,sale);
    }
    private void lock(String owner) {require(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()==1);}
    private static long minor(JsonNode value) {require("USD".equals(text(value,"currency")));return new BigDecimal(text(value,"total")).movePointRight(2).longValueExact();}
    private static String text(JsonNode node,String field) {return node.path(field).asString("");}
    private static void require(boolean valid) {if(!valid)throw new IllegalStateException("PayPal checkout cancellation requires reconciliation");}
}
