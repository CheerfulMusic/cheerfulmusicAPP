package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A durable, owner-serialized upgrade. Only a paid provider invoice can release the extra credits. */
final class StripeMembershipUpgrades {
    private static final String CANCEL_REQUESTED="CANCEL_REQUESTED";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StripeCheckoutGateway gateway;
    private final MembershipCreditPeriods periods;
    private final Environment env;
    private final ObjectMapper json = new ObjectMapper();
    private record Tier(String code, String price, int minor, int credits) {}
    private record Upgrade(String id, String owner, String attempt, String subscription, String customer, String item,
        String period, Instant start, Instant end, Tier from, Tier to, String state, String invoice,
        String evidence, long revision, Instant created, Long total, boolean cancelling) {
        long amount() { return total == null ? to.minor - from.minor : total; }
        int credits() { return to.credits - from.credits; }
    }

    StripeMembershipUpgrades(JdbcTemplate db, TransactionTemplate tx, StripeCheckoutGateway gateway,
                             JdbcFencedCreditsLedger ledger, Environment env) {
        this.db=db; this.tx=tx; this.gateway=gateway; this.periods=ledger.membershipPeriods(); this.env=env;
    }

    boolean installed() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
            try (var tables=connection.getMetaData().getTables(connection.getCatalog(),null,"stripe_membership_upgrade",new String[]{"TABLE"})) {
                return tables.next();
            }
        }));
    }

    private List<Upgrade> rows(String where, Object... values) {
        var args=new ArrayList<Object>(List.of(gateway.merchantId(),gateway.environment()));
        args.addAll(Arrays.asList(values));
        boolean amounts=approvedAmountsInstalled();
        boolean intents=cancellationIntentsInstalled();
        return db.query("SELECT * FROM stripe_membership_upgrade WHERE merchant=? AND environment=? AND "+where,
            (r,n)->new Upgrade(r.getString("id"),r.getString("owner_id"),r.getString("attempt_id"),
                r.getString("subscription_id"),r.getString("customer_id"),r.getString("item_id"),r.getString("period_ref"),
                r.getTimestamp("starts_at").toInstant(),r.getTimestamp("ends_at").toInstant(),
                new Tier(r.getString("from_plan"),r.getString("from_price"),r.getInt("from_minor"),r.getInt("from_credits")),
                new Tier(r.getString("to_plan"),r.getString("to_price"),r.getInt("to_minor"),r.getInt("to_credits")),
                r.getString("state"),r.getString("invoice_id"),r.getString("financial_evidence"),
                r.getLong("revision"),r.getTimestamp("created_at").toInstant(),amounts?r.getObject("total_minor",Long.class):null,
                CANCEL_REQUESTED.equals(r.getString("state"))||intents&&r.getBoolean("cancel_requested")),args.toArray());
    }

    private boolean cancellationIntentsInstalled() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{
            try(var r=c.getMetaData().getColumns(c.getCatalog(),null,"stripe_membership_upgrade","cancel_requested")){return r.next();}
        }));
    }

    private boolean approvedAmountsInstalled() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c -> {
            try(var columns=c.getMetaData().getColumns(c.getCatalog(),null,"stripe_membership_upgrade","total_minor")) { return columns.next(); }
        }));
    }

    String currentPlan(String owner, MembershipCreditPeriods.Period period) {
        if (!installed()) return period.plan();
        return rows("owner_id=? AND period_ref=? AND state='PAID' ORDER BY to_minor DESC LIMIT 1",owner,period.invoice())
            .stream().map(u->u.to.code).findFirst().orElse(period.plan());
    }

    private Tier configured(String code) {
        var plan=StripeMemberships.PLANS.stream().filter(p->p.code().equals(code)).findFirst().orElseThrow(
            ()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown membership plan"));
        return new Tier(code,env.getProperty("qingfeng.stripe.memberships."+code+"-price-id",""),plan.priceMinor(),plan.credits());
    }

    Map<String,Object> status(String owner, boolean selling) {
        if (!installed()) return Map.of("available",false,"offers",List.of());
        var result=new LinkedHashMap<String,Object>();
        var period=periods.active(owner).filter(p -> !p.annual());
        var offers=new ArrayList<Map<String,Object>>();
        var pending=rows("owner_id=? AND active_owner IS NOT NULL",owner);
        boolean open=!pending.isEmpty();
        if (selling && period.isPresent() && !open) {
            var paid=period.get();
            var from=configured(currentPlan(owner,paid));
            for (var plan:StripeMemberships.PLANS) if (plan.priceMinor()>from.minor) {
                offers.add(Map.of("plan",plan.code(),"amountMinor",plan.priceMinor()-from.minor,
                    "credits",plan.credits()-from.credits,"monthlyMinor",plan.priceMinor(),"monthlyCredits",plan.credits(),
                    "periodRef",paid.invoice(),"fromPlan",from.code,"endsAt",paid.end().toString()));
            }
        }
        result.put("available",selling && period.isPresent());
        result.put("offers",offers);
        result.put("pending",open);
        result.put("needsReview",open && "MANUAL".equals(pending.get(0).state));
        result.put("cancelling",open && pending.get(0).cancelling);
        if (open) {
            var u=pending.get(0);
            result.put("pendingUpgradeId",u.id);
            result.put("legacyPending",u.amount()!=u.to.minor-u.from.minor);
            result.put("pendingOffer",Map.of("plan",u.to.code,"amountMinor",u.amount(),"credits",u.credits(),
                "monthlyMinor",u.to.minor,"monthlyCredits",u.to.credits,"periodRef",u.period,
                "fromPlan",u.from.code,"endsAt",u.end.toString()));
        }
        return result;
    }

    Map<String,Object> start(String owner, String target, String expectedPeriod, String expectedPlan) {
        return start(owner,target,expectedPeriod,expectedPlan,null,false);
    }

    Map<String,Object> start(String owner, String target, String expectedPeriod, String expectedPlan, Long approved, boolean quoteOnly) {
        if (!installed()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"会员升级暂未开放");
        var existing=rows("active_owner=?",owner);
        if (!existing.isEmpty()) {
            var upgrade=existing.get(0);
            require(upgrade.to.code.equals(target) && upgrade.period.equals(expectedPeriod));
            if(quoteOnly) return Map.of("amountMinor",upgrade.amount(),"baseAmountMinor",upgrade.to.minor-upgrade.from.minor,
                "taxIncluded",upgrade.amount()==upgrade.to.minor-upgrade.from.minor,"pending",true);
            if("MANUAL".equals(upgrade.state)) return Map.of("state","MANUAL");
            return reconcile(upgrade);
        }
        var period=periods.active(owner).orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"请先开通有效付费会员"));
        require(!period.annual());
        require(period.invoice().equals(expectedPeriod) && currentPlan(owner,period).equals(expectedPlan));
        var from=configured(expectedPlan); var to=configured(target);
        require(to.minor>from.minor && to.credits>from.credits);
        var attempts=db.queryForList("""
            SELECT id,subscription_id,customer_id FROM stripe_membership_checkout
            WHERE owner_id=? AND active_owner=? AND merchant=? AND environment=? AND status='active'
            """,owner,owner,gateway.merchantId(),gateway.environment());
        require(attempts.size()==1);
        var attempt=attempts.get(0);
        String subscription=(String)attempt.get("subscription_id"), customer=(String)attempt.get("customer_id");
        require((gateway.merchantId()+":"+gateway.environment()+":"+subscription).equals(period.subscription()));
        var sub=gateway.subscription(subscription);
        require(subscription.equals(text(sub,"id")) && customer.equals(text(sub,"customer"))
            && ((String)attempt.get("id")).equals(text(sub.path("metadata"),"qf_membership")));
        live(sub);
        require("active".equals(text(sub,"status"))
            && (sub.path("pending_update").isMissingNode() || sub.path("pending_update").isNull()));
        var item=only(sub.path("items"));
        require(from.price.equals(text(item.path("price"),"id")) && item.path("quantity").asInt()!=0
            && item.path("quantity").asInt()==1 && item.path("current_period_start").asLong()==period.start().getEpochSecond()
            && item.path("current_period_end").asLong()==period.end().getEpochSecond());
        var price=gateway.membershipPrice(to.price);
        MembershipPricing.requireInclusivePrice(price);
        // Migrate the source subscription to its matching inclusive Price before offering a fixed difference.
        MembershipPricing.requireInclusivePrice(gateway.membershipPrice(from.price));
        live(price);
        require(to.price.equals(text(price,"id")) && price.path("active").asBoolean() && "usd".equals(text(price,"currency"))
            && price.path("unit_amount").asLong(-1)==to.minor && "month".equals(text(price.path("recurring"),"interval"))
            && price.path("recurring").path("interval_count").asInt()==1 && "licensed".equals(text(price.path("recurring"),"usage_type")));
        String id=UUID.randomUUID().toString();
        var preview=gateway.previewMembershipUpgrade(subscription,text(item,"id"),to.price,period.start().getEpochSecond(),id);
        live(preview);
        long gross=gross(preview,to.minor-from.minor);
        require(gross==to.minor-from.minor);
        require("usd".equals(text(preview,"currency")) && preview.path("amount_due").asLong(-1)==gross);
        verifyLines(from,to,period.start(),period.end(),preview.path("lines"));
        long includedTax=MembershipPricing.includedTax(preview,gross);
        if(quoteOnly) return Map.of("amountMinor",gross,"baseAmountMinor",to.minor-from.minor,
            "taxMinor",includedTax,"taxIncluded",true,"pending",false);
        require(approved==null ? gross==to.minor-from.minor : approved==gross);
        require(gross==to.minor-from.minor || approvedAmountsInstalled());
        tx.executeWithoutResult(transaction->{
            lock(owner);
            var current=periods.active(owner).orElseThrow();
            require(current.equals(period) && currentPlan(owner,current).equals(expectedPlan));
            db.update("""
                INSERT INTO stripe_membership_upgrade(id,owner_id,active_owner,merchant,environment,attempt_id,
                    subscription_id,customer_id,item_id,period_ref,starts_at,ends_at,
                    from_plan,from_price,from_minor,from_credits,to_plan,to_price,to_minor,to_credits)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,owner,owner,gateway.merchantId(),gateway.environment(),attempt.get("id"),subscription,customer,
                text(item,"id"),period.invoice(),Timestamp.from(period.start()),Timestamp.from(period.end()),
                from.code,from.price,from.minor,from.credits,to.code,to.price,to.minor,to.credits);
            if(approvedAmountsInstalled()) db.update("UPDATE stripe_membership_upgrade SET total_minor=? WHERE id=?",gross,id);
        });
        return reconcile(rows("id=?",id).get(0));
    }

    private Map<String,Object> reconcile(Upgrade upgrade) {
        if(upgrade.cancelling&&!Set.of("PAID","CLOSED").contains(upgrade.state))return reconcileCancellation(upgrade);
        String invoice=upgrade.invoice;
        if (invoice==null) {
            var sub=gateway.subscription(upgrade.subscription);
            require(upgrade.subscription.equals(text(sub,"id")) && upgrade.customer.equals(text(sub,"customer")));
            live(sub);
            String candidate=StripeMembershipFunds.ref(sub.path("latest_invoice"));
            if (!candidate.isBlank()) {
                var latest=gateway.membershipInvoice(candidate);
                if (matches(upgrade,latest)) invoice=candidate;
            }
            if (invoice==null) {
                if(!"CREATING".equals(upgrade.state) || !upgrade.end.isAfter(Instant.now())
                    || !upgrade.created.plusSeconds(72000).isAfter(Instant.now())) {
                    return recoverUnresolved(upgrade,sub);
                }
                var item=only(sub.path("items"));
                require(upgrade.from.price.equals(text(item.path("price"),"id")));
                var updated=gateway.upgradeMembership(upgrade.subscription,upgrade.item,upgrade.to.price,upgrade.start.getEpochSecond(),upgrade.id);
                require(upgrade.subscription.equals(text(updated,"id")) && upgrade.customer.equals(text(updated,"customer")));
                invoice=StripeMembershipFunds.ref(updated.path("latest_invoice"));
                require(invoice.startsWith("in_"));
            }
        }
        var original=gateway.membershipInvoice(invoice);
        require(matches(upgrade,original));
        String state=text(original,"status");
        String boundInvoice=invoice;
        if ("paid".equals(state)) {
            var resolution=paid(upgrade,original,"",original);
            resolution.apply().run();
            return Map.of("state","PAID","expired",!upgrade.end.isAfter(Instant.now()));
        }
        require(Set.of("open","draft","void","uncollectible").contains(state));
        boolean closed=Set.of("void","uncollectible").contains(state);
        boolean review=!closed && !upgrade.end.isAfter(Instant.now());
        tx.executeWithoutResult(t->{
            lock(upgrade.owner);
            db.update("UPDATE stripe_membership_upgrade SET invoice_id=?,state=?,active_owner=?,revision=revision+1,next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",
                boundInvoice,closed?"CLOSED":review?"MANUAL":"PENDING",closed?null:upgrade.owner,upgrade.id,upgrade.revision);
        });
        var result=new LinkedHashMap<String,Object>(); result.put("state",closed?"CLOSED":review?"MANUAL":"PENDING");
        String url=text(original,"hosted_invoice_url");
        if (!closed && !review && !url.isBlank()) {
            var uri=java.net.URI.create(url);
            require("https".equals(uri.getScheme()) && "invoice.stripe.com".equals(uri.getHost()) && uri.getUserInfo()==null && uri.getPort()==-1);
            result.put("invoiceUrl",url);
        }
        return result;
    }

    private boolean matches(Upgrade u, JsonNode invoice) {
        var parent=invoice.path("parent").path("subscription_details");
        return "subscription_update".equals(text(invoice,"billing_reason")) && u.subscription.equals(text(parent,"subscription"))
            && u.attempt.equals(text(parent.path("metadata"),"qf_membership")) && u.customer.equals(text(invoice,"customer"))
            && invoice.path("created").asLong(-1)>=u.created.getEpochSecond()-1;
    }

    StripePaymentService.Resolution invoice(JsonNode invoice, String event, JsonNode resource) {
        if (!installed() || !"subscription_update".equals(text(invoice,"billing_reason"))) return null;
        var found=rows("invoice_id=?",text(invoice,"id"));
        if (found.isEmpty()) found=rows("attempt_id=? AND active_owner IS NOT NULL",text(invoice.path("parent").path("subscription_details").path("metadata"),"qf_membership"));
        require(found.size()==1 && matches(found.get(0),invoice));
        return paid(found.get(0),invoice,event,resource);
    }

    private StripePaymentService.Resolution paid(Upgrade u, JsonNode invoice, String event, JsonNode resource) {
        live(invoice);
        require(matches(u,invoice) && "paid".equals(text(invoice,"status")) && "usd".equals(text(invoice,"currency"))
            && invoice.path("amount_paid").asLong(-1)==u.amount() && invoice.path("amount_remaining").asLong(-1)==0);
        require(gross(invoice,u.to.minor-u.from.minor)==u.amount());
        verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
        var allocations=invoice.path("payments");
        if (allocations.path("has_more").asBoolean()) allocations=gateway.paidMembershipPayments(text(invoice,"id"));
        var allocation=StripeMemberships.singlePaidPayment(allocations);
        require("paid".equals(text(allocation,"status")) && text(invoice,"id").equals(text(allocation,"invoice"))
            && allocation.path("amount_paid").asLong(-1)==u.amount() && "usd".equals(text(allocation,"currency"))
            && "payment_intent".equals(text(allocation.path("payment"),"type")));
        live(allocation);
        var intent=gateway.retrievePaymentIntent(text(allocation.path("payment"),"payment_intent"));
        live(intent);
        require("succeeded".equals(text(intent,"status")) && "usd".equals(text(intent,"currency"))
            && u.customer.equals(text(intent,"customer")) && intent.path("amount_received").asLong(-1)==u.amount());
        var charge=intent.path("latest_charge");
        var payment=new StripeMembershipFunds.Payment(text(invoice,"id"),u.owner,u.customer,text(intent,"id"),text(charge,"id"),u.amount());
        if (!event.isBlank()) require(payment.charge().equals(StripeMembershipFunds.ref(resource.path("charge"))));
        var previous=u.evidence==null?StripeMembershipFunds.Evidence.empty():json.readValue(u.evidence,StripeMembershipFunds.Evidence.class);
        var funds=new StripeMembershipFunds(gateway).inspect(payment,charge,previous,event,resource);
        if (!"PAID".equals(u.state)) {
            var sub=gateway.subscription(u.subscription); live(sub);
            var item=only(sub.path("items"));
            require(u.subscription.equals(text(sub,"id")) && u.customer.equals(text(sub,"customer"))
                && u.to.price.equals(text(item.path("price"),"id")) && item.path("current_period_end").asLong()>=u.end.getEpochSecond());
        }
        String evidence="membership-upgrade:"+u.id+":"+funds.unfunded()+":"+funds.refundMinor()+":"+funds.disputeStatus();
        return new StripePaymentService.Resolution(true,evidence,()->tx.executeWithoutResult(t->{
            lock(u.owner);
            var current=rows("id=?",u.id).get(0);
            require(current.revision==u.revision);
            if (periods.active(u.owner).filter(p->p.invoice().equals(u.period)).isPresent()) {
                if (!funds.unfunded()) periods.supplement(u.owner,u.period,MembershipCreditPeriods.Supplement.UPGRADE,u.id,u.credits());
                periods.setUpgradeUnfunded(u.owner,u.id,funds.unfunded());
            }
            db.update("""
                UPDATE stripe_membership_upgrade SET state='PAID',active_owner=NULL,invoice_id=?,financial_evidence=?,
                    revision=revision+1,next_check=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP) WHERE id=? AND revision=?
                """,text(invoice,"id"),json.writeValueAsString(funds.evidence()),u.id,u.revision);
            if(financialSummaryInstalled())db.update("UPDATE stripe_membership_upgrade SET review_required=?,unfunded=? WHERE id=?",funds.reviewRequired(),funds.unfunded(),u.id);
        }),u.owner,funds.pending());
    }

    private static void verifyLines(Tier from, Tier to, Instant start, Instant end, JsonNode lines) {
        require(lines.path("data").isArray() && lines.path("data").size()==2 && lines.path("has_more").isBoolean() && !lines.path("has_more").asBoolean());
        long total=0;
        var prices=new HashSet<String>();
        for (var line:lines.path("data")) {
            String price=text(line.path("pricing").path("price_details"),"price");
            require(prices.add(price) && line.path("parent").path("subscription_item_details").path("proration").asBoolean()
                && line.path("period").path("start").asLong()==start.getEpochSecond()
                && line.path("period").path("end").asLong()==end.getEpochSecond());
            long expected=to.price.equals(price)?to.minor:from.price.equals(price)?-from.minor:Long.MIN_VALUE;
            require(line.path("amount").asLong(Long.MAX_VALUE)==expected); total+=expected;
        }
        require(total==to.minor-from.minor);
    }

    void reconcileDue() {
        if (!installed()) return;
        for (var upgrade:rows("(active_owner IS NOT NULL OR ends_at>TIMESTAMPADD(DAY,-180,CURRENT_TIMESTAMP)) AND next_check<=CURRENT_TIMESTAMP AND state IN ('CREATING','PENDING','PAID','MANUAL','CANCEL_REQUESTED') ORDER BY next_check LIMIT 10")) {
            // Manual and cancellation cases can only reconcile the original operation.
            try { reconcile(upgrade); }
            catch (RuntimeException failure) {
                if(upgrade.cancelling)waitForCancellation(upgrade);
                else if(upgrade.invoice==null && (!upgrade.end.isAfter(Instant.now()) || !upgrade.created.plusSeconds(72000).isAfter(Instant.now())))
                    markRecovery(upgrade,"MANUAL");
                else db.update("UPDATE stripe_membership_upgrade SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",upgrade.id,upgrade.revision);
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Membership upgrade awaiting reconciliation {}",upgrade.id);
            }
        }
    }

    private boolean financialSummaryInstalled() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{
            try(var columns=c.getMetaData().getColumns(c.getCatalog(),null,"stripe_membership_upgrade","review_required")){return columns.next();}
        }));
    }

    /** A complete authenticated scan can close an absent expired operation; partial/ambiguous scans require finance review. */
    private Map<String,Object> recoverUnresolved(Upgrade u, JsonNode sub) {
        String cursor=null;
        for(int page=0;page<10;page++) {
            var invoices=gateway.membershipUpgradeInvoices(u.subscription,u.created.getEpochSecond()-1,cursor);
            require(invoices.path("data").isArray() && invoices.path("has_more").isBoolean());
            for(var invoice:invoices.path("data")) if(matches(u,invoice)) {
                String id=text(invoice,"id");
                verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
                bindReviewedInvoice(u.id,u.revision,id);
                return reconcile(rows("id=?",u.id).get(0));
            }
            if(!invoices.path("has_more").asBoolean()) {
                var item=only(sub.path("items"));
                boolean absent=u.from.price.equals(text(item.path("price"),"id"))
                    && (sub.path("pending_update").isMissingNode() || sub.path("pending_update").isNull());
                return markRecovery(u,absent?"CLOSED":"MANUAL");
            }
            require(!invoices.path("data").isEmpty());
            String next=text(invoices.path("data").get(invoices.path("data").size()-1),"id");
            require(next.startsWith("in_") && !next.equals(cursor));cursor=next;
        }
        return markRecovery(u,"MANUAL");
    }

    private Map<String,Object> markRecovery(Upgrade u,String state) {
        String next=u.cancelling&&"MANUAL".equals(state)&&!cancellationIntentsInstalled()?CANCEL_REQUESTED:state;
        tx.executeWithoutResult(t->{lock(u.owner);
            require(db.update("UPDATE stripe_membership_upgrade SET state=?,active_owner=?,revision=revision+1,next_check=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",
                next,"CLOSED".equals(next)?null:u.owner,u.id,u.revision)==1);
        });
        return Map.of("state",next);
    }

    void bindReviewedInvoice(String id,long revision,String invoiceId) {
        bindReviewedInvoice(id,revision,invoiceId,()->{});
    }
    void bindReviewedInvoice(String id,long revision,String invoiceId,Runnable audit) {
        require(invoiceId!=null && invoiceId.matches("in_[A-Za-z0-9_]{1,125}"));
        var u=rows("id=?",id).stream().findFirst().orElseThrow();
        require(u.revision==revision && Set.of("CREATING","PENDING","MANUAL",CANCEL_REQUESTED).contains(u.state));
        var invoice=gateway.membershipInvoice(invoiceId);live(invoice);require(matches(u,invoice));
        verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
        require(gross(invoice,u.to.minor-u.from.minor)==u.amount());
        tx.executeWithoutResult(t->{lock(u.owner);
            require(db.update("UPDATE stripe_membership_upgrade SET invoice_id=?,state=CASE WHEN state='CANCEL_REQUESTED' THEN state ELSE 'PENDING' END,revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND revision=?",
                invoiceId,u.id,u.revision)==1);
            audit.run();
        });
    }

    void voidReviewedInvoice(String id,long revision,String invoiceId,Runnable audit) {
        var u=rows("id=?",id).stream().findFirst().orElseThrow();
        require(u.revision==revision && Set.of("PENDING","MANUAL").contains(u.state)
            && invoiceId!=null && invoiceId.equals(u.invoice));
        var invoice=gateway.membershipInvoice(invoiceId);live(invoice);require(matches(u,invoice));
        verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
        require(Set.of("open","void").contains(text(invoice,"status")) && invoice.path("amount_paid").asLong(-1)==0);
        // Persist the reviewed intent before an irreversible provider write. A lost response remains auditable.
        tx.executeWithoutResult(t->{lock(u.owner);
            require(rows("id=?",u.id).get(0).revision==u.revision);
            audit.run();
        });
        if("open".equals(text(invoice,"status")))gateway.voidMembershipInvoice(invoiceId);
        var after=gateway.membershipInvoice(invoiceId);live(after);
        require(matches(u,after) && "void".equals(text(after,"status")) && after.path("amount_paid").asLong(-1)==0);
        tx.executeWithoutResult(t->{lock(u.owner);
            require(db.update("UPDATE stripe_membership_upgrade SET state='CLOSED',active_owner=NULL,revision=revision+1 WHERE id=? AND revision=?",u.id,u.revision)==1);
        });
    }

    static long gross(JsonNode invoice,long base) {
        return StripeMemberships.billedMinor(invoice,base,true);
    }

    Map<String,Object> cancel(String owner,String id,String period) {
        var own=rows("id=? AND owner_id=?",id,owner).stream().findFirst().orElseThrow(
            ()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        require(own.period.equals(period));
        if(Set.of("PAID","CLOSED").contains(own.state))return Map.of("state",own.state);
        var requested=tx.execute(t->{
            lock(owner);var current=rows("id=? AND owner_id=?",id,owner).get(0);
            require(current.period.equals(period));
            if(Set.of("PAID","CLOSED").contains(current.state))return current;
            require(db.update("UPDATE stripe_membership_upgrade SET state='CANCEL_REQUESTED',revision=revision+1,next_check=CURRENT_TIMESTAMP WHERE id=? AND revision=?",
                current.id,current.revision)==1);
            if(cancellationIntentsInstalled())db.update("UPDATE stripe_membership_upgrade SET cancel_requested=TRUE WHERE id=?",current.id);
            return rows("id=?",id).get(0);
        });
        if(!CANCEL_REQUESTED.equals(requested.state))return Map.of("state",requested.state);
        try { return reconcileCancellation(requested); }
        catch(RuntimeException uncertain) {
            // The durable cancellation intent keeps the reservation; no new upgrade POST is issued.
            return waitForCancellation(requested);
        }
    }

    private Map<String,Object> waitForCancellation(Upgrade u) {
        db.update("UPDATE stripe_membership_upgrade SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=? AND active_owner IS NOT NULL",
            u.id,u.revision);
        return Map.of("state",CANCEL_REQUESTED);
    }

    private JsonNode cancellationSubscription(Upgrade u) {
        var sub=gateway.subscription(u.subscription);live(sub);
        require(u.subscription.equals(text(sub,"id")) && u.customer.equals(text(sub,"customer"))
            && u.attempt.equals(text(sub.path("metadata"),"qf_membership")));
        return sub;
    }

    private boolean originalSubscription(Upgrade u,JsonNode sub) {
        String price=text(only(sub.path("items")).path("price"),"id");
        return !price.isBlank() && (u.from.price.equals(price)||configured(u.from.code).price.equals(price)
            || Arrays.stream(env.getProperty("qingfeng.stripe.memberships."+u.from.code+"-legacy-price-ids","").split(","))
                .map(String::trim).filter(value->!value.isEmpty()).anyMatch(price::equals))
            && (sub.path("pending_update").isMissingNode()||sub.path("pending_update").isNull());
    }

    private Map<String,Object> reconcileCancellation(Upgrade u) {
        if(u.invoice==null) {
            var sub=cancellationSubscription(u);
            String cursor=null;boolean complete=false;
            var candidates=new LinkedHashMap<String,JsonNode>();
            for(int page=0;page<10;page++) {
                var invoices=gateway.membershipUpgradeInvoices(u.subscription,u.created.getEpochSecond()-1,cursor);
                require(invoices.path("data").isArray()&&invoices.path("has_more").isBoolean());
                for(var invoice:invoices.path("data"))if(matches(u,invoice)) {
                    live(invoice);verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
                    require(gross(invoice,u.to.minor-u.from.minor)==u.amount());
                    candidates.put(text(invoice,"id"),invoice);
                }
                if(!invoices.path("has_more").asBoolean()){complete=true;break;}
                require(!invoices.path("data").isEmpty());
                String next=text(invoices.path("data").get(invoices.path("data").size()-1),"id");
                require(next.startsWith("in_")&&!next.equals(cursor));cursor=next;
            }
            if(candidates.size()>1)return markRecovery(u,"MANUAL");
            if(complete&&candidates.size()==1) {
                String invoice=candidates.keySet().iterator().next();
                bindReviewedInvoice(u.id,u.revision,invoice);
                return reconcileCancellation(rows("id=?",u.id).get(0));
            }
            if(complete&&candidates.isEmpty()&&!u.created.plusSeconds(72000).isAfter(Instant.now())&&originalSubscription(u,sub))
                return markRecovery(u,"CLOSED");
            return waitForCancellation(u);
        }
        var invoice=gateway.membershipInvoice(u.invoice);live(invoice);require(matches(u,invoice));
        verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
        require(gross(invoice,u.to.minor-u.from.minor)==u.amount());
        if("paid".equals(text(invoice,"status"))) {
            paid(u,invoice,"",invoice).apply().run();return Map.of("state","PAID");
        }
        if(invoice.path("amount_paid").asLong(-1)!=0 || !Set.of("open","void").contains(text(invoice,"status")))
            return markRecovery(u,"MANUAL");
        if("open".equals(text(invoice,"status"))) {
            try { gateway.voidMembershipInvoice(u.invoice); }
            catch(StripeCheckoutGateway.StripeRemoteException unknown) { /* Read the provider again after a race or lost response. */ }
            invoice=gateway.membershipInvoice(u.invoice);live(invoice);require(matches(u,invoice));
            verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
            require(gross(invoice,u.to.minor-u.from.minor)==u.amount());
            if("paid".equals(text(invoice,"status"))) {
                paid(u,invoice,"",invoice).apply().run();return Map.of("state","PAID");
            }
        }
        if("void".equals(text(invoice,"status")) && invoice.path("amount_paid").asLong(-1)==0
            && originalSubscription(u,cancellationSubscription(u)))return markRecovery(u,"CLOSED");
        return waitForCancellation(u);
    }

    StripeMemberships.Plan invoicedPlan(String attempt, String price) {
        if (!installed()) return null;
        return rows("attempt_id=? AND to_price=? ORDER BY created_at DESC LIMIT 1",attempt,price).stream()
            .map(u->new StripeMemberships.Plan(u.to.code,u.to.minor,u.to.credits)).findFirst().orElse(null);
    }

    private void lock(String owner) { require(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()==1); }
    private void live(JsonNode node) { require(node.path("livemode").isBoolean() && node.path("livemode").asBoolean()==gateway.isLive()); }
    private static String text(JsonNode node, String key) { return node.path(key).asString(""); }
    private static JsonNode only(JsonNode page) {
        require(page.path("data").isArray() && page.path("data").size()==1 && page.path("has_more").isBoolean() && !page.path("has_more").asBoolean());
        return page.path("data").get(0);
    }
    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.CONFLICT,"会员或账单状态已改变，请刷新核对后继续");
    }
}
