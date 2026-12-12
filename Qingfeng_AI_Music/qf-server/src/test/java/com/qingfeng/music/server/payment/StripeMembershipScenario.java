package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** A provider transport fixture. All membership, checkout and balance writes use the real services. */
final class StripeMembershipScenario {
    private final JdbcTemplate db;
    private final JdbcFencedCreditsLedger ledger;
    private final ObjectMapper json=new ObjectMapper();
    private static final String SCOPE = "acct_offline12345678:sandbox:";
    private long start=Instant.now().getEpochSecond()-300;
    private String reference, subscriptionState="active", currency="usd", invoiceStatus="paid";
    private boolean completed, stopped, nextPeriod, externalPayment, upgradedCycle;
    private boolean annual;
    private String annualInterval = "year";
    private String checkoutMethod="card";
    private final List<JsonNode> refunds=new ArrayList<>();
    private ObjectNode dispute;
    private int invoiceReads;
    private int taxMinor;
    private boolean inclusiveTax, replacementPrice;
    private boolean missingReceiptPrice;
    private final MockEnvironment settings=new MockEnvironment();
    private int totalFor(int amount) { return amount+(inclusiveTax?0:taxMinor); }
    private ObjectNode independentDispute;
    StripeMembershipScenario(JdbcTemplate db,JdbcFencedCreditsLedger ledger) { this.db=db; this.ledger=ledger; }

    private String price(boolean first) {
        if (annual) return "price_BasicAnnual";
        if (first) return "price_Basic";
        return upgradedCycle ? "price_Standard" : replacementPrice ? "price_BasicNew" : "price_Basic";
    }

    private int amount(boolean first) {
        return annual ? 9504 : !first && upgradedCycle ? 2590 : 990;
    }

    private long endOfCycle(long cycleStart) {
        return annual ? Instant.ofEpochSecond(cycleStart).atOffset(ZoneOffset.UTC).plusYears(1).toEpochSecond() : cycleStart+86400;
    }

