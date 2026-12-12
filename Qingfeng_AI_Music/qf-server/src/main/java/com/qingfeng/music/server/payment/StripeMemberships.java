package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@Service
@Profile({"mysql","test"})
final class StripeMemberships {
    private static final String CANCEL_REQUESTED="cancel_requested";
    private static final String RENEWAL_RESUME_PENDING="renewal_resume_pending";
    record Plan(String code, int priceMinor, int credits) {}
    static final List<Plan> PLANS = List.of(new Plan("basic",990,100), new Plan("standard",2590,300),
            new Plan("premium",4990,700));
    private static final List<Plan> ANNUAL_PLANS = PLANS.stream()
            .map(plan -> new Plan(plan.code() + Period.ANNUAL_SUFFIX, plan.priceMinor() * 12 * 80 / 100, plan.credits()))
            .toList();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StripeCheckoutGateway gateway;
    private final CreditsLedger ledger;
    private final Environment env;
    private void requireCheckoutOpen() {
        if(env.getProperty("qingfeng.singer.limited", Boolean.class, false))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "会员付款暂未开放");
    }
    private final com.qingfeng.music.infrastructure.persistence.credits.JdbcMembershipGifts gifts;
    @Value("${qingfeng.stripe.memberships.enabled:false}") private boolean selling;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StripeMemberships.class);
    private static final int MEMBERSHIP_BACKFILL_PAGE = 10;
    private String lastBackfillInvoice = "";
    private String lastFinancialInvoice = "";
    private record PricingCheck(String fingerprint,boolean ready,String reason,long until) {}
    private final Map<Boolean,PricingCheck> pricing = new ConcurrentHashMap<>();
    private StripeCheckoutRequests requests() { return new StripeCheckoutRequests(db,gateway); }
    private String lastPendingInvoice = "";
    private String lastReceiptCheck = "";

    StripeMemberships(JdbcTemplate db, TransactionTemplate tx, StripeCheckoutGateway gateway,
                      CreditsLedger ledger, Environment env) {
        this.db=db; this.tx=tx; this.gateway=gateway; this.ledger=ledger; this.env=env;
        this.gifts=new com.qingfeng.music.infrastructure.persistence.credits.JdbcMembershipGifts(db);
    }

    private String price(Plan plan) {
        return env.getProperty("qingfeng.stripe.memberships."+plan.code()+"-price-id","");
    }
    static List<Plan> plans(boolean annual) {
        return annual ? ANNUAL_PLANS : PLANS;
    }
    private boolean available(boolean annual) {
        var plans = plans(annual);
        return selling && plans.stream().allMatch(plan -> price(plan).matches("price_[A-Za-z0-9]+"))
                && plans.stream().map(this::price).distinct().count()==plans.size()
                && (!annual || financialTrackingInstalled()
                    && ((JdbcFencedCreditsLedger) ledger).membershipPeriods().annualInstalled());
    }

    private String pricingFingerprint(boolean annual) {
        return gateway.merchantId()+":"+gateway.environment()+":"+plans(annual).stream().map(this::price).toList();
    }
    private Map<String,Object> pricingStatus(boolean annual) {
        if(!available(annual))return Map.of("ready",false,"needsCheck",false,"reason","SALES_DISABLED");
        if(!requests().installed())return Map.of("ready",false,"needsCheck",false,"reason","CHECKOUT_UPDATING");
        var checked=pricing.get(annual);
        boolean fresh=checked!=null && checked.fingerprint.equals(pricingFingerprint(annual)) && checked.until>System.nanoTime();
        return Map.of("ready",fresh&&checked.ready,"needsCheck",!fresh,"reason",fresh?checked.reason:"PRICING_UNCONFIRMED");
    }
    private void verifyPrice(Plan plan,JsonNode quote) {
        MembershipPricing.requireInclusivePrice(quote);
        String interval = plan.code().endsWith(Period.ANNUAL_SUFFIX) ? "year" : "month";
        check(price(plan).equals(str(quote,"id")) && quote.path("active").asBoolean()
            && quote.path("livemode").isBoolean() && quote.path("livemode").asBoolean()==gateway.isLive()
            && "usd".equals(str(quote,"currency")) && quote.path("unit_amount").asLong(-1)==plan.priceMinor
            && interval.equals(str(quote.path("recurring"),"interval"))
            && "licensed".equals(str(quote.path("recurring"),"usage_type")) && quote.path("recurring").path("interval_count").asInt()==1);
    }
    private synchronized void refreshPricing(boolean annual) {
        if(!available(annual)||!requests().installed())return;
        String fingerprint=pricingFingerprint(annual);
        var checked = pricing.get(annual);
        if(checked!=null && checked.fingerprint.equals(fingerprint) && checked.until>System.nanoTime())return;
        boolean ready=false;String reason="PRICING_UNAVAILABLE";
        try { for(var plan:plans(annual))verifyPrice(plan,gateway.membershipPrice(price(plan)));ready=true;reason=""; }
        catch(RuntimeException unavailable) { /* Purchase readiness never controls paid rights or historical reconciliation. */ }
        pricing.put(annual,new PricingCheck(fingerprint,ready,reason,System.nanoTime()+java.time.Duration.ofSeconds(60).toNanos()));
    }
    void checkPricing(CreatorPrincipal principal,boolean allowSale) {
        checkPricing(principal,allowSale,false);
    }
    void checkPricing(CreatorPrincipal principal,boolean allowSale,boolean annual) {
        user(principal);if(allowSale&&installed())refreshPricing(annual);
    }

    boolean financialTrackingInstalled() {
        return ledger instanceof JdbcFencedCreditsLedger fenced && fenced.hasMembershipPeriods()
                && fenced.membershipPeriods().funding().installed();
    }

    private StripeMembershipPayments payments() {
        return new StripeMembershipPayments(db, tx, ((JdbcFencedCreditsLedger)ledger).membershipPeriods(),
                gateway.merchantId(), gateway.environment());
    }

    StripeMembershipUpgrades upgrades() {
        return new StripeMembershipUpgrades(db,tx,gateway,(JdbcFencedCreditsLedger)ledger,env);
    }

    private MembershipPaymentMethods methods() { return new MembershipPaymentMethods(db,env,gateway); }

    Map<String,Object> cancelUpgrade(CreatorPrincipal principal,String id,String period) {
        String owner=user(principal);
        if(!installed())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return upgrades().cancel(owner,id,period);
    }

    Map<String,Object> upgrade(CreatorPrincipal principal, String plan, String periodRef, String fromPlan) {
        return upgrade(principal,plan,periodRef,fromPlan,null,false);
    }
    Map<String,Object> upgrade(CreatorPrincipal principal, String plan, String periodRef, String fromPlan, Long approved, boolean quoteOnly) {
        String owner=user(principal);
        requireNoGift(owner);
        if (!installed() || !available(false)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return upgrades().start(owner,plan,periodRef,fromPlan,approved,quoteOnly);
    }
    private String user(CreatorPrincipal principal) {
        if (principal == null || principal.id() == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String owner=principal.id();
        Integer count=db.queryForObject("""
            SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?)
                 + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)
                 + (SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)
            """,Integer.class,owner,owner,owner);
        if (count==null || count==0) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请先登录会员账号");
        return owner;
    }
    private static void check(boolean condition) {
        if (!condition) throw new IllegalStateException("Stripe membership evidence mismatch");
    }
    private void requireNoGift(String owner) {
        if(!gifts.unexpired(owner,Instant.now()).isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"当前有赠送会员权益，请在到期后再开通自动续费会员");
    }
    static String str(JsonNode obj,String key) { return obj.path(key).asString(""); }
    private static String attempt(JsonNode object) {
        return str(object.path("metadata"),"qf_membership");
    }
    static boolean isMembershipEvent(String kind,JsonNode obj) {
        return switch (kind) {
            case "invoice.paid","invoice.payment_failed","invoice.payment_action_required" ->
                !attempt(obj.path("parent").path("subscription_details")).isBlank();
            case "customer.subscription.updated","customer.subscription.deleted" -> !attempt(obj).isBlank();
            case "checkout.session.completed","checkout.session.expired" ->
                "subscription".equals(str(obj,"mode")) && !attempt(obj).isBlank();
            default -> false;
        };
    }
    private record Attempt(String id,String owner,String plan,String price,long amount,long credits,
                           String session,String subscription,String customer,String state,boolean stopping,
                           long created,String cursor,long revision,String method) {}
    private List<Attempt> rows(String where,Object... args) {
        var params = new ArrayList<Object>(List.of(gateway.merchantId(),gateway.environment()));
        params.addAll(Arrays.asList(args));
        boolean methodColumn=methods().installed();
        return db.query("SELECT * FROM stripe_membership_checkout WHERE merchant=? AND environment=? AND "+where,
                (r,n)->new Attempt(r.getString("id"),r.getString("owner_id"),r.getString("plan_code"),
                r.getString("price_id"),r.getLong("price_minor"),r.getLong("monthly_credits"),
                r.getString("session_id"),r.getString("subscription_id"),r.getString("customer_id"),
                r.getString("status"),r.getBoolean("cancel_at_end"),r.getTimestamp("created_at").toInstant().getEpochSecond(),
                r.getString("scan_cursor"),r.getLong("revision"),methodColumn?r.getString("payment_method"):"card"),params.toArray());
    }
    private boolean installed() {
        return ledger instanceof JdbcFencedCreditsLedger && gateway.configured()
                && Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c -> {
                    try (var tables=c.getMetaData().getTables(c.getCatalog(), null, "stripe_membership_checkout", new String[]{"TABLE"})) {
                        return tables.next();
                    }
                }));
    }
    Map<String,Object> status(CreatorPrincipal principal,boolean allowSale) {
        String owner=user(principal);
        var view=new LinkedHashMap<String,Object>();
        var now=Instant.now();
        var gift=gifts.summary(owner,now);
        gift.ifPresent(value->view.put("gift",value));
        if (!installed()) {
            view.put("available",false);
            var until=gifts.effectiveUntil(owner,now,null);
            if(until!=null)view.put("paidUntil",until.toString());
            return view;
        }
        var readiness=pricingStatus(false);
        var annualReadiness=pricingStatus(true);
        boolean ready=Boolean.TRUE.equals(readiness.get("ready"));
        view.put("pricing",readiness);
        view.put("available",allowSale && ready);
        view.put("plans",PLANS);
        view.put("annualPricing",annualReadiness);
        view.put("annualAvailable",allowSale && Boolean.TRUE.equals(annualReadiness.get("ready")));
        view.put("annualPlans",ANNUAL_PLANS);
        var options = methods().describe();
        view.put("paymentMethods",paymentOptions(options,readiness,false));
        view.put("annualPaymentMethods",paymentOptions(options,annualReadiness,true));
        rows("active_owner=?",owner).stream().findFirst().ifPresent(a->{
            boolean closed=Set.of("canceled","incomplete_expired").contains(a.state);
            view.put("plan",a.plan); view.put("status",closed?"processing":a.state); view.put("cancelAtEnd",a.stopping||closed);
            view.put("paymentMethod",a.method);
            view.put("canStop",a.subscription!=null && !a.stopping && !closed && !RENEWAL_RESUME_PENDING.equals(a.state));
            if (a.subscription==null && Set.of("creating","open",CANCEL_REQUESTED).contains(a.state))
                view.put("pendingCheckoutId",a.id);
        });
        var periods = ((JdbcFencedCreditsLedger)ledger).membershipPeriods();
        view.put("upgrade", upgrades().status(owner,allowSale && ready
            && !view.containsKey("gift")));
        var activePeriod = periods.active(owner);
        if(allowSale)rows("active_owner=? AND status='active' AND cancel_at_end=TRUE",owner).stream().findFirst()
            .filter(a->activePeriod.filter(p->ownsPaidPeriod(a,p)).isPresent() && !renewalConflicts(owner))
            .ifPresent(a->view.put("canResumeRenewal",true));
        activePeriod.ifPresent(period -> view.put("paidUntil",period.end().toString()));
        activePeriod.ifPresent(period -> view.put("plan",upgrades().currentPlan(owner,period)));
        if (activePeriod.isEmpty()) periods.nextNonOverlappingStart(owner).ifPresent(
                start -> view.put("nextPurchaseAt", start.toString()));
        var until=gifts.effectiveUntil(owner,now,view.containsKey("paidUntil")?Instant.parse((String)view.get("paidUntil")):null);
        if(until!=null)view.put("paidUntil",until.toString());
        return view;
    }

    private List<Map<String,Object>> paymentOptions(List<Map<String,Object>> methods, Map<String,Object> readiness, boolean annual) {
        boolean ready = Boolean.TRUE.equals(readiness.get("ready"));
        return methods.stream().filter(method -> !annual || !"paypal".equals(method.get("id"))).<Map<String,Object>>map(method -> {
            var option = new LinkedHashMap<String,Object>(method);
            option.put("enabled",ready && Boolean.TRUE.equals(method.get("enabled")));
            if (!ready) option.put("reason",readiness.get("reason"));
            return option;
        }).toList();
    }

    Map<String,String> create(CreatorPrincipal principal,String code) {
        return create(principal,code,"card");
    }

    Map<String,String> create(CreatorPrincipal principal,String code,String suppliedMethod) {
        return create(principal,code,suppliedMethod,true);
    }

    Map<String,String> create(CreatorPrincipal principal,String code,String suppliedMethod,boolean allowNewPurchase) {
        requireCheckoutOpen();
        String owner=user(principal);
        requireNoGift(owner);
        boolean annual = code != null && code.endsWith(Period.ANNUAL_SUFFIX);
        if (!installed()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        String method=suppliedMethod==null?"card":suppliedMethod;
        if (!List.of("card","apple_pay","paypal").contains(method))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"不支持的订阅付款方式");
        var saved=rows("active_owner=?",owner);
        if(!saved.isEmpty())return resumeCheckout(resumableCheckout(saved.get(0),code,method));
        if (!allowNewPurchase) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!available(annual)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        // A paused wallet gate blocks new purchases, while an already saved session can still be resumed.
        if (rows("active_owner=?",owner).isEmpty()) {
            if("paypal".equals(method))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"PayPal 订阅请使用 PayPal 直连付款入口");
            methods().require(method);
        }
        Plan plan=plans(annual).stream().filter(p->p.code.equals(code)).findFirst().orElseThrow(
                ()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown membership plan"));
        String priceId=price(plan);
        try { verifyPrice(plan,gateway.membershipPrice(priceId)); }
        catch(RuntimeException unavailable) {
            pricing.put(annual,new PricingCheck(pricingFingerprint(annual),false,"PRICING_UNAVAILABLE",
                    System.nanoTime()+java.time.Duration.ofSeconds(60).toNanos()));
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"该付款方式暂未开放，请选择其他方式或稍后重试");
        }
        requests().requireInstalled();
        Attempt a=tx.execute(t->{
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner);
            MembershipChannelReservations.requireOtherChannelFree(db,owner,false);
            requireNoGift(owner);
            var existing=rows("active_owner=?",owner);
            if (!existing.isEmpty()) {
                return resumableCheckout(existing.get(0),code,method);
            }
            if (!allowNewPurchase) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            var calendarEnd = ((JdbcFencedCreditsLedger)ledger).membershipPeriods().nextNonOverlappingStart(owner);
            if (calendarEnd.isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT,"A new membership period can start after " + calendarEnd.get());
            String id=UUID.randomUUID().toString();
            db.update("""
                INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,
                  price_id,price_minor,monthly_credits) VALUES(?,?,?,?,?,?,?,?,?)
                """,id,owner,owner,gateway.merchantId(),gateway.environment(),code,priceId,plan.priceMinor,plan.credits);
            if (methods().installed()) db.update("UPDATE stripe_membership_checkout SET payment_method=? WHERE id=?",method,id);
            var reserved=rows("id=?",id).get(0);
            requests().save(StripeCheckoutRequests.MEMBERSHIP,id,gateway.membershipRequest(id,priceId,reserved.created+7200,method));
            return reserved;
        });
        return resumeCheckout(a);
    }

    private Attempt resumableCheckout(Attempt a,String code,String method) {
        if(!a.plan.equals(code)||!a.method.equals(method)||a.subscription!=null||!Set.of("creating","open").contains(a.state))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Membership checkout already exists");
        return a;
    }

    private Map<String,String> resumeCheckout(Attempt a) {
        JsonNode session;
        if (a.session!=null) session=gateway.retrieveSession(a.session);
        else {
            if (Instant.now().getEpochSecond()>a.created+4800)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Checkout is being reconciled");
            session=createSavedCheckout(a);
        }
        applySession(a,session);
        Attempt current=rows("id=?",a.id).get(0);
        if (CANCEL_REQUESTED.equals(current.state) && current.session==null)
            applySession(current,session); // Retain a late creation response for the pending cancellation.
        if (!"open".equals(str(session,"status")) || !"open".equals(current.state) || !str(session,"id").equals(current.session))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Refresh membership status");
        return Map.of("checkoutUrl",str(session,"url"));
    }

    private JsonNode createSavedCheckout(Attempt a) {
        var snapshot=requests().find(StripeCheckoutRequests.MEMBERSHIP,a.id);
        if(snapshot!=null)return gateway.frozenCheckout(StripeCheckoutRequests.MEMBERSHIP,a.id,snapshot);
        // No reconstruction from mutable Price metadata when a historical POST may already exist.
        throw new ResponseStatusException(HttpStatus.CONFLICT,"原订单创建结果需核对，请勿重复下单 / The original checkout needs verification");
    }

    private void verifySessionIdentity(Attempt a, JsonNode session) {
        if (!"card".equals(a.method)) {
            var methodTypes=session.path("payment_method_types");
            check(a.method.equals(str(session.path("metadata"),"qf_payment_method"))
                && methodTypes.isArray() && methodTypes.size()==1
                && ("paypal".equals(a.method)?"paypal":"card").equals(methodTypes.get(0).asString("")));
        }
        String id=str(session,"id");
        check(id.startsWith("cs_") && (a.session==null || a.session.equals(id))
            && a.id.equals(attempt(session)) && a.id.equals(str(session,"client_reference_id"))
            && "subscription".equals(str(session,"mode")) && session.path("livemode").isBoolean()
            && session.path("livemode").asBoolean()==gateway.isLive());
    }

    private void applySession(Attempt a, JsonNode session) {
        verifySessionIdentity(a,session);
        String id=str(session,"id"), subscription=str(session,"subscription"), customer=str(session,"customer");
        String state=str(session,"status");
        boolean complete="complete".equals(state), expired="expired".equals(state);
        check(complete || expired || "open".equals(state));
        if (complete) check(subscription.startsWith("sub_") && customer.startsWith("cus_"));
        if (expired) check(unpaidCheckout(session));
        String nextState=complete?"processing":state;
        if ("open".equals(state) && CANCEL_REQUESTED.equals(a.state)) nextState=CANCEL_REQUESTED;
        db.update("""
            UPDATE stripe_membership_checkout SET session_id=?,subscription_id=?,customer_id=?,status=?,
              active_owner=?,scan_cursor=NULL,revision=revision+1,next_check=CURRENT_TIMESTAMP
            WHERE id=? AND revision=? AND active_owner=? AND subscription_id IS NULL
            """,id,complete?subscription:null,complete?customer:null,nextState,
                expired?null:a.owner,a.id,a.revision,a.owner);
    }

    private static boolean unpaidCheckout(JsonNode session) {
        return "unpaid".equals(str(session,"payment_status")) && session.path("subscription").isNull();
    }

    boolean cancelCheckout(CreatorPrincipal principal,UUID checkoutId) {
        String owner=user(principal), id=checkoutId.toString();
        if (!installed()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        Attempt original=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(
                ()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (original.subscription!=null) return false;
        if (Set.of("creating","open").contains(original.state)) {
            db.update("""
                UPDATE stripe_membership_checkout SET status=?,next_check=CURRENT_TIMESTAMP,revision=revision+1
                WHERE id=? AND active_owner=? AND subscription_id IS NULL AND status IN ('creating','open')
                """,CANCEL_REQUESTED,id,owner);
        }
        Attempt current=rows("id=?",id).get(0);
        if (CANCEL_REQUESTED.equals(current.state) && current.subscription==null) {
            try { refreshCheckout(current); }
            catch (StripeCheckoutGateway.StripeRemoteException unavailable) {
                // The recorded request stays with this attempt for the next reconciliation.
                return false;
            }
            current=rows("id=?",id).get(0);
        }
        return "expired".equals(current.state);
    }

    private void reconcileSession(Attempt a,JsonNode session) {
        if (CANCEL_REQUESTED.equals(a.state) && "open".equals(str(session,"status"))) {
            verifySessionIdentity(a,session);
            check(unpaidCheckout(session));
            String id=str(session,"id");
            try { session=gateway.expireSession(id); }
            catch (StripeCheckoutGateway.StripeRemoteException uncertain) {
                session=gateway.retrieveSession(id); // A simultaneous payment or expiration may have won.
            }
            check(id.equals(str(session,"id")));
        }
        applySession(a,session);
        if ("open".equals(str(session,"status"))) {
            boolean cancelling=CANCEL_REQUESTED.equals(a.state);
            db.update("""
                UPDATE stripe_membership_checkout SET next_check=TIMESTAMPADD(MINUTE,?,CURRENT_TIMESTAMP)
                WHERE id=? AND revision=? AND status=?
                """,cancelling?2:5,a.id,a.revision+1,cancelling?CANCEL_REQUESTED:"open");
        }
    }

    void signal(String type,JsonNode object) {
        String id=type.startsWith("invoice.") ? attempt(object.path("parent").path("subscription_details")) : attempt(object);
        // Record the verified session pointer even if the create response was lost.
        if (type.startsWith("checkout.session.")) {
            String session=str(object,"id");
            check(session.startsWith("cs_") && id.equals(str(object,"client_reference_id")));
            db.update("""
                UPDATE stripe_membership_checkout SET session_id=?,next_check=CURRENT_TIMESTAMP,revision=revision+1
                WHERE id=? AND merchant=? AND environment=? AND (session_id IS NULL OR session_id=?)
                """,session,id,gateway.merchantId(),gateway.environment(),session);
        } else {
            db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP,revision=revision+1 WHERE id=? AND merchant=? AND environment=? AND status<>'renewal_resume_pending'",
                id,gateway.merchantId(),gateway.environment());
        }
    }

    void cancel(CreatorPrincipal principal) {
        var a=rows("active_owner=?",user(principal)).stream().findFirst().orElseThrow(
                ()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (a.subscription==null || RENEWAL_RESUME_PENDING.equals(a.state)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        JsonNode sub=gateway.setRenewal(a.subscription,false,a.revision);
        verifySubscription(a,sub);
        check(sub.path("cancel_at_period_end").asBoolean(false));
        db.update("UPDATE stripe_membership_checkout SET cancel_at_end=TRUE,next_check=CURRENT_TIMESTAMP,revision=revision+1 WHERE id=?",
                a.id);
    }

    private boolean ownsPaidPeriod(Attempt attempt, Period period) {
        return attempt.subscription!=null
            && period.subscription().equals(gateway.merchantId()+":"+gateway.environment()+":"+attempt.subscription);
    }

    private boolean renewalConflicts(String owner) {
        var funding=((JdbcFencedCreditsLedger)ledger).membershipPeriods().funding();
        return !db.queryForList("SELECT p.invoice_ref FROM membership_period p WHERE p.owner_id=? AND p.starts_at>CURRENT_TIMESTAMP(6)"
            + funding.calendarPeriodFilter(""),owner).isEmpty()
            || !db.queryForList("SELECT id FROM payment_order WHERE creator_id=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",owner).isEmpty();
    }

    void resumeRenewal(CreatorPrincipal principal) {
        requireCheckoutOpen();
        String owner=user(principal);
        var a=tx.execute(t->{
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner);
            var attempt=rows("active_owner=? AND status='active' AND cancel_at_end=TRUE",owner).stream().findFirst()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT,"该订阅无法恢复续费"));
            var period=((JdbcFencedCreditsLedger)ledger).membershipPeriods().active(owner);
            if(period.filter(p->ownsPaidPeriod(attempt,p)).isEmpty() || renewalConflicts(owner))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"有预购周期或待处理订单，无法恢复续费");
            // An unconfirmed change blocks prepaid checkout until Stripe's state is reconciled.
            check(db.update("""
                UPDATE stripe_membership_checkout SET status=?,revision=revision+1,
                  next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?
                """,RENEWAL_RESUME_PENDING,attempt.id,attempt.revision)==1);
            return attempt;
        });
        var sub=gateway.setRenewal(a.subscription,true,a.revision);
        verifySubscription(a,sub);
        check("active".equals(str(sub,"status")) && sub.path("cancel_at_period_end").isBoolean()
            && !sub.path("cancel_at_period_end").asBoolean());
        db.update("""
            UPDATE stripe_membership_checkout SET status='active',cancel_at_end=FALSE,
              next_check=CURRENT_TIMESTAMP,revision=revision+1 WHERE id=? AND status=?
            """,a.id,RENEWAL_RESUME_PENDING);
    }

    Map<String,String> paymentPage(CreatorPrincipal principal) {
        requireCheckoutOpen();
        var a=rows("active_owner=?",user(principal)).stream().findFirst().orElseThrow(
                ()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (a.subscription==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var sub=gateway.subscription(a.subscription);
        verifySubscription(a,sub);
        String id=str(sub,"latest_invoice");
        check(id.startsWith("in_"));
        var invoice=gateway.membershipInvoice(id);
        var parent=invoice.path("parent").path("subscription_details");
        Plan plan=invoicedPlan(a,invoice);
        check(id.equals(str(invoice,"id")) && a.subscription.equals(str(parent,"subscription"))
                && a.id.equals(attempt(parent)) && a.customer.equals(str(invoice,"customer"))
                && invoice.path("livemode").isBoolean() && invoice.path("livemode").asBoolean()==gateway.isLive()
                && "usd".equals(str(invoice,"currency")) && "open".equals(str(invoice,"status"))
                && invoice.path("amount_remaining").asLong(-1)==membershipInvoiceTotal(invoice,plan.code(),plan.priceMinor()));
        var url=java.net.URI.create(str(invoice,"hosted_invoice_url"));
        check("https".equals(url.getScheme()) && "invoice.stripe.com".equals(url.getHost())
                && url.getUserInfo()==null && url.getPort()==-1);
        return Map.of("invoiceUrl",url.toString());
    }

    private void verifySubscription(Attempt a,JsonNode sub) {
        check(a.subscription.equals(str(sub,"id")) && a.customer.equals(str(sub,"customer"))
                && a.id.equals(attempt(sub)) && sub.path("livemode").isBoolean()
                && sub.path("livemode").asBoolean()==gateway.isLive());
    }

    private record PaidInvoice(Period period, StripeMembershipFunds.Payment payment, JsonNode charge) {}

    private Plan invoicedPlan(Attempt a, JsonNode invoice) {
        String price=str(only(invoice.path("lines")).path("pricing").path("price_details"),"price");
        check(price.matches("price_[A-Za-z0-9]+"));
        if (a.plan.endsWith(Period.ANNUAL_SUFFIX)) check(a.price.equals(price));
        Plan plan=a.price.equals(price)?new Plan(a.plan,Math.toIntExact(a.amount),Math.toIntExact(a.credits))
            :upgrades().invoicedPlan(a.id,price);
        // A tax-only Price replacement keeps the same subscription, attempt and monthly entitlement.
        if (plan==null) plan=PLANS.stream().filter(p->price(p).equals(price)
            || Arrays.stream(env.getProperty("qingfeng.stripe.memberships."+p.code()+"-legacy-price-ids","").split(","))
                .map(String::trim).filter(value->!value.isEmpty()).anyMatch(price::equals)).findFirst().orElse(null);
        check(plan!=null);
        return plan;
    }

    /** The invoice, exact payment allocation and captured charge all identify the same period. */
    private PaidInvoice readPaidInvoice(String id, JsonNode invoice) {
        check(id.equals(str(invoice,"id")));
        var parent=invoice.path("parent").path("subscription_details");
        Attempt a=rows("id=?",attempt(parent)).stream().findFirst().orElseThrow();
        if (a.subscription==null && a.session!=null) {
            applySession(a,gateway.retrieveSession(a.session));
            a=rows("id=?",a.id).get(0);
        }
        String owner=a.owner;
        check(a.subscription!=null && a.customer!=null);
        var payments=invoice.path("payments");
        if (payments.path("has_more").asBoolean(false)) payments=gateway.paidMembershipPayments(id);
        var payment=singlePaidPayment(payments);
        String intentId=paymentIntent(payment);
        var intent=gateway.retrievePaymentIntent(intentId);
        check(intentId.equals(str(intent,"id")));
        String invoicedPrice=str(only(invoice.path("lines")).path("pricing").path("price_details"),"price");
        Plan plan=invoicedPlan(a,invoice);
        Period period=paidPeriod(invoice,payment,intent,a.id,a.subscription,a.customer,invoicedPrice,plan.code(),plan.priceMinor(),plan.credits(),
                gateway.merchantId()+":"+gateway.environment()+":",gateway.isLive());
        var charge = intent.path("latest_charge");
        String chargeId = str(charge,"id");
        check(chargeId.matches("ch_[A-Za-z0-9_]{1,125}"));
        var original = new StripeMembershipFunds.Payment(period.invoice(), owner, a.customer, intentId, chargeId, period.priceMinor());
        new StripeMembershipFunds(gateway).verifyCharge(original, charge);
        return new PaidInvoice(period, original, charge);
    }

    StripePaymentService.Resolution verifyInvoice(String id) {
        var original=gateway.membershipInvoice(id);
        if ("subscription_update".equals(str(original,"billing_reason"))) {
            var upgrade=upgrades().invoice(original,"",original);
            if (upgrade!=null) return upgrade;
        }
        var invoice = readPaidInvoice(id, original);
        rememberInvoice(rows("id=?",attempt(original.path("parent").path("subscription_details"))).get(0),original);
        var p = invoice.payment();
        var charge = invoice.charge();
        boolean originalFundsIntact = charge.path("amount_refunded").asLong() == 0 && !charge.path("disputed").asBoolean();
        if (!financialTrackingInstalled()) {
            check(!invoice.period().annual() && originalFundsIntact);
            var periods = ((JdbcFencedCreditsLedger)ledger).membershipPeriods();
            return new StripePaymentService.Resolution(true,"stripe-membership:"+id,
                    () -> periods.open(p.owner(),invoice.period()),p.owner());
        }
        var store = payments();
        var existing = store.find(p.intent());
        if (existing != null) {
            check(existing.payment().equals(p));
            if (!originalFundsIntact || existing.unfunded() || existing.review() || !existing.evidence().disputes().isEmpty()
                    || !existing.evidence().refunds().isEmpty()) {
                var snapshot = new StripeMembershipFunds(gateway).inspect(p, gateway.retrieveCharge(p.charge()),
                        existing.evidence(), "", charge);
                return financialResolution(p, snapshot, () -> store.recordFinancial(existing, snapshot));
            }
            return new StripePaymentService.Resolution(true,"stripe-membership:"+id,()->{},p.owner());
        }
        var snapshot = originalFundsIntact
                ? StripeMembershipFunds.Snapshot.funded()
                : new StripeMembershipFunds(gateway).inspect(p, charge, StripeMembershipFunds.Evidence.empty(), "", charge);
        return new StripePaymentService.Resolution(true,"stripe-membership:"+id,
                ()->store.recordInvoice(invoice.period(), p, snapshot, false),p.owner(),snapshot.pending());
    }

    /** Returns null for transactions that are not identifiable as membership invoices. */
    StripePaymentService.Resolution verifyFinancial(String eventType, JsonNode resource, String intent) {
        if (!financialTrackingInstalled()) return null;
        check(intent.matches("pi_[A-Za-z0-9_]{1,125}") &&
                (eventType.startsWith("refund.") || eventType.startsWith("charge.dispute.")));
        var store = payments();
        var existing = store.find(intent);
        if (existing != null) {
            var p = existing.payment();
            check(p.intent().equals(intent) && p.charge().equals(StripeMembershipFunds.ref(resource.path("charge"))));
            var snapshot = new StripeMembershipFunds(gateway).inspect(p, gateway.retrieveCharge(p.charge()),
                    existing.evidence(), eventType, resource);
            return financialResolution(p, snapshot, () -> store.recordFinancial(existing, snapshot));
        }

        // Older invoices and out-of-order callbacks can be recovered only from Stripe's authenticated invoice allocations.
        var allocations = StripeMembershipFunds.entries(gateway.paidInvoicesForIntent(intent));
        if (allocations.isEmpty()) return null;
        if (allocations.size() != 1) throw new FinancialReview("MEMBERSHIP_INVOICE_ALLOCATION_AMBIGUOUS");
        var allocation = allocations.get(0);
        check("invoice_payment".equals(str(allocation, "object")) && intent.equals(paymentIntent(allocation))
                && "paid".equals(str(allocation, "status")) && allocation.path("livemode").isBoolean()
                && allocation.path("livemode").asBoolean() == gateway.isLive());
        String id = str(allocation, "invoice");
        check(id.matches("in_[A-Za-z0-9_]{1,125}"));
        var original = gateway.membershipInvoice(id);
        if (attempt(original.path("parent").path("subscription_details")).isBlank()) return null;
        if ("subscription_update".equals(str(original,"billing_reason"))) {
            var upgrade=upgrades().invoice(original,eventType,resource);
            if (upgrade!=null) return upgrade;
        }
        var invoice = readPaidInvoice(id, original);
        var p = invoice.payment();
        check(intent.equals(p.intent()) && p.charge().equals(StripeMembershipFunds.ref(resource.path("charge")))
                && allocation.path("amount_paid").isIntegralNumber() && p.amount() == allocation.path("amount_paid").asLong(-1)
                && "usd".equals(str(allocation, "currency")));
        var snapshot = new StripeMembershipFunds(gateway).inspect(p, invoice.charge(),
                StripeMembershipFunds.Evidence.empty(), eventType, resource);
        return financialResolution(p, snapshot, () -> store.recordInvoice(invoice.period(), p, snapshot, true));
    }

    private StripePaymentService.Resolution financialResolution(StripeMembershipFunds.Payment p,
                                                                StripeMembershipFunds.Snapshot snapshot, Runnable apply) {
        String state = snapshot.unfunded() ? "unfunded" : snapshot.reviewRequired() ? "review" : "funded";
        String evidence = "stripe-membership:" + p.intent() + ":" + state + ":" + snapshot.refundMinor() + ":" + snapshot.disputeStatus();
        return new StripePaymentService.Resolution(true, evidence, apply, p.owner(), snapshot.pending());
    }

    static final class FinancialReview extends IllegalStateException {
        FinancialReview(String reason) { super(reason); }
    }

    private static JsonNode only(JsonNode page) {
        check(page.path("data").isArray() && page.path("data").size()==1 && page.path("has_more").isBoolean()
                && !page.path("has_more").asBoolean());
        return page.path("data").get(0);
    }
    static JsonNode singlePaidPayment(JsonNode page) {
        check(page.path("data").isArray() && page.path("has_more").isBoolean() && !page.path("has_more").asBoolean());
        JsonNode paid=null;
        for (var entry:page.path("data")) {
            if ("paid".equals(str(entry,"status"))) {
                check(paid==null);
                paid=entry;
            }
        }
        check(paid!=null);
        return paid;
    }

    private static String paymentIntent(JsonNode allocation) {
        var payment=allocation.path("payment");
        check("payment_intent".equals(str(payment,"type")) && str(payment,"payment_intent").startsWith("pi_"));
        return str(payment,"payment_intent");
    }
    private static Period paidPeriod(JsonNode invoice,JsonNode payment,JsonNode intent,String attemptId,String subscription,String customer,
                             String price,String plan,long amount,long credits,String scope,boolean live) {
        String id=str(invoice,"id");
        var parent=invoice.path("parent").path("subscription_details");
        var line=only(invoice.path("lines"));
        var item=line.path("parent").path("subscription_item_details");
        var charge=intent.path("latest_charge");
        if (MembershipPricing.POLICY.equals(str(parent.path("metadata"),"qf_tax_policy")))
            check(invoice.path("total").isIntegralNumber() && invoice.path("total").asLong(-1)==amount);
        long charged=membershipInvoiceTotal(invoice,plan,amount);
        check(id.startsWith("in_") && subscription.equals(str(parent,"subscription")) && attemptId.equals(attempt(parent))
            && customer.equals(str(invoice,"customer")) && "paid".equals(str(invoice,"status"))
            && Set.of("subscription_create","subscription_cycle").contains(str(invoice,"billing_reason"))
            && "charge_automatically".equals(str(invoice,"collection_method"))
            && invoice.path("amount_remaining").asLong(-1)==0 && line.path("quantity").asInt(0)==1
            && "subscription_item_details".equals(str(line.path("parent"),"type"))
            && item.path("proration").isBoolean() && !item.path("proration").asBoolean()
            && price.equals(str(line.path("pricing").path("price_details"),"price"))
            && line.path("amount").asLong(-1)==amount && invoice.path("amount_paid").asLong(-1)==charged
            && id.equals(str(payment,"invoice")) && "paid".equals(str(payment,"status"))
            && charged==payment.path("amount_paid").asLong(-1) && paymentIntent(payment).equals(str(intent,"id"))
            && customer.equals(str(intent,"customer")) && "succeeded".equals(str(intent,"status"))
            && charged==intent.path("amount_received").asLong(-1)
            && str(intent,"id").equals(str(charge,"payment_intent")) && "succeeded".equals(str(charge,"status"))
            && customer.equals(str(charge,"customer")) && charged==charge.path("amount_captured").asLong(-1)
            && charge.path("amount_refunded").isIntegralNumber() && charge.path("amount_refunded").asLong(-1)>=0
            && charge.path("amount_refunded").asLong(-1)<=charged && charge.path("disputed").isBoolean());
        for (var node:List.of(invoice,payment,intent,charge)) {
            check(node.path("livemode").isBoolean() && node.path("livemode").asBoolean()==live && "usd".equals(str(node,"currency")));
        }
        long start=line.path("period").path("start").asLong(0),end=line.path("period").path("end").asLong(0);
        check(start>0 && end>start);
        return new Period(scope+id,scope+subscription,plan,Instant.ofEpochSecond(start),Instant.ofEpochSecond(end),
                credits,charged,"USD");
    }

    private static long membershipInvoiceTotal(JsonNode invoice, String plan, long amount) {
        if (!plan.endsWith(Period.ANNUAL_SUFFIX)) return billedMinor(invoice,amount);
        var metadata = invoice.path("parent").path("subscription_details").path("metadata");
        check(MembershipPricing.POLICY.equals(str(metadata,"qf_tax_policy")));
        MembershipPricing.includedTax(invoice,amount);
        return amount;
    }

    /** Keep the snapshotted plan price separate from the authenticated invoice's tax-inclusive charge. */
    static long billedMinor(JsonNode invoice,long base) {
        return billedMinor(invoice,base,false);
    }
    static long billedMinor(JsonNode invoice,long base,boolean upgrade) {
        if (!invoice.has("total")) return base; // Older zero-tax responses retained by the original integration.
        var total=invoice.path("total");check(total.isIntegralNumber() && total.asLong(-1)>=base);
        long charged=total.asLong();
        if(charged==base) {
            var taxes=invoice.path("total_taxes");
            if(taxes.isArray() && !taxes.isEmpty()
                && "inclusive".equals(str(taxes.get(0),"tax_behavior"))) MembershipPricing.includedTax(invoice,base);
            var automatic=invoice.path("automatic_tax");
            check(!automatic.path("enabled").asBoolean()||"complete".equals(str(automatic,"status")));
            return charged;
        }
        // A higher payment is accepted only when invoice and sole line both explain it entirely as tax.
        check(invoice.path("subtotal").asLong(-1)==base && invoice.path("subtotal_excluding_tax").asLong(-1)==base
            && invoice.path("total_excluding_tax").asLong(-1)==base && invoice.path("amount_due").asLong(-1)==charged);
        for(String key:List.of("starting_balance","ending_balance","amount_overpaid","amount_shipping",
                "pre_payment_credit_notes_amount","post_payment_credit_notes_amount")) {
            var value=invoice.path(key);check(value.isMissingNode()||value.isNull()||value.isIntegralNumber()&&value.asLong(-1)==0);
        }
        for(String key:List.of("discounts","total_discount_amounts")) {
            var value=invoice.path(key);check(value.isMissingNode()||value.isNull()||value.isArray()&&value.isEmpty());
        }
        var automatic=invoice.path("automatic_tax");
        check(!automatic.path("enabled").asBoolean()||"complete".equals(str(automatic,"status")));
        long lineTax=0;
        if(upgrade) {
            check(invoice.path("lines").path("data").isArray());
            for(var line:invoice.path("lines").path("data")) {
                check(line.path("taxes").isArray());
                for(var tax:line.path("taxes")) {
                    check("exclusive".equals(str(tax,"tax_behavior")) && tax.path("amount").isIntegralNumber());
                    lineTax=Math.addExact(lineTax,tax.path("amount").asLong());
                }
            }
        } else lineTax=exclusiveTax(only(invoice.path("lines")).path("taxes"));
        check(exclusiveTax(invoice.path("total_taxes"))==charged-base && lineTax==charged-base);
        return charged;
    }

    private static long exclusiveTax(JsonNode taxes) {
        check(taxes.isArray()&&!taxes.isEmpty());long amount=0;
        for(var tax:taxes) {
            var value=tax.path("amount");check("exclusive".equals(str(tax,"tax_behavior"))
                &&value.isIntegralNumber()&&value.asLong(-1)>=0);
            amount=Math.addExact(amount,value.asLong());
        }
        return amount;
    }

    void reconcileDue(java.util.function.Consumer<String> enqueueInvoice) {
        if (!installed()) return;
        refreshPricing(false);
        upgrades().reconcileDue();
        for (Attempt a:rows("active_owner IS NOT NULL AND next_check<=CURRENT_TIMESTAMP ORDER BY next_check,id LIMIT 10")) {
            if (db.update("""
                UPDATE stripe_membership_checkout SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP)
                WHERE id=? AND revision=? AND next_check<=CURRENT_TIMESTAMP
                """,a.id,a.revision)!=1) continue;
            try { refresh(a,enqueueInvoice); }
            catch (RuntimeException e) { log.warn("Membership reconciliation pending for {} ({})",a.id,e.getClass().getSimpleName()); }
        }
        if (financialTrackingInstalled()) {
            reconcileUnboundPeriods(enqueueInvoice);
            reconcileBoundPayments();
        }
        reconcilePendingInvoices(enqueueInvoice);
        reconcileReceiptChecks(enqueueInvoice);
    }

    /** Keyset pagination advances past failures so one broken invoice cannot starve financial checks. */
    private void reconcileBoundPayments() {
        var found=db.queryForList("""
            SELECT f.invoice_ref FROM stripe_membership_payment f
            JOIN membership_period p ON p.invoice_ref=f.invoice_ref AND p.owner_id=f.owner_id
            WHERE f.merchant=? AND f.environment=? AND f.invoice_ref>?
              AND p.ends_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP)
            ORDER BY f.invoice_ref LIMIT 10
            """,String.class,gateway.merchantId(),gateway.environment(),lastFinancialInvoice);
        String prefix=gateway.merchantId()+":"+gateway.environment()+":";
        for(String ref:found) {
            lastFinancialInvoice=ref;
            try {
                check(ref.startsWith(prefix));
                verifyInvoice(ref.substring(prefix.length())).apply().run();
            } catch(RuntimeException failure) { log.warn("Membership financial reconciliation pending for {}",ref); }
        }
        if(found.size()<10)lastFinancialInvoice="";
    }

    private void reconcileUnboundPeriods(java.util.function.Consumer<String> enqueueInvoice) {
        String prefix = gateway.merchantId()+":"+gateway.environment()+":";
        var invoices = db.queryForList("""
            SELECT p.invoice_ref FROM membership_period p
            JOIN stripe_membership_checkout c ON c.owner_id=p.owner_id
              AND p.subscription_ref=CONCAT(c.merchant,':',c.environment,':',c.subscription_id)
            WHERE c.merchant=? AND c.environment=? AND p.ends_at>CURRENT_TIMESTAMP(6)
              AND p.invoice_ref>? AND LEFT(p.invoice_ref,?)=?
              AND NOT EXISTS (SELECT 1 FROM stripe_membership_payment f WHERE f.invoice_ref=p.invoice_ref)
            ORDER BY p.invoice_ref LIMIT ?
            """,String.class,gateway.merchantId(),gateway.environment(),lastBackfillInvoice,prefix.length(),prefix,MEMBERSHIP_BACKFILL_PAGE);
        for (String value : invoices) {
            lastBackfillInvoice = value;
            String invoice = value.substring(prefix.length());
            if (invoice.matches("in_[A-Za-z0-9_]{1,125}")) enqueueInvoice.accept(invoice);
        }
        if (invoices.size()<MEMBERSHIP_BACKFILL_PAGE) lastBackfillInvoice="";
    }
    private void refreshCheckout(Attempt a) {
        if (a.session!=null) {
            reconcileSession(a,gateway.retrieveSession(a.session));
            return;
        }
        long now=Instant.now().getEpochSecond(), deadline=a.created+7200;
        boolean finalScan=now>deadline+300;
        if (!finalScan && !CANCEL_REQUESTED.equals(a.state)) return;
        // An early scan can find and close a lost Checkout. Only a completed post-deadline scan can prove absence.
        long from=finalScan?deadline-86400:a.created-60, until=Math.min(now,deadline);
        if (from>until) return;
        var page=gateway.sessionsCreatedBetween(new StripeCheckoutGateway.InstantRange(from,until),finalScan?a.cursor:null);
        var data=page.path("data");
        check("list".equals(str(page,"object")) && data.isArray() && data.size()<=100 && page.path("has_more").isBoolean());
        for (var session:data) {
            check(str(session,"id").startsWith("cs_") && session.path("livemode").isBoolean()
                    && session.path("livemode").asBoolean()==gateway.isLive());
            check(session.path("metadata").isObject() || session.path("metadata").isNull());
            check(!session.path("metadata").has("qf_membership") || session.path("metadata").path("qf_membership").isString());
            check(session.path("client_reference_id").isString() || session.path("client_reference_id").isNull());
            if (a.id.equals(attempt(session)) || a.id.equals(str(session,"client_reference_id"))) {
                reconcileSession(a,session);
                return;
            }
        }
        if (!finalScan) return;
        boolean more=page.path("has_more").asBoolean();
        String cursor=more && !data.isEmpty()?str(data.get(data.size()-1),"id"):null;
        if (more) check(cursor!=null && cursor.startsWith("cs_") && !cursor.equals(a.cursor));
        db.update("""
            UPDATE stripe_membership_checkout SET scan_cursor=?,active_owner=?,status=?,revision=revision+1
            WHERE id=? AND revision=? AND active_owner=? AND subscription_id IS NULL
            """,cursor,more?a.owner:null,more?a.state:"expired",a.id,a.revision,a.owner);
    }

    private void refresh(Attempt a,java.util.function.Consumer<String> enqueueInvoice) {
        if (a.subscription==null) {
            refreshCheckout(a);
            return;
        }
        var observed=gateway.subscription(a.subscription);
        verifySubscription(a,observed);
        check(Set.of("active","trialing","past_due","unpaid","incomplete","paused","incomplete_expired","canceled").contains(str(observed,"status")));
        var page=gateway.membershipInvoices(a.subscription,a.cursor);
        var data=page.path("data");
        check(data.isArray() && page.path("has_more").isBoolean());
        boolean waiting=false;
        var unbooked=new LinkedHashSet<String>();
        for (var summary:data) {
            String invoice=str(summary,"id");
            check(invoice.matches("in_[A-Za-z0-9_]{1,125}"));
            if (!invoiceBooked(a,invoice)) {unbooked.add(invoice);waiting=true;}
        }
        boolean more=page.path("has_more").asBoolean();
        if (more) check(data.size()>0);
        var sub=!more&&!waiting?finishRefundedCancellation(a,observed):observed;
        String state=str(sub,"status");
        boolean closed=Set.of("incomplete_expired","canceled").contains(state);
        // A newly paid latest invoice may have appeared ahead of an older page's cursor.
        // Do not release the owner while a verified receipt is merely queued or its read is unknown.
        if(closed && !more) {
            String latest=StripeMembershipFunds.ref(sub.path("latest_invoice"));
            if(!latest.isBlank()) {
                check(latest.matches("in_[A-Za-z0-9_]{1,125}"));
                var original=gateway.membershipInvoice(latest);
                verifyInvoiceIdentity(a,original,latest);
                if("paid".equals(str(original,"status")) && !invoiceBooked(a,latest)) {
                    unbooked.add(latest);waiting=true;
                }
            }
        }
        // Before V85 is installed keep the conservative, restart-safe page fence.
        // With V85 the outstanding receipts and cursor commit together, independently.
        boolean tracked=receiptChecksInstalled(),pageHeld=!tracked&&waiting;
        String nextPageCursor=pageHeld?a.cursor:more?str(data.get(data.size()-1),"id"):null;
        if(more && !pageHeld)check(nextPageCursor!=null && !nextPageCursor.equals(a.cursor));
        boolean awaiting=waiting;
        int delay=waiting||more?1:60;
        tx.executeWithoutResult(t->{
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,a.owner);
            long current=db.queryForObject("SELECT revision FROM stripe_membership_checkout WHERE id=? FOR UPDATE",Long.class,a.id);
            if(current!=a.revision)return;
            if(tracked) {
                for(String invoice:unbooked)rememberReceiptCheck(a,invoice);
                discardBookedReceiptChecks(a);
            }
            boolean pending=tracked?hasReceiptChecks(a):awaiting;
            boolean terminal=closed&&!more&&!pending;
            check(db.update("""
                UPDATE stripe_membership_checkout SET status=?,cancel_at_end=?,active_owner=?,scan_cursor=?,revision=revision+1,
                  next_check=TIMESTAMPADD(MINUTE,?,CURRENT_TIMESTAMP) WHERE id=? AND revision=?
                """,state,sub.path("cancel_at_period_end").asBoolean(false),terminal?null:a.owner,nextPageCursor,
                pending||more?1:delay,a.id,a.revision)==1);
        });
        for(String invoice:unbooked)enqueueInvoice.accept(invoice);
        if(invoiceHistoryInstalled())try {
            String latest=StripeMembershipFunds.ref(sub.path("latest_invoice"));
            if(latest.startsWith("in_"))rememberInvoice(a,gateway.membershipInvoice(latest));
            String cursor=db.queryForObject("SELECT pending_invoice_cursor FROM stripe_membership_checkout WHERE id=?",String.class,a.id);
            var open=gateway.membershipOpenInvoices(a.subscription,cursor);
            check(open.path("data").isArray()&&open.path("has_more").isBoolean());
            for(var summary:open.path("data"))rememberInvoice(a,gateway.membershipInvoice(str(summary,"id")));
            boolean hasMore=open.path("has_more").asBoolean();
            check(!hasMore||!open.path("data").isEmpty());
            String next=hasMore?str(open.path("data").get(open.path("data").size()-1),"id"):null;
            check(!hasMore||next.startsWith("in_")&&!next.equals(cursor));
            db.update("UPDATE stripe_membership_checkout SET pending_invoice_cursor=? WHERE id=? AND ((pending_invoice_cursor=?) OR (pending_invoice_cursor IS NULL AND ? IS NULL))",next,a.id,cursor,cursor);
        }catch(RuntimeException pending){log.warn("Membership invoice history awaiting reconciliation for {}",a.id);}
    }

    private JsonNode finishRefundedCancellation(Attempt a,JsonNode sub) {
        if(!sub.path("cancel_at_period_end").asBoolean() || Set.of("canceled","incomplete_expired").contains(str(sub,"status")))return sub;
        String latest=StripeMembershipFunds.ref(sub.path("latest_invoice"));
        String invoice=gateway.merchantId()+":"+gateway.environment()+":"+latest;
        var periods=((JdbcFencedCreditsLedger)ledger).membershipPeriods();
        if(!latest.matches("in_[A-Za-z0-9_]{1,125}") || !periods.funding().fullyRefundedStripePeriod(a.owner,invoice))return sub;
        // Recheck the original money before ending a stopped, fully refunded contract.
        verifyInvoice(latest).apply().run();
        if(!periods.funding().fullyRefundedStripePeriod(a.owner,invoice) || periods.nextNonOverlappingStart(a.owner).isPresent())return sub;
        var current=gateway.subscription(a.subscription);verifySubscription(a,current);
        if(!current.path("cancel_at_period_end").asBoolean() || !latest.equals(StripeMembershipFunds.ref(current.path("latest_invoice"))))return current;
        var closed=gateway.finishRefundedCancellation(a.subscription);verifySubscription(a,closed);
        check("canceled".equals(str(closed,"status")));
        return closed;
    }

    private boolean invoiceHistoryInstalled(){return MembershipChannelReservations.installed(db,"stripe_membership_invoice");}

    private boolean receiptChecksInstalled(){return MembershipChannelReservations.installed(db,"stripe_membership_receipt_check");}

    /** Caller holds owner -> checkout; only authenticated paid-invoice pointers are stored. */
    private void rememberReceiptCheck(Attempt a,String invoice) {
        var known=db.queryForList("SELECT owner_id,attempt_id FROM stripe_membership_receipt_check WHERE merchant=? AND environment=? AND invoice_id=?",gateway.merchantId(),gateway.environment(),invoice);
        if(known.isEmpty())db.update("INSERT INTO stripe_membership_receipt_check(merchant,environment,invoice_id,attempt_id,owner_id) VALUES(?,?,?,?,?)",gateway.merchantId(),gateway.environment(),invoice,a.id,a.owner);
        else check(a.owner.equals(known.get(0).get("owner_id"))&&a.id.equals(known.get(0).get("attempt_id")));
    }

    private boolean hasReceiptChecks(Attempt a) {
        return db.queryForObject("SELECT COUNT(*) FROM stripe_membership_receipt_check WHERE merchant=? AND environment=? AND attempt_id=? AND owner_id=?",Long.class,gateway.merchantId(),gateway.environment(),a.id,a.owner)>0;
    }

    private void discardBookedReceiptChecks(Attempt a) {
        String table="stripe_membership_receipt_check";
        String invoice="CONCAT("+table+".merchant,':',"+table+".environment,':',"+table+".invoice_id)";
        boolean mysql=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->
            Set.of("MySQL","MariaDB").contains(c.getMetaData().getDatabaseProductName())));
        java.util.function.BiFunction<String,String,String> same=(left,right)->mysql
            ?"("+left+" COLLATE utf8mb4_bin)=("+right+" COLLATE utf8mb4_bin)":left+"="+right;
        var args=new ArrayList<Object>(List.of(gateway.merchantId(),gateway.environment(),a.id,a.owner));
        // Binary comparison preserves native IDs across old/new collations; scoped constants retain their indexes.
        String monthly;
        if(financialTrackingInstalled()) {
            args.addAll(List.of(gateway.merchantId(),gateway.environment(),a.owner));
            monthly="EXISTS(SELECT 1 FROM stripe_membership_payment f WHERE f.merchant=? AND f.environment=? AND f.owner_id=? AND "+same.apply("f.invoice_ref",invoice)+")";
        } else {
            args.add(a.owner);
            monthly="EXISTS(SELECT 1 FROM membership_period p WHERE p.owner_id=? AND "+same.apply("p.invoice_ref",invoice)+")";
        }
        String upgrade=MembershipChannelReservations.installed(db,"stripe_membership_upgrade")
            ?" OR EXISTS(SELECT 1 FROM stripe_membership_upgrade u WHERE u.merchant=? AND u.environment=? AND u.owner_id=? AND u.attempt_id=? AND "+same.apply("u.invoice_id",table+".invoice_id")+" AND u.state='PAID')":"";
        if(!upgrade.isEmpty())args.addAll(List.of(gateway.merchantId(),gateway.environment(),a.owner,a.id));
        db.update("DELETE FROM "+table+" WHERE merchant=? AND environment=? AND attempt_id=? AND owner_id=? AND ("+monthly+upgrade+")",args.toArray());
    }

    /** Keyset progress survives a poison receipt; the table survives a worker restart. */
    private void reconcileReceiptChecks(java.util.function.Consumer<String> enqueueInvoice) {
        if(!receiptChecksInstalled())return;
        var checks=db.queryForList("SELECT invoice_id,attempt_id,owner_id FROM stripe_membership_receipt_check WHERE merchant=? AND environment=? AND invoice_id>? ORDER BY invoice_id LIMIT 10",gateway.merchantId(),gateway.environment(),lastReceiptCheck);
        for(var row:checks) {
            String invoice=(String)row.get("invoice_id");lastReceiptCheck=invoice;
            try {
                var a=rows("id=?",row.get("attempt_id")).stream().findFirst().orElseThrow();
                check(a.owner.equals(row.get("owner_id")));
                if(invoiceBooked(a,invoice))tx.executeWithoutResult(t->{
                    db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,a.owner);
                    discardBookedReceiptChecks(a);
                });
                else enqueueInvoice.accept(invoice);
            }catch(RuntimeException pending){log.warn("Membership receipt awaiting reconciliation for {}",invoice);}
        }
        if(checks.size()<10)lastReceiptCheck="";
    }

    private boolean invoiceBooked(Attempt a,String invoice) {
        String scoped=gateway.merchantId()+":"+gateway.environment()+":"+invoice;
        boolean monthly=financialTrackingInstalled()?payments().hasInvoice(a.owner,scoped)
            :!db.queryForList("SELECT invoice_ref FROM membership_period WHERE owner_id=? AND invoice_ref=?",a.owner,scoped).isEmpty();
        return monthly || MembershipChannelReservations.installed(db,"stripe_membership_upgrade")
            && !db.queryForList("SELECT id FROM stripe_membership_upgrade WHERE merchant=? AND environment=? AND owner_id=? AND attempt_id=? AND invoice_id=? AND state='PAID'",
                gateway.merchantId(),gateway.environment(),a.owner,a.id,invoice).isEmpty();
    }

    private void verifyInvoiceIdentity(Attempt a,JsonNode invoice,String id) {
        var parent=invoice.path("parent").path("subscription_details");
        check(id.equals(str(invoice,"id")) && a.subscription.equals(str(parent,"subscription")) && a.id.equals(attempt(parent))
            && a.customer.equals(str(invoice,"customer")) && invoice.path("livemode").isBoolean()
            && invoice.path("livemode").asBoolean()==gateway.isLive() && "usd".equals(str(invoice,"currency"))
            && Set.of("open","paid","draft","void","uncollectible").contains(str(invoice,"status")));
    }

    /** Cache authenticated invoice facts for owner-scoped history; this never grants credits. */
    private void rememberInvoice(Attempt a,JsonNode invoice) {
        if(!invoiceHistoryInstalled()||!Set.of("subscription_create","subscription_cycle").contains(str(invoice,"billing_reason")))return;
        var parent=invoice.path("parent").path("subscription_details");String id=str(invoice,"id"),state=str(invoice,"status");
        check(id.matches("in_[A-Za-z0-9_]{1,125}")&&a.subscription.equals(str(parent,"subscription"))&&a.id.equals(attempt(parent))
            &&a.customer.equals(str(invoice,"customer"))&&invoice.path("livemode").isBoolean()&&invoice.path("livemode").asBoolean()==gateway.isLive()
            &&"usd".equals(str(invoice,"currency"))&&Set.of("open","paid","draft","void","uncollectible").contains(state));
        if("draft".equals(state))return;
        boolean closed="void".equals(state);
        if(closed) {
            int updated=tx.execute(t->{db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,a.owner);
                return db.update("UPDATE stripe_membership_invoice SET state='VOID',revision=revision+1,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND invoice_id=? AND owner_id=? AND subscription_id=?",gateway.merchantId(),gateway.environment(),id,a.owner,a.subscription);
            });
            if(updated>0)return;
        }
        Plan plan=invoicedPlan(a,invoice);var line=only(invoice.path("lines"));
        check(line.path("quantity").asInt()==1&&line.path("amount").asLong(-1)==plan.priceMinor()
            &&!line.path("parent").path("subscription_item_details").path("proration").asBoolean());
        long start=line.path("period").path("start").asLong(-1),end=line.path("period").path("end").asLong(-1),created=invoice.path("created").asLong(-1);
        check(start>=0&&end>start&&created>=0);
        // A void invoice can have zero payable value. This snapshot is history, never a grant.
        if(closed&&invoice.has("total"))check(invoice.path("total").isIntegralNumber()&&invoice.path("total").asLong(-1)>=0);
        long amount=closed?(invoice.has("total")?invoice.path("total").asLong():plan.priceMinor()):membershipInvoiceTotal(invoice,plan.code(),plan.priceMinor());
        if(!closed&&MembershipPricing.POLICY.equals(str(parent.path("metadata"),"qf_tax_policy")))check(amount==plan.priceMinor());
        String next=closed?"VOID":"paid".equals(state)?"PROCESSING":"PENDING";
        tx.executeWithoutResult(t->{
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,a.owner);
            var old=db.queryForList("SELECT owner_id,subscription_id,state FROM stripe_membership_invoice WHERE merchant=? AND environment=? AND invoice_id=?",gateway.merchantId(),gateway.environment(),id);
            if(old.isEmpty())db.update("INSERT INTO stripe_membership_invoice(merchant,environment,invoice_id,owner_id,subscription_id,plan_code,amount_minor,monthly_credits,currency,state,starts_at,ends_at,provider_created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                gateway.merchantId(),gateway.environment(),id,a.owner,a.subscription,plan.code(),amount,plan.credits(),"USD",next,java.sql.Timestamp.from(Instant.ofEpochSecond(start)),java.sql.Timestamp.from(Instant.ofEpochSecond(end)),java.sql.Timestamp.from(Instant.ofEpochSecond(created)));
            else {
                check(a.owner.equals(old.get(0).get("owner_id"))&&a.subscription.equals(old.get(0).get("subscription_id")));
                if("VOID".equals(old.get(0).get("state"))) {check(!"paid".equals(state));return;}
                if("PENDING".equals(next)&&"PROCESSING".equals(old.get(0).get("state")))return;
                db.update("UPDATE stripe_membership_invoice SET plan_code=?,amount_minor=?,monthly_credits=?,state=?,revision=revision+1,checked_at=CURRENT_TIMESTAMP WHERE merchant=? AND environment=? AND invoice_id=?",plan.code(),amount,plan.credits(),next,gateway.merchantId(),gateway.environment(),id);
            }
        });
    }

    private void reconcilePendingInvoices(java.util.function.Consumer<String> enqueueInvoice) {
        if(!invoiceHistoryInstalled())return;
        // Old versions conflated bad debt and void invoices as CLOSED. Reclassify that
        // bounded history from authenticated reads; confirmed VOID invoices are not polled again.
        var ids=db.queryForList("SELECT f.invoice_id,f.subscription_id FROM stripe_membership_invoice f WHERE f.merchant=? AND f.environment=? AND f.invoice_id>? AND (f.state IN ('PENDING','PROCESSING') OR f.state='CLOSED' AND f.ends_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP)) AND NOT EXISTS(SELECT 1 FROM membership_period p WHERE p.owner_id=f.owner_id AND p.invoice_ref=CONCAT(f.merchant,':',f.environment,':',f.invoice_id)) ORDER BY f.invoice_id LIMIT 10",gateway.merchantId(),gateway.environment(),lastPendingInvoice);
        for(var row:ids) {
            String id=(String)row.get("invoice_id");lastPendingInvoice=id;
            try {
                var a=rows("subscription_id=?",row.get("subscription_id")).stream().findFirst().orElseThrow();
                var invoice=gateway.membershipInvoice(id);rememberInvoice(a,invoice);
                // A closed contract is no longer scanned for paid invoices. Recover its verified late receipt through the same durable inbox.
                if("paid".equals(str(invoice,"status")))enqueueInvoice.accept(id);
            }
            catch(RuntimeException pending){log.warn("Membership pending invoice awaiting reconciliation for {}",id);}
        }
        if(ids.size()<10)lastPendingInvoice="";
    }
}
