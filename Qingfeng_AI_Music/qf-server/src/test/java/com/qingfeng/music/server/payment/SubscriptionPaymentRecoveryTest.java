package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real period/order transactions with authenticated-provider response fixtures. */
class SubscriptionPaymentRecoveryTest {
    @ParameterizedTest @ValueSource(booleans={false,true})
    void uncollectibleInvoicePaidAfterContractClosureStillRequiresRecoveryWithoutAWebhook(boolean legacyClosed) {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),
            new org.springframework.core.io.ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql")).execute(db.getDataSource());
        var scenario=new StripeMembershipScenario(db,ledger);
        ReflectionTestUtils.setField(scenario,"start",java.time.Instant.now().getEpochSecond()-86400-300);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");
        ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();
        ReflectionTestUtils.setField(scenario,"nextPeriod",true);
        ReflectionTestUtils.setField(scenario,"invoiceStatus","open");
        ReflectionTestUtils.setField(scenario,"subscriptionState","past_due");
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i->fail("No newly paid invoice yet"));
        assertEquals("PENDING",db.queryForObject("SELECT state FROM stripe_membership_invoice WHERE invoice_id='in_second'",String.class));
        ReflectionTestUtils.setField(scenario,"invoiceStatus","uncollectible");
        ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i->fail("No newly paid invoice yet"));
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertEquals("PENDING",db.queryForObject("SELECT state FROM stripe_membership_invoice WHERE invoice_id='in_second'",String.class));
        if(legacyClosed)db.update("UPDATE stripe_membership_invoice SET state='CLOSED' WHERE invoice_id='in_second'");
        ReflectionTestUtils.setField(scenario,"invoiceStatus","paid");
        var queue=new ArrayList<String>();for(int i=0;i<3;i++)service.reconcileDue(queue::add);
        assertTrue(queue.contains("in_second"),"Uncollectible invoices can subsequently become paid; the closed contract must not suppress recovery");
        service.verifyInvoice("in_second").apply().run();service.verifyInvoice("in_second").apply().run();
        assertEquals(100,ledger.balance("a"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
    }

    @Test void closedStripeContractKeepsItsReservationUntilQueuedPaidReceiptIsBooked() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");
        ReflectionTestUtils.setField(scenario,"completed",true);
        ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        // Discover the completed checkout, then discover its closed contract and paid invoice.
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        var queue=new ArrayList<String>();service.reconcileDue(queue::add);
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(queue::add);
        assertTrue(queue.contains("in_first"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertThrows(ResponseStatusException.class,
            ()->MembershipChannelReservations.requireOtherChannelFree(db,"a",true),
            "A verified paid receipt is only queued; a second payment channel must remain blocked");
        assertEquals("processing",service.status(new CreatorPrincipal("a"),true).get("status"));
        service.verifyInvoice("in_first").apply().run();
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(queue::add);
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertEquals(100,ledger.balance("a"));
    }

    @ParameterizedTest @ValueSource(strings={"MONTH","UPGRADE"})
    void refundedWechatChargeCannotBecomeSpendableOnItsFirstCheckoutSettlement(String kind) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            String period=null;long before=0;
            if("UPGRADE".equals(kind)) {
                f.buy();period=f.ledger.membershipPeriods().active("a").orElseThrow().invoice();before=100;
            }
            String id=f.reserve(f.quote(kind,"UPGRADE".equals(kind)?"standard":"basic",null,period));
            var session=f.session(id);long paid=session.path("amount_total").asLong();
            var charge=f.json.createObjectNode().put("object","charge").put("id","ch_already_refunded").put("payment_intent",session.path("payment_intent").asString())
                .put("status","succeeded").put("paid",true).put("captured",true).put("livemode",false)
                .put("currency","cny").put("amount",paid).put("amount_captured",paid).put("amount_refunded",paid).put("refunded",true).put("disputed",false);
            charge.putObject("payment_method_details").put("type","wechat_pay");
            var intent=f.json.createObjectNode().put("id",session.path("payment_intent").asString()).put("status","succeeded")
                .put("currency","cny").put("amount_received",paid).put("livemode",false);
            intent.set("latest_charge",charge);
            when(f.gateway.retrievePaymentIntent(session.path("payment_intent").asString())).thenReturn(intent);
            doReturn(charge).when(f.gateway).retrieveCharge("ch_already_refunded");
            var payments=new StripePaymentService(f.db,f.tx,f.ledger,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session);
            assertEquals(before,f.ledger.balance("a"),"The original charge is already fully refunded before first receipt booking");
            assertEquals("PAID",f.db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
            assertTrue(f.db.queryForObject("SELECT unfunded FROM wechat_payment_quote WHERE id=?",Boolean.class,id));
            assertEquals(paid,f.db.queryForObject("SELECT refund_minor FROM wechat_payment_quote WHERE id=?",Long.class,id));
            ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session);
            assertEquals(before,f.ledger.balance("a"));
        } finally {f.closeSchemaConnection();}
    }

    @Test void aPaidInvoiceAheadOfTheCurrentPageCursorKeepsTheClosedContractReserved() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();
        ReflectionTestUtils.setField(scenario,"nextPeriod",true);ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        var page=new tools.jackson.databind.ObjectMapper().createObjectNode().put("has_more",false);
        page.putArray("data").addObject().put("id","in_first");
        doReturn(page).when(gateway).membershipInvoices(anyString(),any());ReflectionTestUtils.setField(service,"gateway",gateway);
        var queue=new ArrayList<String>();db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(queue::add);
        assertTrue(queue.contains("in_second"));assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        service.verifyInvoice("in_second").apply().run();
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(queue::add);
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
    }

    @Test void closedContractRetainsTheUnbookedPageAcrossWorkerReconstruction() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        doAnswer(i->{var page=new tools.jackson.databind.ObjectMapper().createObjectNode().put("has_more",i.getArgument(1)==null);
            var list=page.putArray("data");if(i.getArgument(1)==null)list.addObject().put("id","in_waiting");return page;})
            .when(gateway).membershipInvoices(anyString(),any());
        ReflectionTestUtils.setField(service,"gateway",gateway);
        var queue=new ArrayList<String>();db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(queue::add);
        assertNull(db.queryForObject("SELECT scan_cursor FROM stripe_membership_checkout",String.class));
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(db.getDataSource()));
        var restarted=new StripeMemberships(db,tx,gateway,ledger,(org.springframework.core.env.Environment)ReflectionTestUtils.getField(service,"env"));
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");restarted.reconcileDue(queue::add);
        assertEquals(2,queue.stream().filter("in_waiting"::equals).count());
        assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
    }

    @Test void latestInvoiceReadFailureNeverReleasesTheClosedReservation() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        doThrow(new StripeCheckoutGateway.StripeRemoteException(503)).when(gateway).membershipInvoice("in_first");
        ReflectionTestUtils.setField(service,"gateway",gateway);
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(i->{});
        assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));assertEquals(100,ledger.balance("a"));
    }

    @ParameterizedTest @ValueSource(strings={"CALLBACK","RECOVERY"})
    void backgroundWechatSettlementReadsFinancialStateBeforeTakingTheOwnerLock(String path) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            String id=f.reserve(f.quote("MONTH","basic",null,null));var session=f.session(id);
            f.db.update("UPDATE payment_order SET provider_link_id='cs_fixture',status='PENDING' WHERE id=?",id);
            var intent=f.nativePayment(session.path("payment_intent").asString(),session.path("amount_total").asLong());
            doAnswer(i->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return intent;})
                .when(f.gateway).retrievePaymentIntent(anyString());
            when(f.gateway.retrieveSession("cs_fixture")).thenReturn(session);
            var payments=new StripePaymentService(f.db,f.tx,f.ledger,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            StripePaymentService.Resolution resolution;
            if("CALLBACK".equals(path))resolution=ReflectionTestUtils.invokeMethod(payments,"reconcileSession","checkout.session.completed","cs_fixture","evt_refunded");
            else {
                var row=f.db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
                String pointer=ReflectionTestUtils.invokeMethod(payments,"orderRecoveryPayload",row,true);
                resolution=ReflectionTestUtils.invokeMethod(payments,"reconcileOrder",f.json.readTree(pointer));
            }
            f.tx.executeWithoutResult(t->{f.db.queryForList("SELECT id FROM creator WHERE id='a' FOR UPDATE");resolution.apply().run();});
            assertEquals(0,f.ledger.balance("a"));assertTrue(f.ledger.membershipPeriods().active("a").isEmpty());
        } finally {f.closeSchemaConnection();}
    }

    @ParameterizedTest @ValueSource(strings={"currency","intent","amount","mode","method","refund"})
    void mismatchedNativeWechatEvidenceCannotGrantCredits(String mutation) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            String id=f.reserve(f.quote("MONTH","basic",null,null));var session=f.session(id);
            var nativeIntent=f.nativePayment(session.path("payment_intent").asString(),0);
            var charge=(tools.jackson.databind.node.ObjectNode)nativeIntent.path("latest_charge");
            switch(mutation) {
                case "currency"->charge.put("currency","usd");case "intent"->charge.put("payment_intent","pi_other");
                case "amount"->charge.put("amount_captured",1);case "mode"->charge.put("livemode",true);
                case "method"->((tools.jackson.databind.node.ObjectNode)charge.path("payment_method_details")).put("type","card");
                case "refund"->charge.put("amount_refunded",session.path("amount_total").asLong()+1);
            }
            when(f.gateway.retrievePaymentIntent(session.path("payment_intent").asString())).thenReturn(nativeIntent);
            assertThrows(ResponseStatusException.class,()->f.purchases.prepareReceipt(f.db.queryForMap("SELECT * FROM payment_order WHERE id=?",id),session));
            assertEquals(0,f.ledger.balance("a"));assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        } finally {f.closeSchemaConnection();}
    }

    @Test void aStaleUnrefundedReadCannotClearAnAlreadyKnownFullRefundAtFirstBooking() throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            String id=f.reserve(f.quote("MONTH","basic",null,null));var session=f.session(id);
            f.db.update("UPDATE wechat_payment_quote SET refund_minor=cny_minor,unfunded=TRUE,review_required=TRUE WHERE id=?",id);
            var payments=new StripePaymentService(f.db,f.tx,f.ledger,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session);
            assertEquals(0,f.ledger.balance("a"));assertTrue(f.ledger.membershipPeriods().active("a").isEmpty());
            assertTrue(f.db.queryForObject("SELECT unfunded FROM wechat_payment_quote WHERE id=?",Boolean.class,id));
            assertEquals("PAID",f.db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
        } finally {f.closeSchemaConnection();}
    }
}
