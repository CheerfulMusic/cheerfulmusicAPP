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
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StripeCheckoutGateway gateway;
    private final MembershipCreditPeriods periods;
    private final Environment env;
    private final ObjectMapper json = new ObjectMapper();
    private record Tier(String code, String price, int minor, int credits) {}
    private record Upgrade(String id, String owner, String attempt, String subscription, String customer, String item,
        String period, Instant start, Instant end, Tier from, Tier to, String state, String invoice,
        String evidence, long revision, Instant created) {
        int amount() { return to.minor - from.minor; }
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
        return db.query("SELECT * FROM stripe_membership_upgrade WHERE merchant=? AND environment=? AND "+where,
            (r,n)->new Upgrade(r.getString("id"),r.getString("owner_id"),r.getString("attempt_id"),
                r.getString("subscription_id"),r.getString("customer_id"),r.getString("item_id"),r.getString("period_ref"),
                r.getTimestamp("starts_at").toInstant(),r.getTimestamp("ends_at").toInstant(),
                new Tier(r.getString("from_plan"),r.getString("from_price"),r.getInt("from_minor"),r.getInt("from_credits")),
                new Tier(r.getString("to_plan"),r.getString("to_price"),r.getInt("to_minor"),r.getInt("to_credits")),
                r.getString("state"),r.getString("invoice_id"),r.getString("financial_evidence"),
                r.getLong("revision"),r.getTimestamp("created_at").toInstant()),args.toArray());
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
        for (var pending:rows("owner_id=? AND active_owner IS NOT NULL",owner)) reconcile(pending);
        var result=new LinkedHashMap<String,Object>();
        var period=periods.active(owner);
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
        if (open) {
            var u=pending.get(0);
            result.put("pendingOffer",Map.of("plan",u.to.code,"amountMinor",u.amount(),"credits",u.credits(),
                "monthlyMinor",u.to.minor,"monthlyCredits",u.to.credits,"periodRef",u.period,
                "fromPlan",u.from.code,"endsAt",u.end.toString()));
        }
        return result;
    }

    Map<String,Object> start(String owner, String target, String expectedPeriod, String expectedPlan) {
        if (!installed()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"会员升级暂未开放");
        var existing=rows("active_owner=?",owner);
        if (!existing.isEmpty()) {
            var upgrade=existing.get(0);
            require(upgrade.to.code.equals(target) && upgrade.period.equals(expectedPeriod));
            return reconcile(upgrade);
        }
        var period=periods.active(owner).orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"请先开通有效付费会员"));
        require(period.invoice().equals(expectedPeriod) && currentPlan(owner,period).equals(expectedPlan));
        var from=configured(expectedPlan); var to=configured(target);
        require(to.minor>from.minor && to.credits>from.credits);
        var attempts=db.queryForList("""
            SELECT id,subscription_id,customer_id FROM stripe_membership_checkout
            WHERE owner_id=? AND active_owner=? AND merchant=? AND environment=? AND status='active' AND cancel_at_end=FALSE
            """,owner,owner,gateway.merchantId(),gateway.environment());
        require(attempts.size()==1);
        var attempt=attempts.get(0);
        String subscription=(String)attempt.get("subscription_id"), customer=(String)attempt.get("customer_id");
        require((gateway.merchantId()+":"+gateway.environment()+":"+subscription).equals(period.subscription()));
        var sub=gateway.subscription(subscription);
        require(subscription.equals(text(sub,"id")) && customer.equals(text(sub,"customer"))
            && ((String)attempt.get("id")).equals(text(sub.path("metadata"),"qf_membership")));
        live(sub);
        require("active".equals(text(sub,"status")) && !sub.path("cancel_at_period_end").asBoolean()
            && (sub.path("pending_update").isMissingNode() || sub.path("pending_update").isNull()));
        var item=only(sub.path("items"));
        require(from.price.equals(text(item.path("price"),"id")) && item.path("quantity").asInt()!=0
            && item.path("quantity").asInt()==1 && item.path("current_period_start").asLong()==period.start().getEpochSecond()
            && item.path("current_period_end").asLong()==period.end().getEpochSecond());
        var price=gateway.membershipPrice(to.price);
        live(price);
        require(to.price.equals(text(price,"id")) && price.path("active").asBoolean() && "usd".equals(text(price,"currency"))
            && price.path("unit_amount").asLong(-1)==to.minor && "month".equals(text(price.path("recurring"),"interval"))
            && price.path("recurring").path("interval_count").asInt()==1 && "licensed".equals(text(price.path("recurring"),"usage_type")));
        String id=UUID.randomUUID().toString();
        var preview=gateway.previewMembershipUpgrade(subscription,text(item,"id"),to.price,period.start().getEpochSecond(),id);
        live(preview);
        require("usd".equals(text(preview,"currency")) && preview.path("amount_due").asLong(-1)==to.minor-from.minor);
        verifyLines(from,to,period.start(),period.end(),preview.path("lines"));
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
        });
        return reconcile(rows("id=?",id).get(0));
    }

    private Map<String,Object> reconcile(Upgrade upgrade) {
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
                require("CREATING".equals(upgrade.state) && upgrade.end.isAfter(Instant.now())
                    && upgrade.created.plusSeconds(72000).isAfter(Instant.now()));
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
        tx.executeWithoutResult(t->{
            lock(upgrade.owner);
            db.update("UPDATE stripe_membership_upgrade SET invoice_id=?,state=?,active_owner=?,revision=revision+1,next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",
                boundInvoice,closed?"CLOSED":"PENDING",closed?null:upgrade.owner,upgrade.id,upgrade.revision);
        });
        var result=new LinkedHashMap<String,Object>(); result.put("state",closed?"CLOSED":"PENDING");
        String url=text(original,"hosted_invoice_url");
        if (!closed && !url.isBlank()) {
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
        verifyLines(u.from,u.to,u.start,u.end,invoice.path("lines"));
        var allocations=invoice.path("payments");
        if (allocations.path("has_more").asBoolean()) allocations=gateway.paidMembershipPayments(text(invoice,"id"));
        var allocation=only(allocations);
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
        for (var upgrade:rows("ends_at>CURRENT_TIMESTAMP AND next_check<=CURRENT_TIMESTAMP AND state IN ('CREATING','PENDING','PAID') ORDER BY next_check LIMIT 10")) {
            try { reconcile(upgrade); }
            catch (RuntimeException failure) {
                db.update("UPDATE stripe_membership_upgrade SET next_check=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP) WHERE id=? AND revision=?",upgrade.id,upgrade.revision);
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Membership upgrade awaiting reconciliation {}",upgrade.id);
            }
        }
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
