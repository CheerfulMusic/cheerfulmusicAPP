package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** PayPal Subscriptions, backed by the existing account's authenticated API and expiring credit ledger. */
@Service @Profile({"mysql","test"})
final class PayPalMemberships {
    private final JdbcTemplate db; private final TransactionTemplate tx; private final PayPalPaymentService payments;
    private final com.qingfeng.music.credits.CreditsLedger ledger; private final Environment env;
    PayPalMemberships(JdbcTemplate db,TransactionTemplate tx,PayPalPaymentService payments,
                     com.qingfeng.music.credits.CreditsLedger ledger,Environment env) {
        this.db=db;this.tx=tx;this.payments=payments;this.ledger=ledger;this.env=env;
    }
    private record Attempt(String id,String owner,String plan,String planId,int minor,int credits,
                           String subscription,String state,boolean cancelling,Instant created,long revision) {}
    boolean installed() { return ledger instanceof JdbcFencedCreditsLedger && MembershipChannelReservations.installed(db,"paypal_membership_checkout")
        && MembershipChannelReservations.installed(db,"paypal_membership_payment"); }
    private MembershipCreditPeriods periods() { return ((JdbcFencedCreditsLedger)ledger).membershipPeriods(); }
    private PayPalMembershipFunds funds() {return new PayPalMembershipFunds(db,tx,payments.gateway(),periods(),merchant(),environment());}
    private String merchant() { return env.getProperty("qingfeng.paypal.merchant-id",""); }
    private String environment() { return env.getProperty("qingfeng.paypal.environment","sandbox"); }
    private String scope() { return "paypal:"+merchant()+":"+environment()+":"; }
    private String planId(String plan) { return env.getProperty("qingfeng.paypal.memberships."+plan+"-plan-id",""); }
    boolean available(CreatorPrincipal owner) {
        return installed() && env.getProperty("qingfeng.paypal.memberships.enabled",Boolean.class,false)
            && payments.membershipPurchasingReady(owner)
            && StripeMemberships.PLANS.stream().allMatch(p->planId(p.code()).matches("P-[A-Z0-9]{1,125}"))
            && StripeMemberships.PLANS.stream().map(p->planId(p.code())).distinct().count()==3;
    }
    private String user(CreatorPrincipal principal) {
        if(principal==null||principal.id()==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String owner=principal.id();
        Integer count=db.queryForObject("SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?) + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?) + (SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)",Integer.class,owner,owner,owner);
        if(count==null||count==0)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请先登录会员账号");
        return owner;
    }
    private List<Attempt> rows(String where,Object...args) {
        var values=new ArrayList<Object>(List.of(merchant(),environment()));values.addAll(Arrays.asList(args));
        return db.query("SELECT * FROM paypal_membership_checkout WHERE merchant=? AND environment=? AND "+where,
            (r,n)->new Attempt(r.getString("id"),r.getString("owner_id"),r.getString("plan_code"),r.getString("plan_id"),
                r.getInt("price_minor"),r.getInt("monthly_credits"),r.getString("subscription_id"),r.getString("state"),
                r.getBoolean("cancel_requested"),r.getTimestamp("created_at").toInstant(),r.getLong("revision")),values.toArray());
    }
    Map<String,Object> status(CreatorPrincipal principal) {
        String owner=user(principal);var result=new LinkedHashMap<String,Object>();
        result.put("available",available(principal));result.put("provider","paypal");result.put("plans",StripeMemberships.PLANS);
        if(!installed())return result;
        var owned=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        if(!owned.isEmpty()) {
            Attempt a=owned.get(0);
            result.put("plan",a.plan);result.put("paymentMethod","paypal");
            result.put("status",a.cancelling?"cancel_requested":switch(a.state){
                case "CREATING"->"creating";case "MANUAL"->"review_required";case "APPROVAL_PENDING"->"open";case "APPROVED"->"processing";
                case "ACTIVE"->"active";case "SUSPENDED"->"past_due";default->"processing";});
            result.put("canStop",!a.cancelling && Set.of("ACTIVE","SUSPENDED","APPROVED").contains(a.state));
            if(Set.of("CREATING","APPROVAL_PENDING").contains(a.state)||a.cancelling)result.put("pendingCheckoutId",a.id);
            result.put("needsReview","MANUAL".equals(a.state));
        }
        periods().active(owner).filter(p->p.subscription().startsWith(scope())).ifPresent(p->{
            result.put("paidUntil",p.end().toString());result.put("plan",p.plan());result.put("paymentMethod","paypal");
            if(owned.isEmpty()){result.put("status","active");result.put("cancelAtEnd",true);}
        });
        if(!result.containsKey("paidUntil")) {
            periods().nextNonOverlappingStart(owner).ifPresent(end->result.put("nextPurchaseAt",end.toString()));
            if("active".equals(result.get("status")))result.put("status","processing");
        }
        return result;
    }
    Map<String,String> create(CreatorPrincipal principal,String code) {
        String owner=user(principal);
        if(!installed()||!payments.membershipSettlementReady())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var pending=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        Attempt a;
        if(pending.isEmpty()) {
            if(!available(principal))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"PayPal 月订阅尚未完成配置");
            var plan=StripeMemberships.PLANS.stream().filter(p->p.code().equals(code)).findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST));
            String price=planId(plan.code());var quotation=payments.gateway().membershipPlan(price);
            require("ACTIVE".equals(text(quotation,"status")));verifyPlan(quotation,price,plan.priceMinor());
            a=tx.execute(t->{
                lock(owner);requireNoGift(owner);MembershipChannelReservations.requireOtherChannelFree(db,owner,true);
                require(rows("owner_id=? AND active_owner IS NOT NULL",owner).isEmpty());
                require(periods().nextNonOverlappingStart(owner).isEmpty());
                String id=UUID.randomUUID().toString();
                db.update("INSERT INTO paypal_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,plan_id,price_minor,monthly_credits) VALUES(?,?,?,?,?,?,?,?,?)",
                    id,owner,owner,merchant(),environment(),code,price,plan.priceMinor(),plan.credits());
                return rows("id=?",id).get(0);
            });
        } else { a=pending.get(0);require(a.plan.equals(code)&&!a.cancelling&&Set.of("CREATING","APPROVAL_PENDING").contains(a.state)); }
        JsonNode remote=reconcile(a);
        require("APPROVAL_PENDING".equals(text(remote,"status")));
        return Map.of("checkoutUrl",payments.gateway().membershipApproval(remote));
    }
    void refresh(CreatorPrincipal principal) {
        // A membership GET never creates contracts or depends on provider availability.
        user(principal);
    }
    boolean cancel(CreatorPrincipal principal,String id) {
        String owner=user(principal);require(installed());
        var a=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        tx.executeWithoutResult(t->{lock(owner);db.update("UPDATE paypal_membership_checkout SET cancel_requested=TRUE,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND owner_id=?",a.id,owner);});
        var updated=rows("id=?",a.id).get(0);
        if(updated.subscription==null && !updated.created.plusSeconds(172800).isAfter(Instant.now())) markManual(updated);
        else try { reconcile(updated); } catch(RuntimeException pending) { /* durable cancellation is retried by the worker */ }
        return rows("id=?",a.id).stream().allMatch(r->Set.of("CANCELLED","EXPIRED").contains(r.state));
    }
    void stop(CreatorPrincipal principal) {
        String owner=user(principal);require(installed());
        var owned=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        if(owned.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        cancel(principal,owned.get(0).id);
    }
    private JsonNode reconcile(Attempt a) {
        var gateway=payments.gateway();
        if(a.subscription==null) {
            if(!a.created.plusSeconds(172800).isAfter(Instant.now())) {markManual(a);return new tools.jackson.databind.ObjectMapper().createObjectNode().put("status","MANUAL");}
            JsonNode created=gateway.createMembership(a.id,a.planId,env.getProperty("qingfeng.paypal.memberships.return-url","https://cheerfulmusic.com/recharge"));
            require(text(created,"id").matches("I-[A-Z0-9]{1,125}")&&a.id.equals(text(created,"custom_id"))&&a.planId.equals(text(created,"plan_id")));
            tx.executeWithoutResult(t->{lock(a.owner);require(db.update("UPDATE paypal_membership_checkout SET subscription_id=?,revision=revision+1 WHERE id=? AND revision=? AND subscription_id IS NULL",text(created,"id"),a.id,a.revision)==1);});
            return reconcile(rows("id=?",a.id).get(0));
        }
        JsonNode sub=gateway.membership(a.subscription);verifySubscription(a,sub);
        if(a.cancelling&&!Set.of("CANCELLED","EXPIRED").contains(text(sub,"status"))) {
            gateway.cancelMembership(a.subscription);sub=gateway.membership(a.subscription);verifySubscription(a,sub);
        }
        JsonNode finalSub=sub;
        var proof=latestPayment(a,sub);
        tx.executeWithoutResult(t->{
            lock(a.owner);var current=rows("id=?",a.id).get(0);require(current.revision==a.revision);
            if(proof!=null)recordPayment(a,proof);
            boolean closed=Set.of("CANCELLED","EXPIRED").contains(text(finalSub,"status"));
            db.update("UPDATE paypal_membership_checkout SET state=?,active_owner=?,revision=revision+1,next_check=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",
                text(finalSub,"status"),closed?null:a.owner,a.id,a.revision);
        });
        // A failed historical read cannot roll back a verified new receipt or cancellation.
        reconcileHistory(a,sub);
        var funding=funds();
        for(var p:db.queryForList("SELECT transaction_id,invoice_ref,paid_at FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND paid_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP) ORDER BY paid_at DESC LIMIT 12",merchant(),environment(),a.subscription)) {
            try {
                if(funding.installed())funding.reconcile((String)p.get("transaction_id"),null);
                else {
                    var at=((Timestamp)p.get("paid_at")).toInstant();
                    var evidence=transaction(gateway.membershipTransactions(a.subscription,at.minusSeconds(1),at.plusSeconds(1)),(String)p.get("transaction_id"));require(evidence!=null);
                    if(!"COMPLETED".equals(text(evidence,"status")))tx.executeWithoutResult(t->{lock(a.owner);
                        db.update("UPDATE paypal_membership_payment SET unfunded=TRUE,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),p.get("transaction_id"));
                        periods().setStripePaymentUnfunded(a.owner,(String)p.get("invoice_ref"),true);
                    });
                }
            }catch(RuntimeException pending){org.slf4j.LoggerFactory.getLogger(getClass()).warn("PayPal membership funding check pending for {}",p.get("transaction_id"));}
        }
        return sub;
    }
    private record Receipt(String id,Instant paidAt,Instant start,Instant end,String state) {boolean unfunded(){return !"COMPLETED".equals(state);}}
    private Receipt latestPayment(Attempt a,JsonNode sub) {
        var billing=sub.path("billing_info");var payment=billing.path("last_payment");
        if(payment.isMissingNode()||payment.isNull())return null;
        require(minor(payment.path("amount"))==a.minor);
        Instant paid=Instant.parse(text(payment,"time"));require(!paid.isAfter(Instant.now().plusSeconds(5)));
        Instant anchor=Instant.parse(text(sub,"start_time"));
        long months=java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(anchor.atZone(ZoneOffset.UTC)),YearMonth.from(paid.atZone(ZoneOffset.UTC)));
        if(anchor.atZone(ZoneOffset.UTC).plusMonths(months).toInstant().isAfter(paid))months--;
        require(months>=0);
        Instant scheduledEnd=anchor.atZone(ZoneOffset.UTC).plusMonths(months+1).toInstant();
        Instant end=text(billing,"next_billing_time").isBlank()?scheduledEnd:Instant.parse(text(billing,"next_billing_time"));
        // Count from the original anchor so short months do not move the next period's start.
        Instant start=end.equals(scheduledEnd)?anchor.atZone(ZoneOffset.UTC).plusMonths(months).toInstant():end.atZone(ZoneOffset.UTC).minusMonths(1).toInstant();
        if(start.isBefore(anchor))start=anchor;
        var previous=db.queryForObject("SELECT MAX(ends_at) FROM membership_period WHERE owner_id=? AND subscription_ref=? AND ends_at<=?",Timestamp.class,a.owner,scope()+a.subscription,Timestamp.from(paid));
        if(previous!=null&&previous.toInstant().isAfter(start.minusSeconds(3*86400))&&previous.toInstant().isBefore(end))start=previous.toInstant();
        // An old payment must never fund a new period after a failed renewal.
        if(paid.isBefore(start)||!paid.isBefore(end))return null;
        var outstanding=billing.path("outstanding_balance");
        if(!outstanding.isMissingNode()&&minor(outstanding)!=0)return null;
        var page=payments.gateway().membershipTransactions(a.subscription,paid.minusSeconds(1),paid.plusSeconds(1));
        JsonNode found=null;
        for(var item:entries(page))if(Instant.parse(text(item,"time")).equals(paid)&&minor(item.path("amount_with_breakdown").path("gross_amount"))==a.minor) {
            require(found==null);found=item;
        }
        require(found!=null&&text(found,"id").matches("[A-Za-z0-9]{1,32}"));
        require(Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(text(found,"status")));
        return new Receipt(text(found,"id"),paid,start,end,text(found,"status"));
    }
    private void reconcileHistory(Attempt a,JsonNode sub) {
        var payment=sub.path("billing_info").path("last_payment");
        if(payment.isMissingNode()||payment.isNull())return;
        var anchor=Instant.parse(text(sub,"start_time")).atZone(ZoneOffset.UTC);
        Instant lastPaid=Instant.parse(text(payment,"time")),now=Instant.now();
        for(long month=0;;month++) {
            Instant start=anchor.plusMonths(month).toInstant(),end=anchor.plusMonths(month+1).toInstant();
            if(start.isAfter(lastPaid)||end.isAfter(now))break;
            // Recorded receipts are durable progress; empty or failed windows remain eligible for retry.
            if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND paid_at>=? AND paid_at<?",
                Integer.class,merchant(),environment(),a.subscription,Timestamp.from(start),Timestamp.from(end))>0)continue;
            try {
                var current=rows("id=?",a.id).get(0);
                Receipt proof=null;
                for(var item:entries(payments.gateway().membershipTransactions(a.subscription,start,end))) {
                    Instant paid=Instant.parse(text(item,"time"));
                    if(paid.isBefore(start)||!paid.isBefore(end))continue;
                    String state=text(item,"status");
                    if(!Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(state))continue;
                    require(minor(item.path("amount_with_breakdown").path("gross_amount"))==a.minor);
                    require(text(item,"id").matches("[A-Za-z0-9]{1,32}")&&proof==null);
                    proof=new Receipt(text(item,"id"),paid,start,end,state);
                }
                if(proof==null)continue;
                var receipt=proof;
                tx.executeWithoutResult(t->{
                    lock(a.owner);require(rows("id=?",a.id).get(0).revision==current.revision);
                    recordPayment(current,receipt);
                    require(db.update("UPDATE paypal_membership_checkout SET revision=revision+1 WHERE id=? AND revision=?",a.id,current.revision)==1);
                });
            } catch(RuntimeException pending) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("PayPal membership history check pending for {} at {}",a.id,start);
            }
        }
    }
    private void recordPayment(Attempt a,Receipt r) {
        var saved=db.queryForList("SELECT * FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),r.id);
        String invoice=scope()+r.id;
        if(!saved.isEmpty()) { require(a.owner.equals(saved.get(0).get("owner_id"))&&a.subscription.equals(saved.get(0).get("subscription_id")));return; }
        periods().open(a.owner,new MembershipCreditPeriods.Period(invoice,scope()+a.subscription,a.plan,r.start,r.end,a.credits,a.minor,"USD"));
        db.update("INSERT INTO paypal_membership_payment(merchant,environment,transaction_id,subscription_id,owner_id,invoice_ref,paid_at,unfunded) VALUES(?,?,?,?,?,?,?,?)",
            merchant(),environment(),r.id,a.subscription,a.owner,invoice,Timestamp.from(r.paidAt),r.unfunded());
        if(funds().installed())db.update("UPDATE paypal_membership_payment SET financial_evidence=? WHERE merchant=? AND environment=? AND transaction_id=?",new tools.jackson.databind.ObjectMapper().writeValueAsString(PayPalMembershipFunds.Evidence.initial(r.state)),merchant(),environment(),r.id);
        if(r.unfunded())periods().setStripePaymentUnfunded(a.owner,invoice,true);
    }
    private void verifySubscription(Attempt a,JsonNode sub) {
        require(a.subscription.equals(text(sub,"id"))&&a.planId.equals(text(sub,"plan_id"))&&a.id.equals(text(sub,"custom_id")));
        require(!sub.path("plan_overridden").asBoolean()&&(text(sub,"quantity").isBlank()||"1".equals(text(sub,"quantity"))));
        require(Set.of("APPROVAL_PENDING","APPROVED","ACTIVE","SUSPENDED","CANCELLED","EXPIRED").contains(text(sub,"status")));
        var plan=sub.path("plan");if(plan.isMissingNode())plan=payments.gateway().membershipPlan(a.planId);
        verifyPlan(plan,plan.has("id")?a.planId:null,a.minor);
    }
    static void verifyPlan(JsonNode plan,String expected,int amount) {
        if(expected!=null)require(expected.equals(text(plan,"id"))&&Set.of("ACTIVE","INACTIVE").contains(text(plan,"status")));
        var cycles=plan.path("billing_cycles");require(cycles.isArray()&&cycles.size()==1);
        var cycle=cycles.get(0);var frequency=cycle.path("frequency");
        require("REGULAR".equals(text(cycle,"tenure_type"))&&"MONTH".equals(text(frequency,"interval_unit"))
            &&frequency.path("interval_count").asInt()==1&&cycle.path("total_cycles").asInt(-1)==0
            &&minor(cycle.path("pricing_scheme").path("fixed_price"))==amount);
        var fee=plan.path("payment_preferences").path("setup_fee");require(fee.isMissingNode()||minor(fee)==0);
        var taxes=plan.path("taxes");
        if (!taxes.isMissingNode()&&!taxes.isNull()) {
            require(taxes.isObject() && (!taxes.has("inclusive") || taxes.path("inclusive").isBoolean() && taxes.path("inclusive").asBoolean()));
            try {
                var rate=new java.math.BigDecimal(text(taxes,"percentage"));
                require(rate.signum()>=0 && rate.compareTo(java.math.BigDecimal.valueOf(100))<=0);
            } catch (NumberFormatException invalid) { require(false); }
        }
        require(!plan.path("quantity_supported").asBoolean());
    }
    private static List<JsonNode> entries(JsonNode page) {
        require(page.path("transactions").isArray()&&page.path("total_pages").asInt(1)<=1);
        for(var link:page.path("links"))require(!"next".equals(text(link,"rel")));
        var result=new ArrayList<JsonNode>();page.path("transactions").forEach(result::add);return result;
    }
    private static JsonNode transaction(JsonNode page,String id) {return entries(page).stream().filter(t->id.equals(text(t,"id"))).findFirst().orElse(null);}
    private static int minor(JsonNode value) {require("USD".equals(text(value,"currency_code")));return new BigDecimal(text(value,"value")).movePointRight(2).intValueExact();}
    private static String text(JsonNode value,String field) { return value.path(field).asString(""); }
    private void requireNoGift(String owner) { require(new JdbcMembershipGifts(db).unexpired(owner,Instant.now()).isEmpty()); }
    private void lock(String owner) {require(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()==1);}
    private static void require(boolean value) {if(!value)throw new ResponseStatusException(HttpStatus.CONFLICT,"PayPal 订阅或付款状态需要核对，请刷新后继续");}

    private void markManual(Attempt a) {
        tx.executeWithoutResult(t->{lock(a.owner);db.update("UPDATE paypal_membership_checkout SET state='MANUAL',revision=revision+1,next_check=TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP) WHERE id=? AND revision=? AND subscription_id IS NULL",a.id,a.revision);});
    }
    void bindReviewedSubscription(String id,long revision,String remoteId,Runnable audit) {
        require(remoteId!=null && remoteId.matches("I-[A-Z0-9]{1,125}"));
        var a=rows("id=?",id).stream().findFirst().orElseThrow();
        require(a.revision==revision && a.subscription==null && Set.of("CREATING","MANUAL").contains(a.state));
        var candidate=new Attempt(a.id,a.owner,a.plan,a.planId,a.minor,a.credits,remoteId,a.state,a.cancelling,a.created,a.revision);
        verifySubscription(candidate,payments.gateway().membership(remoteId));
        tx.executeWithoutResult(t->{lock(a.owner);
            require(db.update("UPDATE paypal_membership_checkout SET subscription_id=?,state='APPROVED',revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND revision=? AND subscription_id IS NULL",remoteId,a.id,a.revision)==1);
            audit.run();
        });
    }
    void reconcileDue() {
        if(!installed()||!payments.membershipSettlementReady())return;
        for(var a:rows("next_check<=CURRENT_TIMESTAMP AND (active_owner IS NOT NULL OR created_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP)) ORDER BY next_check LIMIT 10"))try {reconcile(a);}
        catch(RuntimeException failed) {db.update("UPDATE paypal_membership_checkout SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",a.id,a.revision);}
    }
    boolean verifiedEvent(String type,String resource,String subscription) {
        if(!installed())return false;
        if(type.startsWith("CUSTOMER.DISPUTE.")) {
            if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=?",Integer.class,merchant(),environment())==0)return false;
            var dispute=payments.gateway().retrieveDispute(resource);require(resource.equals(text(dispute,"dispute_id")));
            boolean linked=false;
            for(var item:dispute.path("disputed_transactions")) {
                String sale=text(item,"seller_transaction_id");
                var saved=db.queryForList("SELECT owner_id,invoice_ref FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),sale);
                for(var row:saved) {
                    linked=true;
                    // A resolved case is not a refund. Reread the transaction and all known cases under a revision fence.
                    funds().reconcile(sale,resource);
                }
            }
            return linked;
        }
        if(type.startsWith("BILLING.SUBSCRIPTION.")||type.startsWith("PAYMENT.SALE.")) {
            String ref=type.startsWith("BILLING.")?resource:subscription;
            var found=rows("subscription_id=?",ref);
            if(found.isEmpty() && ref!=null && ref.matches("I-[A-Z0-9]{1,125}")) {
                var remote=payments.gateway().membership(ref);
                String local=text(remote,"custom_id");
                var lost=rows("id=? AND subscription_id IS NULL",local);
                if(lost.size()==1) {
                    bindReviewedSubscription(local,lost.get(0).revision,ref,()->{});
                    found=rows("id=?",local);
                }
            }
            if(found.isEmpty()) {
                for(var row:db.queryForList("SELECT subscription_id FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),resource))found.addAll(rows("subscription_id=?",row.get("subscription_id")));
            }
            for(var a:found) {
                reconcile(a);
                // Do not consume a late completed-sale notification while its receipt is still missing.
                if("PAYMENT.SALE.COMPLETED".equals(type))require(db.queryForObject(
                    "SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND owner_id=? AND transaction_id=?",
                    Integer.class,merchant(),environment(),a.subscription,a.owner,resource)==1);
            }
            return !found.isEmpty();
        }
        return false;
    }
}
