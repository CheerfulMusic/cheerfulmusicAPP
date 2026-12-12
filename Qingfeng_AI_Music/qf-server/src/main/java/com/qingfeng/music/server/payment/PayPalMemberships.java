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
    private String lastFundingTransaction="";
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(PayPalMemberships.class);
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
    private PayPalCheckoutLifecycle lifecycle() {return new PayPalCheckoutLifecycle(db,tx,payments::gateway,merchant(),environment());}
    private String merchant() { return env.getProperty("qingfeng.paypal.merchant-id",""); }
    private String environment() { return env.getProperty("qingfeng.paypal.environment","sandbox"); }
    private String scope() { return "paypal:"+merchant()+":"+environment()+":"; }
    private String planId(String plan) { return env.getProperty("qingfeng.paypal.memberships."+plan+"-plan-id",""); }
    boolean available(CreatorPrincipal owner) {
        return available(owner,false);
    }
    boolean available(CreatorPrincipal owner,boolean annual) {
        var plans=StripeMemberships.plans(annual);
        return installed() && env.getProperty("qingfeng.paypal.memberships.enabled",Boolean.class,false)
            && payments.membershipPurchasingReady(owner)
            && (!annual || periods().annualInstalled() && funds().installed() && historyInstalled())
            && plans.stream().allMatch(p->planId(p.code()).matches("P-[A-Z0-9]{1,125}"))
            && plans.stream().map(p->planId(p.code())).distinct().count()==plans.size();
    }
    private boolean checkoutPaused() { return env.getProperty("qingfeng.singer.limited", Boolean.class, false); }
    private void requireCheckoutOpen() {
        if (checkoutPaused()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "会员付款暂未开放");
    }
    private static boolean annual(String plan) { return plan!=null && plan.endsWith(MembershipCreditPeriods.Period.ANNUAL_SUFFIX); }
    private static int cycleMonths(Attempt a) { return annual(a.plan)?12:1; }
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
        result.put("annualAvailable",available(principal,true));result.put("annualPlans",StripeMemberships.plans(true));
        if(!installed())return result;
        lifecycle().enrichStatus(owner,result);
        var owned=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        if(!owned.isEmpty()) {
            Attempt a=owned.get(0);
            var control=lifecycle().control(a.id,owner);
            boolean unpaidControlled=control.merchant()&&!control.activating()&&Set.of("CREATING","MANUAL","APPROVAL_PENDING","APPROVED").contains(a.state);
            result.put("plan",a.plan);result.put("paymentMethod","paypal");
            boolean activating=control.activating()&&Set.of("CREATING","MANUAL","APPROVAL_PENDING","APPROVED").contains(a.state);
            result.put("status",a.cancelling?"cancel_requested":activating?"processing":switch(a.state){
                case "CREATING"->"creating";case "MANUAL"->"review_required";case "APPROVAL_PENDING"->"open";case "APPROVED"->"processing";
                case "ACTIVE"->"active";case "SUSPENDED"->"past_due";default->"processing";});
            result.put("canStop",!unpaidControlled&&!a.cancelling && Set.of("ACTIVE","SUSPENDED","APPROVED").contains(a.state));
            if(unpaidControlled||activating||Set.of("CREATING","APPROVAL_PENDING").contains(a.state)||a.cancelling)result.put("pendingCheckoutId",a.id);
            result.put("needsReview","MANUAL".equals(a.state));
            if(a.cancelling && !activating && "APPROVAL_PENDING".equals(a.state))
                result.put("cancellationReason","PAYPAL_APPROVAL_PENDING");
            result.put("canResumeCheckout",!checkoutPaused()&&!activating&&"APPROVAL_PENDING".equals(a.state));
            result.put("canCancelPurchase",unpaidControlled||lifecycle().installed() && !control.activating()&&Set.of("CREATING","APPROVAL_PENDING","APPROVED").contains(a.state));
            result.put("merchantActivation",control.merchant());
            result.put("canConfirmPurchase",!checkoutPaused()&&unpaidControlled&&!a.cancelling&&"APPROVED".equals(a.state));
        }
        periods().active(owner).filter(p->p.subscription().startsWith(scope())).ifPresent(p->{
            result.put("paidUntil",p.end().toString());result.put("plan",p.plan());result.put("paymentMethod","paypal");
            if(owned.isEmpty()) {
                result.put("status","active");result.put("cancelAtEnd",true);
                if(!checkoutPaused() && available(principal,p.annual()) && canSchedule(owner,p))
                    result.put("canResumeRenewal",true);
            } else if(schedule(owned.get(0).id)!=null) {
                result.put("renewalAuthorization",true);
            }
        });
        if(!result.containsKey("paidUntil")) {
            periods().nextNonOverlappingStart(owner).ifPresent(end->result.put("nextPurchaseAt",end.toString()));
            if("active".equals(result.get("status")))result.put("status","processing");
        }
        return result;
    }
    private record Schedule(String invoice,Instant start) {}
    private Schedule schedule(String id) {
        if(!MembershipChannelReservations.installed(db,"paypal_renewal_schedule"))return null;
        return db.query("SELECT prior_invoice,starts_at FROM paypal_renewal_schedule WHERE attempt_id=?",
            (r,n)->new Schedule(r.getString(1),r.getTimestamp(2).toInstant()),id).stream().findFirst().orElse(null);
    }
    private boolean canSchedule(String owner,MembershipCreditPeriods.Period period) {
        return lifecycle().installed() && MembershipChannelReservations.installed(db,"paypal_renewal_schedule")
            && period.subscription().startsWith(scope()) && period.end().isAfter(Instant.now())
            && periods().nextNonOverlappingStart(owner).filter(period.end()::equals).isPresent()
            && !rows("owner_id=? AND subscription_id=? AND state IN ('CANCELLED','EXPIRED') AND active_owner IS NULL",
                owner,period.subscription().substring(scope().length())).isEmpty();
    }
    Map<String,String> resumeRenewal(CreatorPrincipal principal,String code,String paidUntil) {
        require(paidUntil!=null && !paidUntil.isBlank());
        return create(principal,code,paidUntil);
    }
    Map<String,String> create(CreatorPrincipal principal,String code) {
        return create(principal,code,null);
    }
    private Map<String,String> create(CreatorPrincipal principal,String code,String paidUntil) {
        requireCheckoutOpen();
        String owner=user(principal);
        if(!installed()||!payments.membershipSettlementReady())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var pending=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        Attempt a;
        if(pending.isEmpty()) {
            boolean annual=annual(code);
            if(!available(principal,annual))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"PayPal 订阅尚未完成配置");
            var plan=StripeMemberships.plans(annual).stream().filter(p->p.code().equals(code)).findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST));
            String price=planId(plan.code());var quotation=payments.gateway().membershipPlan(price);
            require("ACTIVE".equals(text(quotation,"status")));verifyPlan(quotation,price,plan.priceMinor(),annual);
            requirePurchasePreferences(quotation);
            a=tx.execute(t->{
                lock(owner);requireNoGift(owner);MembershipChannelReservations.requireOtherChannelFree(db,owner,true);
                require(rows("owner_id=? AND active_owner IS NOT NULL",owner).isEmpty());
                String id=UUID.randomUUID().toString();
                if(paidUntil==null)require(periods().nextNonOverlappingStart(owner).isEmpty());
                else {
                    var current=periods().active(owner).orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT));
                    require(current.plan().equals(code) && current.end().toString().equals(paidUntil) && canSchedule(owner,current));
                    db.update("INSERT INTO paypal_renewal_schedule(attempt_id,prior_invoice,starts_at) VALUES(?,?,?)",
                        id,current.invoice(),Timestamp.from(current.end()));
                }
                db.update("INSERT INTO paypal_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,plan_id,price_minor,monthly_credits) VALUES(?,?,?,?,?,?,?,?,?)",
                    id,owner,owner,merchant(),environment(),code,price,plan.priceMinor(),plan.credits());
                lifecycle().newPurchase(id,owner);
                return rows("id=?",id).get(0);
            });
        } else { a=pending.get(0);require(a.plan.equals(code)&&!a.cancelling&&Set.of("CREATING","APPROVAL_PENDING").contains(a.state)); }
        if(paidUntil!=null) {
            var renewal=schedule(a.id);
            require(renewal!=null && renewal.start.toString().equals(paidUntil));
        }
        JsonNode remote=reconcile(a);
        // Background receipt failures may be retried, but must never authorize a different price.
        var current=rows("id=?",a.id).get(0);require(!current.cancelling);
        verifyPurchaseSubscription(current,remote);
        require("APPROVAL_PENDING".equals(text(remote,"status")));
        return Map.of("checkoutUrl",payments.gateway().membershipApproval(remote),"checkoutId",a.id);
    }
    void refresh(CreatorPrincipal principal) {
        // A membership GET never creates contracts or depends on provider availability.
        user(principal);
    }
    void checkCheckout(CreatorPrincipal principal,String id) {
        String owner=user(principal);require(installed());
        var a=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        // Explicit refresh checks the existing contract; it never creates a replacement contract.
        if(a.subscription!=null)reconcile(a);
    }
    void completeCheckout(CreatorPrincipal principal,String id) {
        if(checkoutPaused()) { checkCheckout(principal,id); return; }
        String owner=user(principal);require(installed());
        var a=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        var control=lifecycle().control(id,owner);
        if(control.cancelled())return;
        require(a.subscription!=null);
        var remote=payments.gateway().membership(a.subscription);
        if(control.merchant()&&Set.of("APPROVAL_PENDING","APPROVED").contains(text(remote,"status"))) {
            verifyPurchaseSubscription(a,remote);
            if(!lifecycle().requestCompletion(id,owner))return;
        } else verifySubscription(a,remote);
        reconcile(rows("id=?",id).get(0));
    }
    Map<String,String> resumeCheckout(CreatorPrincipal principal,String id) {
        requireCheckoutOpen();
        String owner=user(principal);require(installed());
        var a=rows("id=? AND owner_id=? AND active_owner=?",id,owner,owner).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        require(a.subscription!=null && "APPROVAL_PENDING".equals(a.state));
        require(!lifecycle().control(id,owner).cancelled());
        var remote=payments.gateway().membership(a.subscription);verifyPurchaseSubscription(a,remote);
        require("APPROVAL_PENDING".equals(text(remote,"status")));
        var last=remote.path("billing_info").path("last_payment");require(last.isMissingNode()||last.isNull());
        // Only an explicit buyer action resumes the same unapproved contract. Keep the cross-channel reservation.
        tx.executeWithoutResult(t->{lock(owner);require(db.update("UPDATE paypal_membership_checkout SET cancel_requested=FALSE,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND owner_id=? AND active_owner=? AND revision=? AND state='APPROVAL_PENDING'",a.id,owner,owner,a.revision)==1);});
        return create(principal,a.plan);
    }
    boolean cancel(CreatorPrincipal principal,String id) {
        String owner=user(principal);require(installed());
        var a=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        var control=lifecycle().control(id,owner);
        if(control.cancelled())return true;
        if(control.merchant()&&!control.activating()) {
            boolean closed=Boolean.TRUE.equals(tx.execute(t->{lock(owner);return lifecycle().cancelPurchase(id,owner,false);}));
            if(closed)return true;
        }
        tx.executeWithoutResult(t->{lock(owner);db.update("UPDATE paypal_membership_checkout SET cancel_requested=TRUE,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND owner_id=?",a.id,owner);});
        var updated=rows("id=?",a.id).get(0);
        if(lifecycle().installed()&&!control.merchant()&&updated.subscription!=null)try {
            var remote=payments.gateway().membership(updated.subscription);verifySubscription(updated,remote);
            var last=remote.path("billing_info").path("last_payment");
            if(Set.of("APPROVAL_PENDING","APPROVED").contains(text(remote,"status"))&&(last.isMissingNode()||last.isNull())) {
                boolean closed=Boolean.TRUE.equals(tx.execute(t->{lock(owner);return lifecycle().cancelPurchase(id,owner,true);}));
                if(closed)return true;
            }
        }catch(RuntimeException pending) { /* Never release an automatic contract without the provider proof. */ }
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
            if(lifecycle().control(a.id,a.owner).cancelled())return new tools.jackson.databind.ObjectMapper().createObjectNode().put("status","CANCELLED");
            if(!a.created.plusSeconds(172800).isAfter(Instant.now())) {markManual(a);return new tools.jackson.databind.ObjectMapper().createObjectNode().put("status","MANUAL");}
            requireCheckoutOpen();
            var quotation=gateway.membershipPlan(a.planId);
            require("ACTIVE".equals(text(quotation,"status")));verifyPlan(quotation,a.planId,a.minor,annual(a.plan));
            requirePurchasePreferences(quotation);
            boolean controlled=lifecycle().control(a.id,a.owner).merchant();
            String returnPage=env.getProperty("qingfeng.paypal.memberships.return-url","https://cheerfulmusic.com/recharge");
            var renewal=schedule(a.id);
            if(renewal!=null)require(controlled && renewal.start.isAfter(Instant.now()));
            JsonNode created=renewal!=null?gateway.createMembership(a.id,a.planId,returnPage,true,renewal.start)
                :controlled?gateway.createMembership(a.id,a.planId,returnPage,true):gateway.createMembership(a.id,a.planId,returnPage);
            require(text(created,"id").matches("I-[A-Z0-9]{1,125}")&&a.id.equals(text(created,"custom_id"))&&a.planId.equals(text(created,"plan_id")));
            tx.executeWithoutResult(t->{lock(a.owner);
                var current=rows("id=?",a.id).get(0);
                if(current.subscription==null)require(db.update("UPDATE paypal_membership_checkout SET subscription_id=?,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND revision=? AND subscription_id IS NULL",text(created,"id"),a.id,current.revision)==1);
                else require(current.subscription.equals(text(created,"id")));
            });
            return reconcile(rows("id=?",a.id).get(0));
        }
        JsonNode sub=gateway.membership(a.subscription);verifySubscriptionIdentity(a,sub);
        var control=lifecycle().control(a.id,a.owner);
        if(!checkoutPaused()&&control.merchant()&&control.completionRequested()&&!control.cancelled()&&!a.cancelling&&"APPROVED".equals(text(sub,"status"))) {
            verifyPurchaseSubscription(a,sub);
            if(!lifecycle().claimActivation(a.id,a.owner))return sub;
            gateway.activateMembership(a.subscription);sub=gateway.membership(a.subscription);verifySubscriptionIdentity(a,sub);
        }
        // PayPal only permits cancel on ACTIVE/SUSPENDED. Never claim that an unapproved link is revoked.
        if((a.cancelling||control.cancelled())&&Set.of("ACTIVE","SUSPENDED").contains(text(sub,"status"))) {
            try {gateway.cancelMembership(a.subscription);var observed=gateway.membership(a.subscription);verifySubscriptionIdentity(a,observed);sub=observed;}
            catch(RuntimeException pending) {log.warn("PayPal contract cancellation pending for {}",a.id);}
        }
        JsonNode finalSub=sub;
        Instant observedAt=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        tx.executeWithoutResult(t->{
            lock(a.owner);var current=rows("id=?",a.id).get(0);require(current.revision==a.revision);
            boolean closed=Set.of("CANCELLED","EXPIRED").contains(text(finalSub,"status"));
            String closeField=historyInstalled()&&closed?",closed_at=COALESCE(closed_at,CURRENT_TIMESTAMP(6))":"";
            // Cancelling renewal does not prove that the original charge was unpaid.
            // Preserve the reservation until receipt/history reconciliation below is complete.
            require(db.update("UPDATE paypal_membership_checkout SET state=?,revision=revision+1,next_check=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP)"+closeField+" WHERE id=? AND revision=?",
                text(finalSub,"status"),a.id,a.revision)==1);
        });
        // Contract cancellation is already durable. Financial reads cannot undo it or starve other receipts.
        boolean contractChecked=false,historyComplete=false;
        try {verifySubscription(a,sub);contractChecked=true;var proof=latestPayment(a,sub);if(proof!=null)book(a,proof);}
        catch(RuntimeException pending){log.warn("PayPal membership latest receipt pending for {}",a.id);}
        try {
            if(contractChecked&&!Set.of("APPROVAL_PENDING","APPROVED").contains(text(sub,"status"))) {
                var last=sub.path("billing_info").path("last_payment");
                var scheduled=schedule(a.id);
                if(scheduled!=null && scheduled.start.isAfter(observedAt) && (last.isMissingNode()||last.isNull())
                    && scheduled.start.equals(Instant.parse(text(sub,"start_time"))))historyComplete=true;
                else if(historyInstalled()&&(annual(a.plan)||last.isMissingNode()||last.isNull()))
                    historyComplete=!backfill(a,sub).isBefore(observedAt);
                else if(!annual(a.plan))reconcileMonthlyHistory(a,sub);
            }
        }
        catch(RuntimeException pending){log.warn("PayPal membership history pending for {}",a.id);}
        if(Set.of("CANCELLED","EXPIRED").contains(text(sub,"status"))&&contractChecked&&!control.cancelled())
            releaseClosedReservation(a,sub,historyComplete);
        if(!historyInstalled())checkLegacyFunding(a);
        return sub;
    }
    private void releaseClosedReservation(Attempt a,JsonNode sub,boolean historyComplete) {
        var last=sub.path("billing_info").path("last_payment");
        // An empty/eventually-consistent history page cannot erase a known last charge.
        if(!last.isMissingNode()&&!last.isNull()) {
            require(minor(last.path("amount"))==a.minor);
            var at=Timestamp.from(Instant.parse(text(last,"time")));
            if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND owner_id=? AND paid_at=?",Integer.class,
                merchant(),environment(),a.subscription,a.owner,at)!=1)return;
        } else if(!historyComplete)return;
        var outstanding=sub.path("billing_info").path("outstanding_balance");
        if(!outstanding.isMissingNode()&&minor(outstanding)!=0)return;
        tx.executeWithoutResult(t->{lock(a.owner);
            db.update("UPDATE paypal_membership_checkout SET active_owner=NULL,revision=revision+1 WHERE id=? AND revision=? AND active_owner=? AND state IN ('CANCELLED','EXPIRED')",
                a.id,a.revision+1,a.owner);
        });
    }
    private record Receipt(String id,Instant paidAt,Instant start,Instant end,String state) {boolean unfunded(){return !"COMPLETED".equals(state);}}
    private Receipt latestPayment(Attempt a,JsonNode sub) {
        var billing=sub.path("billing_info");var payment=billing.path("last_payment");
        if(payment.isMissingNode()||payment.isNull())return null;
        require(minor(payment.path("amount"))==a.minor);
        Instant paid=Instant.parse(text(payment,"time"));require(!paid.isAfter(Instant.now().plusSeconds(5)));
        Instant anchor=Instant.parse(text(sub,"start_time"));
        int cycle=cycleMonths(a);
        var base=anchor.atZone(ZoneOffset.UTC);
        long months=java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(base),YearMonth.from(paid.atZone(ZoneOffset.UTC)));
        if(base.plusMonths(months).toInstant().isAfter(paid))months--;
        require(months>=0);
        months=months/cycle*cycle;
        Instant scheduledEnd=base.plusMonths(months+cycle).toInstant();
        Instant end=text(billing,"next_billing_time").isBlank()?scheduledEnd:Instant.parse(text(billing,"next_billing_time"));
        // The provider's later renewal date cannot extend the year funded by this receipt.
        if(annual(a.plan)&&!end.equals(scheduledEnd))return null;
        Instant start=end.equals(scheduledEnd)?base.plusMonths(months).toInstant():end.atZone(ZoneOffset.UTC).minusMonths(cycle).toInstant();
        if(start.isBefore(anchor))start=anchor;
        var previous=db.queryForObject("SELECT MAX(ends_at) FROM membership_period WHERE owner_id=? AND subscription_ref=? AND ends_at<=?",Timestamp.class,a.owner,scope()+a.subscription,Timestamp.from(paid));
        if(!annual(a.plan)&&previous!=null&&previous.toInstant().isAfter(start.minusSeconds(3*86400))&&previous.toInstant().isBefore(end))start=previous.toInstant();
        // An old payment must never fund a new period after a failed renewal.
        if(paid.isBefore(start)||!paid.isBefore(end))return null;
        var outstanding=billing.path("outstanding_balance");
        if(!outstanding.isMissingNode()&&minor(outstanding)!=0)return null;
        var page=payments.gateway().membershipTransactions(a.subscription,paid.minusSeconds(1),paid.plusSeconds(1));
        JsonNode found=null;
        for(var item:entries(page))if(Instant.parse(text(item,"time")).equals(paid)&&minor(item.path("amount_with_breakdown").path("gross_amount"))==a.minor) {
            require(found==null);found=item;
        }
        require(found!=null);return receipt(found,start,end);
    }
    private Receipt receipt(JsonNode item,Instant start,Instant end) {
        String id=text(item,"id"),state=text(item,"status");Instant paid=Instant.parse(text(item,"time"));
        require(id.matches("[A-Za-z0-9]{1,32}")&&Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(state)
            &&!paid.isAfter(Instant.now().plusSeconds(5))&&!paid.isBefore(start)&&paid.isBefore(end));
        return new Receipt(id,paid,start,end,state);
    }
    private Receipt historicalReceipt(Attempt a,JsonNode sub,JsonNode item) {
        require(minor(item.path("amount_with_breakdown").path("gross_amount"))==a.minor);
        Instant paid=Instant.parse(text(item,"time")),anchor=Instant.parse(text(sub,"start_time"));
        require(!paid.isBefore(anchor));
        var base=anchor.atZone(ZoneOffset.UTC);var at=paid.atZone(ZoneOffset.UTC);
        long months=java.time.temporal.ChronoUnit.MONTHS.between(java.time.YearMonth.from(base),java.time.YearMonth.from(at));
        if(base.plusMonths(months).toInstant().isAfter(paid))months--;
        require(months>=0);
        int cycle=cycleMonths(a);months=months/cycle*cycle;
        return receipt(item,base.plusMonths(months).toInstant(),base.plusMonths(months+cycle).toInstant());
    }
    private void book(Attempt a,Receipt r) {
        book(a,r,false);
    }
    private void book(Attempt a,Receipt r,boolean monthlyHistory) {
        if(!monthlyHistory) {
            var existing=db.queryForList("SELECT owner_id,subscription_id,paid_at FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),r.id);
            if(!existing.isEmpty()){require(a.owner.equals(existing.get(0).get("owner_id"))&&a.subscription.equals(existing.get(0).get("subscription_id"))&&r.paidAt.equals(((Timestamp)existing.get(0).get("paid_at")).toInstant()));return;}
        }
        // All provider reads precede the owner lock; known disputes cannot race an initial spendable grant.
        var funding=funds();var observation=!lifecycle().control(a.id,a.owner).cancelled()&&funding.installed()?funding.initial(r.id,r.state):new PayPalMembershipFunds.Observation(PayPalMembershipFunds.Evidence.initial(r.state),r.unfunded());
        boolean refund=Boolean.TRUE.equals(tx.execute(t->{
            lock(a.owner);
            if(monthlyHistory)require(rows("id=?",a.id).get(0).revision==a.revision);
            if(lifecycle().control(a.id,a.owner).cancelled()) {
                lifecycle().queueRefund(a.id,a.owner,a.subscription,r.id,a.minor,r.paidAt);return true;
            }
            recordPayment(a,r,observation);
            if(monthlyHistory)require(db.update("UPDATE paypal_membership_checkout SET revision=revision+1 WHERE id=? AND revision=?",a.id,a.revision)==1);
            return false;
        }));
        if(refund)try {lifecycle().reconcileRefund(r.id);}catch(RuntimeException retry) {log.warn("PayPal cancelled purchase refund pending for {}",a.id);}
    }
    private void reconcileMonthlyHistory(Attempt a,JsonNode sub) {
        var payment=sub.path("billing_info").path("last_payment");
        if(payment.isMissingNode()||payment.isNull())return;
        var anchor=Instant.parse(text(sub,"start_time")).atZone(ZoneOffset.UTC);
        Instant lastPaid=Instant.parse(text(payment,"time")),now=Instant.now();
        var through=historyInstalled()?db.queryForObject("SELECT history_through FROM paypal_membership_checkout WHERE id=?",Timestamp.class,a.id):null;
        for(long month=0;;month++) {
            Instant start=anchor.plusMonths(month).toInstant(),end=anchor.plusMonths(month+1).toInstant();
            if(start.isAfter(lastPaid)||end.isAfter(now))break;
            // Progress verified by the bounded scanner is durable. A named event can still recover its exact window.
            if(through!=null&&end.isBefore(through.toInstant()))continue;
            if(db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND paid_at>=? AND paid_at<?",
                Integer.class,merchant(),environment(),a.subscription,Timestamp.from(start),Timestamp.from(end))>0)continue;
            try {
                var current=rows("id=?",a.id).get(0);
                var proof=monthlyReceipt(a,start,end);
                if(proof!=null)bookMonthly(current,proof);
            } catch(RuntimeException pending) {
                log.warn("PayPal membership history check pending for {} at {}",a.id,start);
            }
        }
    }
    private Receipt monthlyReceipt(Attempt a,Instant start,Instant end) {
        Receipt proof=null;
        for(var item:entries(payments.gateway().membershipTransactions(a.subscription,start,end))) {
            Instant paid=Instant.parse(text(item,"time"));
            if(paid.isBefore(start)||!paid.isBefore(end))continue;
            if(!Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(text(item,"status")))continue;
            require(minor(item.path("amount_with_breakdown").path("gross_amount"))==a.minor&&proof==null);
            proof=receipt(item,start,end);
        }
        return proof;
    }
    private void bookMonthly(Attempt a,Receipt receipt) {
        book(a,receipt,true);
    }
    private void checkLegacyFunding(Attempt a) {
        var funding=funds();
        for(var p:db.queryForList("SELECT transaction_id,invoice_ref,paid_at FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND paid_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP) ORDER BY paid_at DESC LIMIT 12",merchant(),environment(),a.subscription)) {
            try {
                if(funding.installed())funding.reconcile((String)p.get("transaction_id"),null);
                else {
                    var at=((Timestamp)p.get("paid_at")).toInstant();
                    var evidence=transaction(payments.gateway().membershipTransactions(a.subscription,at.minusSeconds(1),at.plusSeconds(1)),(String)p.get("transaction_id"));require(evidence!=null);
                    if(!"COMPLETED".equals(text(evidence,"status")))tx.executeWithoutResult(t->{lock(a.owner);
                        db.update("UPDATE paypal_membership_payment SET unfunded=TRUE,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),p.get("transaction_id"));
                        periods().setStripePaymentUnfunded(a.owner,(String)p.get("invoice_ref"),true);
                    });
                }
            }catch(RuntimeException pending){log.warn("PayPal membership funding check pending for {}",p.get("transaction_id"));}
        }
    }
    private void recordPayment(Attempt a,Receipt r,PayPalMembershipFunds.Observation observation) {
        var saved=db.queryForList("SELECT * FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),r.id);
        String invoice=scope()+r.id;
        if(!saved.isEmpty()) { require(a.owner.equals(saved.get(0).get("owner_id"))&&a.subscription.equals(saved.get(0).get("subscription_id"))&&r.paidAt.equals(((Timestamp)saved.get(0).get("paid_at")).toInstant()));return; }
        periods().open(a.owner,new MembershipCreditPeriods.Period(invoice,scope()+a.subscription,a.plan,r.start,r.end,a.credits,a.minor,"USD"));
        db.update("INSERT INTO paypal_membership_payment(merchant,environment,transaction_id,subscription_id,owner_id,invoice_ref,paid_at,unfunded) VALUES(?,?,?,?,?,?,?,?)",
            merchant(),environment(),r.id,a.subscription,a.owner,invoice,Timestamp.from(r.paidAt),observation.unfunded());
        if(funds().installed())db.update("UPDATE paypal_membership_payment SET financial_evidence=? WHERE merchant=? AND environment=? AND transaction_id=?",new tools.jackson.databind.ObjectMapper().writeValueAsString(observation.evidence()),merchant(),environment(),r.id);
        if(observation.unfunded())periods().setStripePaymentUnfunded(a.owner,invoice,true);
    }
    private void verifySubscriptionIdentity(Attempt a,JsonNode sub) {
        require(a.subscription.equals(text(sub,"id"))&&a.planId.equals(text(sub,"plan_id"))&&a.id.equals(text(sub,"custom_id")));
        require(!sub.path("plan_overridden").asBoolean()&&(text(sub,"quantity").isBlank()||"1".equals(text(sub,"quantity"))));
        require(Set.of("APPROVAL_PENDING","APPROVED","ACTIVE","SUSPENDED","CANCELLED","EXPIRED").contains(text(sub,"status")));
    }
    private void verifySubscription(Attempt a,JsonNode sub) {
        verifySubscriptionIdentity(a,sub);
        var plan=sub.path("plan");if(plan.isMissingNode())plan=payments.gateway().membershipPlan(a.planId);
        verifyPlan(plan,plan.has("id")?a.planId:null,a.minor,annual(a.plan));
    }
    /** New-charge policy must not prevent settling an already verified paid receipt or cancelling renewal. */
    private void verifyPurchaseSubscription(Attempt a,JsonNode sub) {
        verifySubscription(a,sub);
        var renewal=schedule(a.id);
        if(renewal!=null) {
            require(renewal.start.isAfter(Instant.now()) && renewal.start.equals(Instant.parse(text(sub,"start_time"))));
            var prior=periods().active(a.owner);
            require(prior.filter(p->p.invoice().equals(renewal.invoice) && p.end().equals(renewal.start)
                && p.plan().equals(a.plan) && canSchedule(a.owner,p)).isPresent());
        }
        var current=payments.gateway().membershipPlan(a.planId);
        verifyPlan(current,a.planId,a.minor,annual(a.plan));
        requirePurchasePreferences(current);
        // An inline snapshot may omit inherited preferences; any explicit preferences must also be safe.
        if(sub.path("plan").has("payment_preferences"))requirePurchasePreferences(sub.path("plan"));
    }
    private static void requirePurchasePreferences(JsonNode plan) {
        var preferences=plan.path("payment_preferences");
        var outstanding=preferences.path("auto_bill_outstanding");
        var threshold=preferences.path("payment_failure_threshold");
        // PayPal defaults omitted values to outstanding billing enabled and a zero failure threshold.
        if(!outstanding.isBoolean()||outstanding.asBoolean()||!threshold.isIntegralNumber()||!"1".equals(threshold.toString())) {
            log.warn("PayPal membership purchase blocked: unsupported payment preferences");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"PayPal 订阅付款配置需核对，请选择其他方式或稍后重试");
        }
    }
    static void verifyPlan(JsonNode plan,String expected,int amount) {
        verifyPlan(plan,expected,amount,false);
    }
    static void verifyPlan(JsonNode plan,String expected,int amount,boolean annual) {
        if(expected!=null)require(expected.equals(text(plan,"id"))&&Set.of("ACTIVE","INACTIVE").contains(text(plan,"status")));
        var cycles=plan.path("billing_cycles");require(cycles.isArray()&&cycles.size()==1);
        var cycle=cycles.get(0);var frequency=cycle.path("frequency");
        require("REGULAR".equals(text(cycle,"tenure_type"))&&(annual?"YEAR":"MONTH").equals(text(frequency,"interval_unit"))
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
        require(page.path("transactions").isArray()&&page.path("transactions").size()<=100&&page.path("total_pages").asInt(1)>=0&&page.path("total_pages").asInt(1)<=1);
        if(page.has("total_items"))require(page.path("total_items").isIntegralNumber()&&page.path("total_items").asLong(-1)==page.path("transactions").size());
        for(var link:page.path("links"))require(!"next".equals(text(link,"rel")));
        var result=new ArrayList<JsonNode>();page.path("transactions").forEach(result::add);return result;
    }
    private static JsonNode transaction(JsonNode page,String id) {return entries(page).stream().filter(t->id.equals(text(t,"id"))).findFirst().orElse(null);}
    private boolean historyInstalled() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(var r=c.getMetaData().getColumns(c.getCatalog(),null,"paypal_membership_checkout","history_through")){return r.next();}}));
    }
    private Instant backfill(Attempt a,JsonNode sub) {
        Instant now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),anchor=Instant.parse(text(sub,"start_time"));
        // A yearly payment can remain active after the monthly channel's 180-day lookback.
        Instant cutoff=lifecycle().control(a.id,a.owner).cancelled()?anchor:now.minusSeconds((annual(a.plan)?550:180)*86400L);if(anchor.isAfter(cutoff))cutoff=anchor;
        Timestamp cursor=db.queryForObject("SELECT history_through FROM paypal_membership_checkout WHERE id=?",Timestamp.class,a.id);
        Instant from=cursor==null?cutoff:cursor.toInstant().minusSeconds(1);
        if(cursor!=null&&from.isAfter(now.minusSeconds(30*86400L)))from=now.minusSeconds(30*86400L);
        if(from.isBefore(cutoff))from=cutoff;
        if(!from.isBefore(now))return now;
        Instant to=from.plusSeconds(30*86400L);if(to.isAfter(now))to=now;
        var items=entries(payments.gateway().membershipTransactions(a.subscription,from,to));
        var ids=new HashSet<String>();
        items.sort(Comparator.comparing(i->Instant.parse(text(i,"time"))));
        for(var item:items) {
            String id=text(item,"id"),state=text(item,"status");Instant at=Instant.parse(text(item,"time"));
            require(ids.add(id)&&!at.isBefore(from)&&!at.isAfter(to));
            if(Set.of("DECLINED","FAILED","CANCELLED").contains(state))continue;
            book(a,historicalReceipt(a,sub,item));
        }
        Instant through=to;
        tx.executeWithoutResult(t->{lock(a.owner);db.update("UPDATE paypal_membership_checkout SET history_through=? WHERE id=? AND ((history_through=?) OR (history_through IS NULL AND ? IS NULL))",Timestamp.from(through),a.id,cursor,cursor);});
        return through;
    }
    private void bookSaleEvent(Attempt a,String sale) {
        var existing=db.queryForList("SELECT owner_id,subscription_id FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),sale);
        if(!existing.isEmpty()) {
            require(a.owner.equals(existing.get(0).get("owner_id"))&&a.subscription.equals(existing.get(0).get("subscription_id")));
            if(funds().installed())funds().reconcile(sale,null);return;
        }
        var current=rows("id=?",a.id).get(0);
        require(a.owner.equals(current.owner)&&a.subscription.equals(current.subscription));
        var original=payments.gateway().membershipSale(sale);
        require(sale.equals(text(original,"id"))&&a.subscription.equals(text(original,"billing_agreement_id"))
            &&"USD".equals(text(original.path("amount"),"currency"))&&new BigDecimal(text(original.path("amount"),"total")).movePointRight(2).intValueExact()==a.minor);
        String nativeState=text(original,"state").toUpperCase(Locale.ROOT);require(Set.of("COMPLETED","REFUNDED","PARTIALLY_REFUNDED","REVERSED").contains(nativeState));
        Instant at=Instant.parse(text(original,"create_time"));
        var item=transaction(payments.gateway().membershipTransactions(a.subscription,at.minusSeconds(1),at.plusSeconds(1)),sale);require(item!=null&&at.equals(Instant.parse(text(item,"time"))));
        var sub=payments.gateway().membership(a.subscription);verifySubscription(a,sub);
        var receipt=historicalReceipt(a,sub,item);
        if(!annual(a.plan)) {
            var proof=monthlyReceipt(a,receipt.start,receipt.end);
            require(proof!=null&&proof.id.equals(sale)&&proof.paidAt.equals(at));
            receipt=proof;
        }
        if(!"COMPLETED".equals(nativeState)&&!receipt.unfunded())receipt=new Receipt(receipt.id,receipt.paidAt,receipt.start,receipt.end,nativeState);
        if(annual(a.plan))book(a,receipt);else bookMonthly(current,receipt);
    }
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
        String closed=historyInstalled()?" OR closed_at>TIMESTAMPADD(DAY,CASE WHEN plan_code LIKE '%-annual' THEN -550 ELSE -180 END,CURRENT_TIMESTAMP)":"";
        if(lifecycle().installed())closed+=" OR "+lifecycle().cancelledAttemptCondition();
        String linked=checkoutPaused()?"subscription_id IS NOT NULL AND ":"";
        for(var a:rows(linked+"next_check<=CURRENT_TIMESTAMP AND (active_owner IS NOT NULL OR created_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP)"+closed+") ORDER BY next_check LIMIT 10"))try {reconcile(a);}
        catch(RuntimeException failed) {db.update("UPDATE paypal_membership_checkout SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",a.id,a.revision);}
        reconcileFunding();
        lifecycle().reconcileRefunds();
    }
    private void reconcileFunding() {
        var found=db.queryForList("SELECT f.transaction_id,f.owner_id,f.invoice_ref,f.subscription_id,f.paid_at FROM paypal_membership_payment f JOIN membership_period p ON p.invoice_ref=f.invoice_ref AND p.owner_id=f.owner_id WHERE f.merchant=? AND f.environment=? AND f.transaction_id>? AND p.ends_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP) ORDER BY f.transaction_id LIMIT 10",merchant(),environment(),lastFundingTransaction);
        var funding=funds();
        for(var p:found) {
            lastFundingTransaction=(String)p.get("transaction_id");
            try {
                if(funding.installed())funding.reconcile(lastFundingTransaction,null);
                else {
                    var at=((Timestamp)p.get("paid_at")).toInstant();var nativeTx=transaction(payments.gateway().membershipTransactions((String)p.get("subscription_id"),at.minusSeconds(1),at.plusSeconds(1)),lastFundingTransaction);require(nativeTx!=null);
                    if(!"COMPLETED".equals(text(nativeTx,"status")))tx.executeWithoutResult(t->{lock((String)p.get("owner_id"));db.update("UPDATE paypal_membership_payment SET unfunded=TRUE WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),p.get("transaction_id"));periods().setStripePaymentUnfunded((String)p.get("owner_id"),(String)p.get("invoice_ref"),true);});
                }
            }catch(RuntimeException pending){log.warn("PayPal membership funding pending for {}",p.get("transaction_id"));}
        }
        if(found.size()<10)lastFundingTransaction="";
    }
    boolean verifiedEvent(String type,String resource,String subscription) {
        return verifiedEvent(type,resource,subscription,"");
    }
    boolean verifiedEvent(String type,String resource,String subscription,String saleHint) {
        if(!installed())return false;
        if("PAYMENT.SALE.REFUNDED".equals(type))return verifiedRefund(resource,subscription,saleHint);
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
                if("PAYMENT.SALE.COMPLETED".equals(type)) {
                    if(historyInstalled())bookSaleEvent(a,resource);
                    // A cancelled purchase records a refund intent instead of opening a paid period.
                    boolean recorded=db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment WHERE merchant=? AND environment=? AND subscription_id=? AND owner_id=? AND transaction_id=?",Integer.class,merchant(),environment(),a.subscription,a.owner,resource)==1;
                    if(!recorded&&lifecycle().control(a.id,a.owner).cancelled())recorded=db.queryForObject("SELECT COUNT(*) FROM paypal_checkout_refund WHERE merchant=? AND environment=? AND attempt_id=? AND subscription_id=? AND owner_id=? AND transaction_id=?",Integer.class,merchant(),environment(),a.id,a.subscription,a.owner,resource)==1;
                    require(recorded);
                } else if(type.startsWith("PAYMENT.SALE.")&&!db.queryForList("SELECT transaction_id FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),resource).isEmpty()&&funds().installed())funds().reconcile(resource,null);
            }
            return !found.isEmpty();
        }
        return false;
    }
    private boolean verifiedRefund(String resource,String subscription,String saleHint) {
        if((saleHint==null||saleHint.isBlank())&&lifecycle().observeLegacyRefundEvent(resource,subscription))return true;
        // Compatibility for already queued events whose resource was the original sale.
        var legacy=db.queryForList("SELECT subscription_id FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),resource);
        if((saleHint==null||saleHint.isBlank())&&!legacy.isEmpty()) {
            require(subscription==null||subscription.isBlank()||subscription.equals(legacy.get(0).get("subscription_id")));
            funds().reconcile(resource,null);
            var evidence=db.queryForObject("SELECT financial_evidence FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",String.class,merchant(),environment(),resource);
            require(new tools.jackson.databind.ObjectMapper().readTree(evidence).path("refund").asBoolean());
            return true;
        }
        var gateway=payments.gateway();var refund=gateway.membershipRefund(resource);
        require(refund!=null&&resource.equals(text(refund,"id"))&&"completed".equals(text(refund,"state")));
        String sale=text(refund,"sale_id");require(sale.matches("[A-Za-z0-9]{1,32}"));
        require(saleHint==null||saleHint.isBlank()||sale.equals(saleHint));
        var original=gateway.membershipSale(sale);require(original!=null&&sale.equals(text(original,"id")));
        String ref=text(original,"billing_agreement_id");require(ref.matches("I-[A-Z0-9]{1,125}"));
        require(subscription==null||subscription.isBlank()||subscription.equals(ref));
        var found=rows("subscription_id=?",ref);
        if(found.isEmpty()) {
            var remote=gateway.membership(ref);var lost=rows("id=? AND subscription_id IS NULL",text(remote,"custom_id"));
            require(lost.size()==1);bindReviewedSubscription(lost.get(0).id,lost.get(0).revision,ref,()->{});
            found=rows("subscription_id=?",ref);
        }
        require(found.size()==1);var a=found.get(0);
        require("USD".equals(text(original.path("amount"),"currency"))&&new BigDecimal(text(original.path("amount"),"total")).movePointRight(2).intValueExact()==a.minor);
        long refundMinor=nativeRefundMinor(refund);require(refundMinor>0&&refundMinor<=a.minor);
        if(lifecycle().observeRefundEvent(sale,refund,original))return true;
        if(db.queryForList("SELECT transaction_id FROM paypal_membership_payment WHERE merchant=? AND environment=? AND transaction_id=?",merchant(),environment(),sale).isEmpty()) {
            // A refund may arrive before the completed-sale webhook. Never create spendable credits first.
            Instant at=Instant.parse(text(original,"create_time"));
            var item=transaction(gateway.membershipTransactions(ref,at.minusSeconds(1),at.plusSeconds(1)),sale);require(item!=null);
            var remote=gateway.membership(ref);verifySubscription(a,remote);var receipt=historicalReceipt(a,remote,item);
            require(at.equals(receipt.paidAt));book(a,new Receipt(receipt.id,receipt.paidAt,receipt.start,receipt.end,"REFUNDED"));
        }
        if(lifecycle().observeRefundEvent(sale,refund,original))return true;
        funds().confirmRefund(sale,refund,original);
        return true;
    }
    private static long nativeRefundMinor(JsonNode refund) {
        require("USD".equals(text(refund.path("amount"),"currency")));
        return new BigDecimal(text(refund.path("amount"),"total")).movePointRight(2).longValueExact();
    }
}