    private JsonNode session() {
        var s=json.createObjectNode().put("id","cs_member").put("mode","subscription").put("livemode",false)
            .put("client_reference_id",reference).put("status",completed?"complete":"open")
            .put("url","https://checkout.stripe.com/c/pay/cs_member");
        s.putObject("metadata").put("qf_membership",reference);
        if (!"card".equals(checkoutMethod)) {
            ((ObjectNode)s.path("metadata")).put("qf_payment_method",checkoutMethod);
            s.putArray("payment_method_types").add(checkoutMethod);
        }
        if (completed) s.put("subscription","sub_member").put("customer","cus_member");
        return s;
    }
    private JsonNode invoice(String id) {
        boolean first="in_first".equals(id);
        int amount=amount(first);
        long cycleStart = first ? start : endOfCycle(start);
        var data=json.createObjectNode().put("id",id).put("customer","cus_member").put("livemode",false)
            .put("currency",currency).put("created",cycleStart).put("amount_paid","paid".equals(invoiceStatus)?totalFor(amount):0).put("amount_remaining","open".equals(invoiceStatus)?totalFor(amount):0).put("hosted_invoice_url","https://invoice.stripe.com/i/demo").put("status",invoiceStatus)
            .put("billing_reason",first?"subscription_create":"subscription_cycle").put("collection_method","charge_automatically");
        var parent=data.putObject("parent").putObject("subscription_details").put("subscription","sub_member");
        parent.putObject("metadata").put("qf_membership",reference);
        if(inclusiveTax)((ObjectNode)parent.path("metadata")).put("qf_tax_policy",MembershipPricing.POLICY);
        var line=data.putObject("lines").put("has_more",false).putArray("data").addObject().put("quantity",1).put("amount",amount);
        line.putObject("pricing").putObject("price_details").put("price",price(first));
        if(missingReceiptPrice)((ObjectNode)line.path("pricing").path("price_details")).remove("price");
        line.putObject("parent").put("type","subscription_item_details").putObject("subscription_item_details").put("proration",false);
        line.putObject("period").put("start",cycleStart).put("end",endOfCycle(cycleStart));
        if(taxMinor>0) {
            data.put("subtotal",amount).put("subtotal_excluding_tax",inclusiveTax?amount-taxMinor:amount).put("total_excluding_tax",inclusiveTax?amount-taxMinor:amount)
                .put("total",totalFor(amount)).put("amount_due",totalFor(amount));
            data.putObject("automatic_tax").put("enabled",true).put("status","complete");
            data.putArray("total_taxes").addObject().put("amount",taxMinor).put("tax_behavior",inclusiveTax?"inclusive":"exclusive");
            line.putArray("taxes").addObject().put("amount",taxMinor).put("tax_behavior",inclusiveTax?"inclusive":"exclusive");
        }
        var payments=data.putObject("payments").put("has_more",false).putArray("data");
        payments.addObject().put("status","canceled");
        if (!externalPayment) payments.addObject().put("invoice",id).put("status","paid").put("amount_paid",totalFor(amount))
            .put("currency","usd").put("livemode",false).putObject("payment").put("type","payment_intent").put("payment_intent","pi_"+id);
        return data;
    }
    private ObjectNode charge(String invoiceId) {
        boolean first = "in_first".equals(invoiceId);
        int amount=totalFor(amount(first));
        long refunded = first ? refunds.stream().filter(item -> "succeeded".equals(item.path("status").asString()))
                .mapToLong(item -> item.path("amount").asLong()).sum() : 0;
        return json.createObjectNode().put("object","charge").put("id","ch_"+invoiceId).put("payment_intent","pi_"+invoiceId)
                .put("status","succeeded").put("currency","usd").put("customer","cus_member").put("amount",amount)
                .put("amount_captured",amount).put("amount_refunded",refunded).put("refunded",refunded==amount)
                .put("disputed",first && dispute!=null).put("paid",true).put("captured",true).put("livemode",false)
                .put("balance_transaction","txn_original");
    }
    private ObjectNode movement(String id,String source,String type,long amount,String status) {
        return json.createObjectNode().put("object","balance_transaction").put("id",id).put("source",source)
                .put("type",type).put("currency","usd").put("amount",amount).put("fee",0).put("net",amount)
                .put("status",status).putNull("exchange_rate");
    }
    private ObjectNode refund(String id,long amount) {
        return json.createObjectNode().put("object","refund").put("id",id).put("charge","ch_in_first")
                .put("payment_intent","pi_in_first").put("currency","usd").put("status","succeeded").put("amount",amount);
    }
    private JsonNode list(List<JsonNode> entries) {
        return json.valueToTree(Map.of("object","list","has_more",false,"data",entries));
    }
    private JsonNode transport(String method,String path,Map<String,String> fields) {
        if (path.startsWith("/invoice")) invoiceReads++;
        switch(path) {
            case "/account": return json.createObjectNode().put("id","acct_offline12345678").put("country","GB").put("charges_enabled",true);
            case "/prices/price_Basic", "/prices/price_Standard", "/prices/price_Premium",
                 "/prices/price_BasicAnnual", "/prices/price_StandardAnnual", "/prices/price_PremiumAnnual": {
                int minor = switch(path) {
                    case "/prices/price_Basic" -> 990;
                    case "/prices/price_Standard" -> 2590;
                    case "/prices/price_BasicAnnual" -> 9504;
                    case "/prices/price_StandardAnnual" -> 24864;
                    case "/prices/price_PremiumAnnual" -> 47904;
                    default -> 4990;
                };
                var p=json.createObjectNode().put("id",path.substring("/prices/".length())).put("active",true).put("livemode",false).put("currency","usd").put("unit_amount",minor);
                p.put("tax_behavior","inclusive");p.putObject("metadata").put("qf_tax_policy",MembershipPricing.POLICY);
                p.putObject("recurring").put("interval",path.endsWith("Annual")?annualInterval:"month").put("interval_count",1).put("usage_type","licensed"); return p;
            }
            case "/checkout/sessions": {
                assertEquals("POST",method); assertEquals("subscription",fields.get("mode"));
                assertEquals(checkoutMethod,fields.get("payment_method_types[0]")); assertEquals(price(true),fields.get("line_items[0][price]"));
                if (annual) assertEquals(MembershipPricing.POLICY,fields.get("subscription_data[metadata][qf_tax_policy]"));
                reference=fields.get("client_reference_id"); assertEquals(reference,fields.get("subscription_data[metadata][qf_membership]"));
                return session();
            }
            case "/checkout/sessions/cs_member": return session();
            case "/subscriptions/sub_member": {
                if ("POST".equals(method)) {
                    assertTrue(Set.of("true","false").contains(fields.get("cancel_at_period_end")));
                    stopped=Boolean.parseBoolean(fields.get("cancel_at_period_end"));
                }
                if ("DELETE".equals(method)) {
                    assertEquals(Map.of("invoice_now","false","prorate","false"),fields);
                    subscriptionState="canceled";stopped=false;
                }
                var s=json.createObjectNode().put("id","sub_member").put("customer","cus_member").put("status",subscriptionState)
                    .put("latest_invoice",nextPeriod?"in_second":"in_first").put("cancel_at_period_end",stopped).put("livemode",false);
                s.putObject("metadata").put("qf_membership",reference);return s;
            }
            case "/invoices": {
                var page=json.createObjectNode().put("has_more",false);
                var list=page.putArray("data");
                if("open".equals(fields.get("status"))) {if(nextPeriod&&"open".equals(invoiceStatus))list.addObject().put("id","in_second");return page;}
                if (nextPeriod&&"paid".equals(invoiceStatus)) list.addObject().put("id","in_second");
                list.addObject().put("id","in_first");return page;
            }
            case "/invoices/in_first","/invoices/in_second": return invoice(path.substring("/invoices/".length()));
            case "/invoice_payments": return list(List.of(json.createObjectNode().put("object","invoice_payment").put("invoice","in_first")
                    .put("status","paid").put("livemode",false).put("currency","usd").put("amount_paid",totalFor(990))
                    .set("payment",json.createObjectNode().put("type","payment_intent").put("payment_intent","pi_in_first"))));
            case "/charges/ch_in_first": return charge("in_first");
            case "/charges/ch_in_second": return charge("in_second");
            case "/refunds": return list(refunds);
            case "/disputes": return list(dispute==null?List.of():independentDispute==null?List.of(dispute):List.of(dispute,independentDispute));
            case "/disputes/du_membership": return dispute;
            case "/balance_transactions/txn_original": return movement("txn_original","ch_in_first","charge",990,"available");
            case "/balance_transactions/txn_full_debit": return movement("txn_full_debit","re_full","refund",-990,"available");
            case "/balance_transactions/txn_full_return": return movement("txn_full_return","re_full","refund_failure",990,"available");
            case "/balance_transactions/txn_refund_debit": return movement("txn_refund_debit","re_final","refund",-790,"available");
            case "/balance_transactions/txn_refund_return": return movement("txn_refund_return","re_final","refund_failure",790,"available");
            case "/balance_transactions/txn_partial_debit": return movement("txn_partial_debit","re_partial","refund",-200,"available");
            case "/balance_transactions/txn_partial_return": return movement("txn_partial_return","re_partial","refund_failure",200,"available");
            case "/payment_intents/pi_in_first","/payment_intents/pi_in_second": {
                String id=path.substring("/payment_intents/".length());
                var intent=json.createObjectNode().put("id",id).put("currency","usd")
                    .put("customer","cus_member").put("status","succeeded").put("livemode",false).put("amount_received",totalFor(amount(id.equals("pi_in_first"))));
                intent.set("latest_charge",charge(id.substring("pi_".length())));
                return intent;
            }
            default: throw new AssertionError(path);
        }
    }
    private StripeMemberships service() {
        db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at) VALUES('member','a',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        var gateway=new StripeCheckoutGateway(json,this::transport,"acct_offline12345678","whsec_local_fixture");
        var service=new StripeMemberships(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),gateway,ledger,
                settings.withProperty("qingfeng.stripe.memberships.basic-price-id","price_Basic")
                    .withProperty("qingfeng.stripe.memberships.standard-price-id","price_Standard")
                    .withProperty("qingfeng.stripe.memberships.premium-price-id","price_Premium")
                    .withProperty("qingfeng.stripe.memberships.basic-annual-price-id","price_BasicAnnual")
                    .withProperty("qingfeng.stripe.memberships.standard-annual-price-id","price_StandardAnnual")
                    .withProperty("qingfeng.stripe.memberships.premium-annual-price-id","price_PremiumAnnual")
                    .withProperty("qingfeng.stripe.memberships.paypal-enabled",Boolean.toString("paypal".equals(checkoutMethod)))
                    .withProperty("qingfeng.stripe.memberships.paypal-recurring-approved",Boolean.toString("paypal".equals(checkoutMethod))));
        ReflectionTestUtils.setField(service,"selling",true);
        return service;
    }

    void annualCheckoutAndRenewal() {
        annual = true;
        inclusiveTax = true;
        taxMinor = 1584;
        start = Instant.now().atOffset(ZoneOffset.UTC).minusMonths(13).minusDays(2).toEpochSecond();
        var service = service();
        var principal = new CreatorPrincipal("a");
        service.checkPricing(principal,true,true);
        var catalog = service.status(principal,true);
        assertEquals(true,catalog.get("annualAvailable"));
        assertEquals(false,catalog.get("available"));
        assertEquals(List.of(new StripeMemberships.Plan("basic-annual",9504,100),
            new StripeMemberships.Plan("standard-annual",24864,300),
            new StripeMemberships.Plan("premium-annual",47904,700)),catalog.get("annualPlans"));
        annualInterval = "month";
        assertEquals(503,assertThrows(ResponseStatusException.class,()->service.create(principal,"basic-annual")).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        service.checkPricing(principal,true);
        assertEquals(true,service.status(principal,true).get("available"));
        annualInterval = "year";
        var checkout = service.create(principal,"basic-annual");
        assertEquals(checkout,service.create(principal,"basic-annual"));
        assertThrows(ResponseStatusException.class,()->service.create(principal,"basic"));
        assertEquals(0,ledger.balance("a"));
        completed = true;
        inclusiveTax = false;
        assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_first"));
        inclusiveTax = true;
        service.verifyInvoice("in_first").apply().run();
        assertEquals(0,ledger.balance("a"));
        service.verifyInvoice("in_second").apply().run();
        service.verifyInvoice("in_second").apply().run();
        assertEquals(24,db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE owner_id='a'",Integer.class));
        assertEquals(100,ledger.balance("a"));
        var current = ledger.membershipPeriods().active("a").orElseThrow();
        assertEquals("basic-annual",current.plan());
        assertEquals(9504,current.priceMinor());
        assertEquals(Instant.ofEpochSecond(endOfCycle(endOfCycle(start))),current.end());
        assertEquals(List.of(),((Map<?,?>)service.status(principal,true).get("upgrade")).get("offers"));
        ledger.debit("a",10,"annual-download");
        assertEquals("member:invoice:" + current.invoice() + ":1",db.queryForObject(
            "SELECT batch_reference FROM p0_credit_allocation WHERE debit_reference='annual-download'",String.class));
        assertEquals(90,ledger.balance("a"));
        ledger.membershipPeriods().setStripePaymentUnfunded("a",current.invoice(),true);
        assertEquals(0,ledger.balance("a"));
        assertEquals(12,db.queryForObject("""
            SELECT COUNT(*) FROM p0_credit_batch WHERE membership_period_ref=? AND status='UNFUNDED'
            """,Integer.class,current.invoice()));
        ledger.membershipPeriods().setStripePaymentUnfunded("a",current.invoice(),false);
        assertEquals(90,ledger.balance("a"));
    }

    void upgradeRenewal() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql")).execute(db.getDataSource());
        var service=service();
        var principal=new CreatorPrincipal("a");
        start=Instant.now().getEpochSecond()-90000;
        service.create(principal,"basic"); completed=true;
        service.verifyInvoice("in_first").apply().run();
        db.update("""
            INSERT INTO stripe_membership_upgrade(id,owner_id,merchant,environment,attempt_id,subscription_id,
              customer_id,item_id,period_ref,starts_at,ends_at,from_plan,from_price,from_minor,from_credits,
              to_plan,to_price,to_minor,to_credits,state,invoice_id)
            VALUES('saved-upgrade','a','acct_offline12345678','sandbox',?,'sub_member','cus_member','si_member',?,
              ?,?,'basic','price_Basic',990,100,'standard','price_Standard',2590,300,'PAID','in_upgrade')
            """,reference,SCOPE+"in_first",java.sql.Timestamp.from(Instant.ofEpochSecond(start)),
            java.sql.Timestamp.from(Instant.ofEpochSecond(start+86400)));
        upgradedCycle=true;invoiceStatus="open";
        assertEquals("https://invoice.stripe.com/i/demo",service.paymentPage(principal).get("invoiceUrl"));
        invoiceStatus="paid";
        service.verifyInvoice("in_second").apply().run();
        service.verifyInvoice("in_second").apply().run();
        assertEquals(300,ledger.balance("a"));
        var current=ledger.membershipPeriods().active("a").orElseThrow();
        assertEquals("standard",current.plan()); assertEquals(2590,current.priceMinor());
        assertEquals(300,current.credits());
        // Replaying a basic invoice continues to use its original immutable price snapshot.
        service.verifyInvoice("in_first").apply().run();
        assertEquals(300,ledger.balance("a"));
    }

    void exercisePayPal() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V77__membership_checkout_payment_method.sql")).execute(db.getDataSource());
        checkoutMethod="paypal";
        var service=service();
        assertEquals(400,assertThrows(ResponseStatusException.class,()->service.create(new CreatorPrincipal("a"),"basic","paypal")).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
    }

    void exercise() {
        var service = service();
        var principal=new CreatorPrincipal("a");
        assertThrows(ResponseStatusException.class,()->service.create(new CreatorPrincipal("b"),"basic"));
        assertEquals(service.create(principal,"basic",checkoutMethod),service.create(principal,"basic",checkoutMethod));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_first"));
        completed=true;
        // Invoice arrives first, followed by its replay. No Checkout webhook is needed.
        service.verifyInvoice("in_first").apply().run(); service.verifyInvoice("in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        assertThrows(ResponseStatusException.class,()->service.create(principal,"basic"));
        var signal=invoice("in_second");
        assertTrue(StripeMemberships.isMembershipEvent("invoice.payment_failed",signal));
        service.signal("invoice.payment_failed",signal);
        subscriptionState="past_due";invoiceStatus="open";
        service.reconcileDue(i->fail("An unpaid invoice must not be discovered as paid"));
        assertEquals("past_due",service.status(principal,true).get("status"));
        assertEquals("https://invoice.stripe.com/i/demo",service.paymentPage(principal).get("invoiceUrl"));
        assertThrows(ResponseStatusException.class,()->service.paymentPage(new CreatorPrincipal("b")));
        assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_second"));
        assertEquals(100,ledger.balance("a"));
        subscriptionState="active";invoiceStatus="paid";nextPeriod=true;
        currency="eur";assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_second"));currency="usd";
        externalPayment=true;assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_second"));externalPayment=false;
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        var missing=new ArrayList<String>();service.reconcileDue(missing::add);
        assertEquals(List.of("in_second"),missing);
        service.verifyInvoice(missing.get(0)).apply().run();service.verifyInvoice("in_second").apply().run();
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(100,ledger.balance("a")); // the renewal starts in the future
        service.cancel(principal);
        var status=service.status(principal,false);
        assertEquals(true,status.get("cancelAtEnd"));assertNotNull(status.get("paidUntil"));
        assertEquals(100,ledger.balance("a"));
    }

    void refundLifecycle() {
        var service = service();
        var owner = new CreatorPrincipal("a");
        var periods = ledger.membershipPeriods();
        var access = new com.qingfeng.music.server.download.MusicMembershipAccess(db, true);
        var packs = new MemberPackOrders(db, ledger);
        service.create(owner,"basic");
        completed=true;
        service.verifyInvoice("in_first").apply().run();
        periods.supplement("a",SCOPE+"in_first",com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.TOPUP,
                "separate-payment",25);
        ledger.debit("a",10,"song-first-cycle");
        db.update("DELETE FROM stripe_membership_payment"); // This period predates local transaction binding.
        var partial = refund("re_partial",200);
        var finalPart = refund("re_final",790);
        refunds.add(partial);
        var partialObservation = service.verifyFinancial("refund.updated",partial,"pi_in_first");
        assertTrue(partialObservation.evidenceId().contains(":review:200:"));
        partialObservation.apply().run();
        assertEquals(115,ledger.balance("a"));
        assertNotNull(packs.quote("a",java.time.Duration.ZERO));
        assertNotNull(access.paidUntil("a"));

        var stale = service.verifyFinancial("refund.updated",partial,"pi_in_first");
        refunds.add(finalPart);
        var full = service.verifyFinancial("refund.updated",finalPart,"pi_in_first");
        full.apply().run();
        assertThrows(IllegalStateException.class, stale.apply()::run);
        assertEquals(0,ledger.balance("a")); // Add-on receipt survives; spendability follows base funding.
        assertNull(packs.quote("a",java.time.Duration.ZERO));
        assertNull(access.paidUntil("a"));
        subscriptionState="canceled";
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i -> fail("Original invoice is already bound"));
        var availableCheckout = service.status(owner,true);
        assertFalse(availableCheckout.containsKey("paidUntil"));
        assertFalse(availableCheckout.containsKey("nextPurchaseAt"));
        assertFalse(availableCheckout.containsKey("status"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        service.verifyFinancial("refund.updated",partial,"pi_in_first").apply().run();
        service.verifyInvoice("in_first").apply().run();
        assertEquals(0,ledger.balance("a"));
        assertEquals(990,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment", Long.class));

        finalPart.put("status","failed");
        var incomplete = service.verifyFinancial("refund.failed",finalPart,"pi_in_first");
        assertTrue(incomplete.pending());
        incomplete.apply().run();
        assertEquals(0,ledger.balance("a"));
        finalPart.put("balance_transaction","txn_refund_debit").put("failure_balance_transaction","txn_refund_return");
        var returned = service.verifyFinancial("refund.failed",finalPart,"pi_in_first");
        assertFalse(returned.pending());
        returned.apply().run();
        assertEquals(0,ledger.balance("a"));
        assertEquals(200,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment", Long.class));
        assertTrue(db.queryForObject("SELECT review_required FROM stripe_membership_payment",Boolean.class));
        partial.put("status","failed").put("balance_transaction","txn_partial_debit").put("failure_balance_transaction","txn_partial_return");
        service.verifyFinancial("refund.failed",partial,"pi_in_first").apply().run();
        service.verifyFinancial("refund.failed",finalPart,"pi_in_first").apply().run();
        assertEquals(115,ledger.balance("a"));
        assertNotNull(access.paidUntil("a"));

        db.update("UPDATE membership_period SET ends_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE invoice_ref=?",SCOPE+"in_first");
        start=db.queryForObject("SELECT CURRENT_TIMESTAMP",java.sql.Timestamp.class).toInstant().getEpochSecond()-86400;
        service.verifyInvoice("in_second").apply().run();
        service.verifyFinancial("refund.failed",finalPart,"pi_in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        assertEquals(SCOPE+"in_second",periods.active("a").orElseThrow().invoice());
    }

    void disputeLifecycle() {
        var service = service();
        service.create(new CreatorPrincipal("a"),"basic");
        completed=true;
        dispute=json.createObjectNode().put("object","dispute").put("id","du_membership").put("amount",990)
                .put("currency","usd").put("charge","ch_in_first").put("livemode",false)
                .put("payment_intent","pi_in_first").put("status","needs_response");
        var movements = dispute.putArray("balance_transactions");
        var open = service.verifyInvoice("in_first");
        assertTrue(open.pending());
        open.apply().run();
        var duplicateInvoice = service.verifyInvoice("in_first");
        assertTrue(duplicateInvoice.pending());
        duplicateInvoice.apply().run();
        assertEquals(100,ledger.balance("a"));
        dispute.put("status","lost");
        movements.add(movement("txn_withdrawal","du_membership","adjustment",-990,"available"));
        var loss = service.verifyFinancial("charge.dispute.closed",dispute,"pi_in_first");
        assertFalse(loss.pending());
        loss.apply().run();
        service.verifyInvoice("in_first").apply().run();
        assertEquals(0,ledger.balance("a"));
        dispute.put("status","won");
        movements.add(movement("txn_return_first","du_membership","adjustment",400,"available"));
        var returnMovement = movement("txn_returned","du_membership","adjustment",590,"pending");
        movements.add(returnMovement);
        var won = service.verifyFinancial("charge.dispute.closed",dispute,"pi_in_first");
        assertTrue(won.pending());
        won.apply().run();
        assertEquals(0,ledger.balance("a"));
        assertTrue(db.queryForObject("SELECT financial_evidence FROM stripe_membership_payment",String.class).contains("USD:400:"));
        refunds.add(refund("re_independent",100).put("status","pending"));
        independentDispute=dispute.deepCopy().put("id","du_independent").put("status","needs_response").put("amount",100);
        independentDispute.putArray("balance_transactions");
        returnMovement.put("status","available");
        var recovered = service.verifyFinancial("charge.dispute.funds_reinstated",dispute,"pi_in_first");
        assertTrue(recovered.pending()); // The independent pending refund does not preserve the old full loss.
        recovered.apply().run();
        assertEquals(100,ledger.balance("a"));
        service.verifyFinancial("charge.dispute.created",dispute,"pi_in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        ledger.debit("a",12,"song-after-dispute-return");
        dispute.put("status","lost");
        movements.remove(2);
        movements.remove(1);
        service.verifyFinancial("charge.dispute.closed",dispute,"pi_in_first").apply().run();
        assertEquals(88,ledger.balance("a"));
        assertTrue(db.queryForObject("SELECT review_required FROM stripe_membership_payment",Boolean.class));
        assertEquals("returned_conflict",db.queryForObject("SELECT dispute_status FROM stripe_membership_payment",String.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_payment", Integer.class));

        db.update("UPDATE membership_period SET ends_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE invoice_ref=?", SCOPE+"in_first");
        start=db.queryForObject("SELECT CURRENT_TIMESTAMP",java.sql.Timestamp.class).toInstant().getEpochSecond()-86400;
        service.verifyInvoice("in_second").apply().run();
        service.verifyFinancial("charge.dispute.closed",dispute,"pi_in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        assertEquals(SCOPE+"in_second",ledger.membershipPeriods().active("a").orElseThrow().invoice());
    }

    void earlyWinDoesNotBecomeLateLoss() {
        var service = service();
        service.create(new CreatorPrincipal("a"),"basic");
        completed=true;
        dispute=json.createObjectNode().put("object","dispute").put("id","du_membership").put("amount",990)
                .put("currency","usd").put("charge","ch_in_first").put("livemode",false)
                .put("payment_intent","pi_in_first").put("status","won");
        var movements = dispute.putArray("balance_transactions");
        service.verifyFinancial("charge.dispute.closed",dispute,"pi_in_first").apply().run();
        ledger.debit("a",6,"song-after-early-win");
        dispute.put("status","lost");
        movements.add(movement("txn_old","du_membership","adjustment",-990,"available"));
        service.verifyFinancial("charge.dispute.created",dispute,"pi_in_first").apply().run();
        assertEquals(94,ledger.balance("a"));
        assertTrue(db.queryForObject("SELECT review_required FROM stripe_membership_payment",Boolean.class));
    }

    void taxedPaymentRetainsPaidBenefitsAfterStoppingRenewalAndRefundsUseTheGrossAmount() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"))
            .execute(db.getDataSource());
        taxMinor=198;
        var service=service();var owner=new CreatorPrincipal("a");
        service.create(owner,"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();service.verifyInvoice("in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        var paid=ledger.membershipPeriods().active("a").orElseThrow();
        assertEquals("basic",paid.plan());assertEquals(1188,paid.priceMinor());
        assertEquals(990,db.queryForObject("SELECT price_minor FROM stripe_membership_checkout",Long.class));
        service.checkPricing(owner,true);
        var upgrade=(Map<?,?>)service.status(owner,true).get("upgrade");
        var offers=(List<?>)upgrade.get("offers");
        assertEquals(1600,((Map<?,?>)offers.get(0)).get("amountMinor"));
        service.cancel(owner);
        var status=service.status(owner,true);
        assertEquals(true,status.get("cancelAtEnd"));assertEquals(paid.end().toString(),status.get("paidUntil"));
        assertEquals(100,ledger.balance("a"));
        var full=refund("re_tax",1188);refunds.add(full);
        service.verifyFinancial("refund.updated",full,"pi_in_first").apply().run();
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());assertEquals(0,ledger.balance("a"));
        assertEquals(1188,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment",Long.class));
        service.verifyInvoice("in_first").apply().run();assertEquals(0,ledger.balance("a"));
    }

    void resumeRenewalWhilePaidAndRejectWhenNextPeriodAlreadyPurchased() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V16__payment_orders.sql")).execute(db.getDataSource());
        var service=service();var owner=new CreatorPrincipal("a");
        service.create(owner,"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();
        var paid=ledger.membershipPeriods().active("a").orElseThrow();
        service.cancel(owner);
        service.reconcileDue(i->fail("The paid invoice is already recorded"));
        assertEquals(true,service.status(owner,true).get("canResumeRenewal"));
        service.resumeRenewal(owner);
        var resumed=service.status(owner,true);
        assertEquals(false,resumed.get("cancelAtEnd"));
        assertEquals(paid.end().toString(),resumed.get("paidUntil"));
        assertEquals(100,ledger.balance("a"));
        service.cancel(owner);
        var next=paid.end();
        ledger.membershipPeriods().open("a",new MembershipCreditPeriods.Period("fixture-next","fixture-sub","basic",
            next,next.plusSeconds(86400),100,990,"USD"));
        assertThrows(ResponseStatusException.class,()->service.resumeRenewal(owner));
        assertEquals(true,service.status(owner,true).get("cancelAtEnd"));
    }

    void inclusivePaymentKeepsTheWebsiteTotalAndPaidRightsAfterStoppingRenewal() {
        inclusiveTax=true;taxMinor=165;
        var service=service();var owner=new CreatorPrincipal("a");
        service.create(owner,"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();service.verifyInvoice("in_first").apply().run();
        assertEquals(100,ledger.balance("a"));
        var paid=ledger.membershipPeriods().active("a").orElseThrow();
        assertEquals(990,paid.priceMinor());
        service.cancel(owner);
        assertEquals(paid.end().toString(),service.status(owner,true).get("paidUntil"));
        assertEquals(100,ledger.balance("a"));
        var full=refund("re_inclusive",990);refunds.add(full);
        service.verifyFinancial("refund.updated",full,"pi_in_first").apply().run();
        assertEquals(0,ledger.balance("a"));
        assertEquals(990,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment",Long.class));
    }

    void taxOnlyPriceReplacementRenewsTheSameSubscriptionWithoutDuplicateCredits() {
        inclusiveTax=true;taxMinor=165;
        var service=service();start=Instant.now().getEpochSecond()-90000;
        service.create(new CreatorPrincipal("a"),"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();
        settings.withProperty("qingfeng.stripe.memberships.basic-price-id","price_BasicNew");
        replacementPrice=true;
        service.verifyInvoice("in_second").apply().run();service.verifyInvoice("in_second").apply().run();
        assertEquals(100,ledger.balance("a"));
        assertEquals(990,ledger.membershipPeriods().active("a").orElseThrow().priceMinor());
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals("price_Basic",db.queryForObject("SELECT price_id FROM stripe_membership_checkout",String.class));
    }

    void backfillAfterCancellation() {
        var service = service();
        service.create(new CreatorPrincipal("a"),"basic");
        completed=true;
        service.verifyInvoice("in_first").apply().run();
        db.update("DELETE FROM stripe_membership_payment"); // An old paid event completed before the payment table existed.
        db.update("UPDATE stripe_membership_checkout SET active_owner=NULL,status='canceled',cancel_at_end=TRUE");
        var requested = new ArrayList<String>();
        service.reconcileDue(requested::add);
        assertEquals(List.of("in_first"),requested);
        service.verifyInvoice(requested.get(0)).apply().run();
        requested.clear();
        service.reconcileDue(requested::add);
        assertTrue(requested.isEmpty());
        assertEquals(100,ledger.balance("a"));
    }

    void missingInvoicePriceCannotMatchBlankLegacyConfiguration() {
        var service=service();service.create(new CreatorPrincipal("a"),"basic");completed=true;
        settings.withProperty("qingfeng.stripe.memberships.basic-legacy-price-ids"," , , ");missingReceiptPrice=true;
        assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_first"));
        assertEquals(0,ledger.balance("a"));assertTrue(ledger.membershipPeriods().active("a").isEmpty());
    }

    void missedRefundIsFoundBySweep() {
        var service=service();service.create(new CreatorPrincipal("a"),"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();assertEquals(100,ledger.balance("a"));
        db.update("UPDATE stripe_membership_checkout SET active_owner=NULL,status='canceled',cancel_at_end=TRUE");
        refunds.add(refund("re_missed",990));
        service.reconcileDue(i->fail("The invoice is already bound"));
        assertEquals(0,ledger.balance("a"));assertTrue(ledger.membershipPeriods().active("a").isEmpty());
        assertEquals(990,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment",Long.class));
    }

    void auditLatePaidInvoiceAfterContractCloses() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql")).execute(db.getDataSource());
        start=Instant.now().getEpochSecond()-86400-300;inclusiveTax=true;taxMinor=165;
        var service=service();var owner=new CreatorPrincipal("a");service.create(owner,"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();assertEquals(0,ledger.balance("a"));
        nextPeriod=true;invoiceStatus="open";subscriptionState="past_due";
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i->fail("No new paid invoice yet"));
        assertEquals("PENDING",db.queryForObject("SELECT state FROM stripe_membership_invoice WHERE invoice_id='in_second'",String.class));
        subscriptionState="canceled";db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i->fail("No new paid invoice yet"));
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        invoiceStatus="paid";
        for(int pass=0;pass<3;pass++) {
            var pending=new ArrayList<String>();service.reconcileDue(pending::add);
            for(String invoice:pending)service.verifyInvoice(invoice).apply().run();
        }
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class),"A fetched, authenticated paid invoice must recover even if its contract has already closed");
        assertEquals(100,ledger.balance("a"));
    }

    void pendingRenewalHistory(boolean paidAfterwards) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql")).execute(db.getDataSource());
        inclusiveTax=true;taxMinor=165;
        var service=service();var owner=new CreatorPrincipal("a");service.create(owner,"basic");completed=true;
        service.verifyInvoice("in_first").apply().run();assertEquals(100,ledger.balance("a"));
        nextPeriod=true;invoiceStatus="open";subscriptionState="past_due";
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(i->fail("Unpaid invoices must not be granted"));
        var history=new MembershipBillsController(db);var pending=history.list(owner,0);
        assertEquals(2,pending.items().size());assertFalse(pending.hasMore());
        var bill=pending.items().stream().filter(b->b.id().equals(SCOPE+"in_second")).findFirst().orElseThrow();
        assertEquals("PENDING",bill.state());assertEquals("RENEWAL",bill.kind());assertEquals(990,bill.amountMinor());assertEquals(100,bill.credits());
        assertEquals(0,history.list(new CreatorPrincipal("b"),0).items().size());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        if(paidAfterwards) {
            invoiceStatus="paid";service.verifyInvoice("in_second").apply().run();
            assertEquals(2,history.list(owner,0).items().size());assertTrue(history.list(owner,0).items().stream().allMatch(b->b.state().equals("PAID")));
            service.verifyInvoice("in_second").apply().run();assertEquals(2,history.list(owner,0).items().size());
        } else {
            invoiceStatus="void";db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(i->fail("No new paid invoice"));
            assertEquals("CLOSED",history.list(owner,0).items().stream().filter(b->b.id().equals(SCOPE+"in_second")).findFirst().orElseThrow().state());
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        }
    }

    void signedFinancialCallbacks(boolean disputeEvent, boolean expired) throws Exception {
        db.execute("CREATE TABLE payment_webhook_inbox(provider VARCHAR(24),merchant_scope VARCHAR(128) DEFAULT 'LEGACY_UNKNOWN',env_scope VARCHAR(16) DEFAULT 'LEGACY_UNKNOWN',event_id VARCHAR(128),event_type VARCHAR(96),payload VARCHAR(30000),payload_hash VARCHAR(64),status VARCHAR(24),attempts INT,next_attempt_at TIMESTAMP,created_at TIMESTAMP,updated_at TIMESTAMP,lease_token VARCHAR(36),lease_until TIMESTAMP,last_error VARCHAR(128),PRIMARY KEY(provider,merchant_scope,env_scope,event_id))");
        db.execute("CREATE TABLE payment_inbox_attempt(id VARCHAR(36) PRIMARY KEY,provider VARCHAR(24),merchant_scope VARCHAR(128),env_scope VARCHAR(16),event_id VARCHAR(128),attempt INT,result VARCHAR(24),evidence_id VARCHAR(512),created_at TIMESTAMP)");
        db.execute("CREATE TABLE payment_inbox_review(id VARCHAR(36) PRIMARY KEY,provider VARCHAR(24),merchant_scope VARCHAR(128),env_scope VARCHAR(16),event_id VARCHAR(128),reviewer VARCHAR(128),reason VARCHAR(1000),action VARCHAR(24),created_at TIMESTAMP)");
        db.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY, provider VARCHAR(24), provider_capture_id VARCHAR(128), status VARCHAR(24), creator_id VARCHAR(36), currency CHAR(3))");
        db.execute("CREATE TABLE distribution_payment(order_id VARCHAR(36) PRIMARY KEY, provider VARCHAR(32), merchant VARCHAR(64), environment VARCHAR(16), intent_id VARCHAR(128))");
        var member = service();
        member.create(new CreatorPrincipal("a"), "basic");
        completed = true;
        var gateway = new StripeCheckoutGateway(json, (method, path, fields) -> {
            if (path.equals("/refunds/re_full")) return refunds.get(0);
            if (path.equals("/refunds/re_credit")) return json.createObjectNode().put("object", "refund")
                    .put("id", "re_credit").put("payment_intent", "pi_credit").put("amount", 50)
                    .put("currency", "usd").put("status", "pending");
            return transport(method, path, fields);
        }, "acct_offline12345678", "whsec_local_fixture");
        var tx = new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        var payments = org.mockito.Mockito.spy(new StripePaymentService(db, tx, ledger,
                new PaymentCatalog(new MockEnvironment()), gateway, json, new PaymentInbox(db, tx)));
        org.mockito.Mockito.doReturn(true).when(payments).schemaReady();
        ReflectionTestUtils.setField(payments, "memberships", member);
        var releases = new DistributionPayments(db, tx, null, gateway, null);
        ReflectionTestUtils.setField(payments, "distributionPayments", releases);
        var routes = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        routes.registerSingleton("releaseFinancialEvents", new DistributionFinancialEvents(db, tx, releases, gateway, null, true));
        ReflectionTestUtils.setField(payments, "releaseFunds", routes.getBeanProvider(DistributionFinancialEvents.class));
        var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new StripePaymentController(payments)).build();
        if (!disputeEvent) {
            var refund = refund("re_full", 990);
            refunds.add(refund);
            signed(http, payments, "evt_beforeinvoice", "refund.created", refund);
            assertEquals(0L, ledger.balance("a"));
            signed(http, payments, "evt_paidinvoice", "invoice.paid", invoice("in_first"));
            signed(http, payments, "evt_refundagain", "refund.updated", refund);
            assertEquals(0L, ledger.balance("a"));
            assertEquals(990L, db.queryForObject("SELECT refund_minor FROM stripe_membership_payment", Long.class));
            assertTrue(ledger.membershipPeriods().active("a").isEmpty());
            if (expired) renewBeforeFundsReturn(http,payments);
            refund.put("status","failed").put("balance_transaction","txn_full_debit")
                    .put("failure_balance_transaction","txn_full_return");
            signed(http,payments,"evt_refundreturn","refund.failed",refund);
            assertEquals(100L,ledger.balance("a"));
        } else {
            signed(http, payments, "evt_paidinvoice", "invoice.paid", invoice("in_first"));
            assertEquals(100L, ledger.balance("a"));
            ledger.debit("a", 30, "paid-first-cycle");
            ledger.membershipPeriods().supplement("a", SCOPE+"in_first",
                    com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.TOPUP,"another-payment",5);
            dispute = json.createObjectNode().put("object", "dispute").put("id", "du_membership").put("amount", 990)
                    .put("currency", "usd").put("charge", "ch_in_first").put("livemode", false)
                    .put("payment_intent", "pi_in_first").put("status", "lost");
            var movements = dispute.putArray("balance_transactions");
            movements.add(movement("txn_withdrawal", "du_membership", "adjustment", -990, "available"));
            signed(http, payments, "evt_verifiedloss", "charge.dispute.closed", dispute);
            assertEquals(0L, ledger.balance("a")); // Retained add-on is frozen with its base period.
            assertTrue(ledger.membershipPeriods().active("a").isEmpty());
            if (expired) renewBeforeFundsReturn(http,payments);
            dispute.put("status", "won");
            movements.add(movement("txn_returned", "du_membership", "adjustment", 990, "available"));
            signed(http, payments, "evt_fundsreturn", "charge.dispute.funds_reinstated", dispute);
            signed(http, payments, "evt_repeatedwin", "charge.dispute.closed", dispute);
            assertEquals(expired ? 100L : 75L, ledger.balance("a"));
            assertTrue(ledger.membershipPeriods().active("a").isPresent());
        }
        int expectedPeriods = expired ? 2 : 1;
        assertEquals(SCOPE + (expired ? "in_second" : "in_first"), ledger.membershipPeriods().active("a").orElseThrow().invoice());
        assertEquals(expectedPeriods, db.queryForObject("SELECT COUNT(*) FROM stripe_membership_payment", Integer.class));
        assertEquals(expectedPeriods, db.queryForObject("SELECT COUNT(*) FROM membership_period", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM payment_order", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM distribution_payment", Integer.class));
        db.update("INSERT INTO payment_order VALUES('ordinary','STRIPE_SANDBOX','pi_credit','PAID','b','USD')");
        int beforeOrdinaryRefund = invoiceReads;
        long originalBalance = ledger.balance("a");
        signed(http, payments, "evt_regularcredit", "refund.updated", json.createObjectNode().put("id", "re_credit"), true);
        assertEquals(beforeOrdinaryRefund,invoiceReads);
        assertEquals(originalBalance, ledger.balance("a"));
        assertEquals(expectedPeriods, db.queryForObject("SELECT COUNT(*) FROM stripe_membership_payment", Integer.class));
    }

    private void renewBeforeFundsReturn(org.springframework.test.web.servlet.MockMvc http, StripePaymentService payments) throws Exception {
        long boundary = Instant.now().getEpochSecond() - 2;
        start = boundary - 86400;
        db.update("UPDATE membership_period SET ends_at=? WHERE invoice_ref=?",
                java.sql.Timestamp.from(Instant.ofEpochSecond(boundary)), SCOPE + "in_first");
        signed(http,payments,"evt_renewalinvoice","invoice.paid",invoice("in_second"));
        assertEquals(100L,ledger.balance("a"));
    }

    private void signed(org.springframework.test.web.servlet.MockMvc http, StripePaymentService payments,
                        String id, String kind, JsonNode resource) throws Exception {
        signed(http, payments, id, kind, resource, false);
    }

    private void signed(org.springframework.test.web.servlet.MockMvc http, StripePaymentService payments,
                        String id, String kind, JsonNode resource, boolean pending) throws Exception {
        String body = json.writeValueAsString(Map.of("id", id, "object", "event", "api_version", "2025-03-31.basil",
                "livemode", false, "type", kind, "data", Map.of("object", resource)));
        String signature = StripeCheckoutGatewayTest.signature(body, "whsec_local_fixture", Instant.now().getEpochSecond());
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/public/stripe/webhook")
                .header("Stripe-Signature", signature).contentType("application/json").content(body);
        http.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertEquals("PENDING", db.queryForObject("SELECT status FROM payment_webhook_inbox WHERE event_id=?", String.class, id));
        assertTrue(payments.processNextEvent());
        assertEquals(pending ? "PENDING" : "DONE", db.queryForObject("SELECT status FROM payment_webhook_inbox WHERE event_id=?", String.class, id));
        http.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertFalse(payments.processNextEvent());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM payment_inbox_attempt WHERE event_id=? AND result=?", Integer.class, id, pending ? "WAITING" : "DONE"));
    }

    void refundBeforeInvoice() {
        var service = service();
        var owner = new CreatorPrincipal("a");
        service.create(owner,"basic");
        completed=true;
        var refund = refund("re_full",990);
        refunds.add(refund);
        service.verifyFinancial("refund.created",refund,"pi_in_first").apply().run();
        service.verifyInvoice("in_first").apply().run();
        assertEquals(0,ledger.balance("a"));
        assertFalse(service.status(owner,true).containsKey("paidUntil"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals("UNFUNDED",db.queryForObject("SELECT status FROM p0_credit_batch WHERE source_type='MONTHLY'",String.class));
    }
}
