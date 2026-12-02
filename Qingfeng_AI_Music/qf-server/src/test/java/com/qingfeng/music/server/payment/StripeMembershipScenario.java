package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** A provider transport fixture. All membership, checkout and balance writes use the real services. */
final class StripeMembershipScenario {
    private final JdbcTemplate db;
    private final JdbcFencedCreditsLedger ledger;
    private final ObjectMapper json=new ObjectMapper();
    private final long start=Instant.now().getEpochSecond()-300;
    private String reference, subscriptionState="active", currency="usd", invoiceStatus="paid";
    private boolean completed, stopped, nextPeriod, externalPayment;
    StripeMembershipScenario(JdbcTemplate db,JdbcFencedCreditsLedger ledger) { this.db=db; this.ledger=ledger; }

    private JsonNode session() {
        var s=json.createObjectNode().put("id","cs_member").put("mode","subscription").put("livemode",false)
            .put("client_reference_id",reference).put("status",completed?"complete":"open")
            .put("url","https://checkout.stripe.com/c/pay/cs_member");
        s.putObject("metadata").put("qf_membership",reference);
        if (completed) s.put("subscription","sub_member").put("customer","cus_member");
        return s;
    }
    private JsonNode invoice(String id) {
        boolean first="in_first".equals(id);
        var data=json.createObjectNode().put("id",id).put("customer","cus_member").put("livemode",false)
            .put("currency",currency).put("amount_paid",990).put("amount_remaining","open".equals(invoiceStatus)?990:0).put("hosted_invoice_url","https://invoice.stripe.com/i/demo").put("status",invoiceStatus)
            .put("billing_reason",first?"subscription_create":"subscription_cycle").put("collection_method","charge_automatically");
        var parent=data.putObject("parent").putObject("subscription_details").put("subscription","sub_member");
        parent.putObject("metadata").put("qf_membership",reference);
        var line=data.putObject("lines").put("has_more",false).putArray("data").addObject().put("quantity",1).put("amount",990);
        line.putObject("pricing").putObject("price_details").put("price","price_Basic");
        line.putObject("parent").put("type","subscription_item_details").putObject("subscription_item_details").put("proration",false);
        line.putObject("period").put("start",first?start:start+86400).put("end",first?start+86400:start+172800);
        var payments=data.putObject("payments").put("has_more",false).putArray("data");
        payments.addObject().put("status","canceled");
        if (!externalPayment) payments.addObject().put("invoice",id).put("status","paid").put("amount_paid",990)
            .put("currency","usd").put("livemode",false).putObject("payment").put("type","payment_intent").put("payment_intent","pi_"+id);
        return data;
    }
    private JsonNode transport(String method,String path,Map<String,String> fields) {
        switch(path) {
            case "/account": return json.createObjectNode().put("id","acct_offline12345678");
            case "/prices/price_Basic": {
                var p=json.createObjectNode().put("id","price_Basic").put("active",true).put("livemode",false).put("currency","usd").put("unit_amount",990);
                p.putObject("recurring").put("interval","month").put("interval_count",1).put("usage_type","licensed"); return p;
            }
            case "/checkout/sessions": {
                assertEquals("POST",method); assertEquals("subscription",fields.get("mode"));
                assertEquals("card",fields.get("payment_method_types[0]")); assertEquals("price_Basic",fields.get("line_items[0][price]"));
                reference=fields.get("client_reference_id"); assertEquals(reference,fields.get("subscription_data[metadata][qf_membership]"));
                return session();
            }
            case "/checkout/sessions/cs_member": return session();
            case "/subscriptions/sub_member": {
                if ("POST".equals(method)) {assertEquals("true",fields.get("cancel_at_period_end")); stopped=true;}
                var s=json.createObjectNode().put("id","sub_member").put("customer","cus_member").put("status",subscriptionState)
                    .put("latest_invoice","in_second").put("cancel_at_period_end",stopped).put("livemode",false);
                s.putObject("metadata").put("qf_membership",reference);return s;
            }
            case "/invoices": {
                var page=json.createObjectNode().put("has_more",false);
                var list=page.putArray("data"); if (nextPeriod) list.addObject().put("id","in_second");
                list.addObject().put("id","in_first");return page;
            }
            case "/invoices/in_first","/invoices/in_second": return invoice(path.substring("/invoices/".length()));
            case "/payment_intents/pi_in_first","/payment_intents/pi_in_second": {
                String id=path.substring("/payment_intents/".length());
                var intent=json.createObjectNode().put("id",id).put("currency","usd")
                    .put("customer","cus_member").put("status","succeeded").put("livemode",false).put("amount_received",990);
                intent.putObject("latest_charge").put("payment_intent",id).put("status","succeeded").put("currency","usd")
                    .put("customer","cus_member").put("amount_captured",990).put("amount_refunded",0).put("disputed",false)
                    .put("livemode",false);
                return intent;
            }
            default: throw new AssertionError(path);
        }
    }
    void exercise() {
        db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at) VALUES('member','a',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        var gateway=new StripeCheckoutGateway(json,this::transport,"acct_offline12345678","whsec_local_fixture");
        var service=new StripeMemberships(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),gateway,ledger,
                new MockEnvironment().withProperty("qingfeng.stripe.memberships.basic-price-id","price_Basic")
                    .withProperty("qingfeng.stripe.memberships.standard-price-id","price_Standard")
                    .withProperty("qingfeng.stripe.memberships.premium-price-id","price_Premium"));
        ReflectionTestUtils.setField(service,"selling",true);
        var principal=new CreatorPrincipal("a");
        assertThrows(ResponseStatusException.class,()->service.create(new CreatorPrincipal("b"),"basic"));
        assertEquals(service.create(principal,"basic"),service.create(principal,"basic"));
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
}
