package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real ledger regressions with isolated schemas and authenticated-provider response fixtures. */
class SubscriptionPaymentFollowupTest {
    @Test void anActiveContractMustContinueItsPaidHistoryPastAnInvoiceAwaitingManualReview() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        installInvoiceHistory(db);
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");
        ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();
        var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        var latest=(tools.jackson.databind.node.ObjectNode)gateway.subscription("sub_member").deepCopy();
        latest.put("latest_invoice","in_manual_review");
        doReturn(latest).when(gateway).subscription("sub_member");
        var manual=(tools.jackson.databind.node.ObjectNode)gateway.membershipInvoice("in_first").deepCopy();
        manual.put("id","in_manual_review").put("billing_reason","manual");
        doReturn(manual).when(gateway).membershipInvoice("in_manual_review");
        doAnswer(i->{
            String cursor=i.getArgument(1);
            var page=new ObjectMapper().createObjectNode().put("has_more",cursor==null);
            page.putArray("data").addObject().put("id",cursor==null?"in_manual_review":"in_second");
            return page;
        }).when(gateway).membershipInvoices(anyString(),any());
        ReflectionTestUtils.setField(service,"gateway",gateway);
        assertThrows(IllegalStateException.class,()->service.verifyInvoice("in_manual_review"));
        var queued=new ArrayList<String>();
        // in_manual_review deliberately remains unbooked, as with a MANUAL inbox outcome.
        // A separate invoice must still be discovered without releasing the owner's reservation.
        for(int n=0;n<3;n++) {
            db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
            service.reconcileDue(queued::add);
        }
        assertTrue(queued.contains("in_manual_review"));
        assertEquals("active",db.queryForObject("SELECT status FROM stripe_membership_checkout",String.class));
        assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertTrue(queued.contains("in_second"),"Paid-history recovery must progress past a single manual-review invoice; actual queue="+queued);
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void aRenewalFirstObservedAsVoidMustStillAppearInClosedBillingHistory(boolean zeroValue) {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        installInvoiceHistory(db);
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        var owner=new CreatorPrincipal("a");service.create(owner,"basic");
        ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();
        ReflectionTestUtils.setField(scenario,"nextPeriod",true);
        ReflectionTestUtils.setField(scenario,"invoiceStatus","void");
        if(zeroValue) {
            var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
            var original=(tools.jackson.databind.node.ObjectNode)gateway.membershipInvoice("in_second").deepCopy();
            original.put("total",0).put("amount_due",0).put("amount_remaining",0).put("amount_paid",0);
            doReturn(original).when(gateway).membershipInvoice("in_second");ReflectionTestUtils.setField(service,"gateway",gateway);
        }
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(invoice->fail("There is no new paid invoice"));
        assertEquals(100,ledger.balance("a"));
        var closed=new MembershipBillsController(db).list(owner,0,false,"closed");
        assertTrue(closed.items().stream().anyMatch(b->b.id().endsWith(":in_second")&&"CLOSED".equals(b.state())),
            "An authenticated void renewal must be recorded even when its prior open state was missed; actual closed bills="+closed.items());
        assertEquals(zeroValue?0:990,closed.items().get(0).amountMinor());
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(invoice->fail("No paid renewal"));
        assertEquals(1,new MembershipBillsController(db).list(owner,0,false,"closed").items().size());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
    }

    private static void installInvoiceHistory(JdbcTemplate db) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),
            new ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql"),
            new ClassPathResource("db/migration/V85__stripe_membership_receipt_checks.sql")).execute(db.getDataSource());
    }

    @ParameterizedTest @ValueSource(longs={0,4680,9360})
    void wechatTopupBooksOnlyTheUnrefundedPortionOnFirstSettlement(long returned) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            installTopupFinance(f);
            f.buy();
            assertEquals(100,f.ledger.balance("a"));
            String period=f.ledger.membershipPeriods().active("a").orElseThrow().invoice();
            String id=f.reserve(f.quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period));
            var session=f.session(id);
            String intent=session.path("payment_intent").asString();
            var nativeIntent=f.nativePayment(intent,returned);
            doAnswer(i->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return nativeIntent;})
                .when(f.gateway).retrievePaymentIntent(intent);
            doReturn(nativeIntent.path("latest_charge")).when(f.gateway).retrieveCharge(nativeIntent.path("latest_charge").path("id").asString());
            doAnswer(i->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                return refundPage(f,intent,nativeIntent.path("latest_charge").path("id").asString(),returned);})
                .when(f.gateway).refundsForCharge(nativeIntent.path("latest_charge").path("id").asString());
            var payments=new StripePaymentService(f.db,f.tx,f.ledger,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session);
            assertEquals("PAID",f.db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
            long expected=200-(100*returned+9359)/9360;
            assertEquals(expected,f.ledger.balance("a"),"Only the unrefunded CNY principal may fund add-on credits");
            ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session);
            assertEquals(expected,f.ledger.balance("a"));
            assertEquals(returned==0?0:1,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_refund WHERE order_id=?",Integer.class,id));
            if(returned>0) {
                f.ledger.paymentRefund("STRIPE",f.gateway.merchantId(),"sandbox","re_before_booking","a",id,intent,returned,"CNY");
                assertEquals(expected,f.ledger.balance("a"),"The later native refund callback must deduplicate the first-booking fact");
            }
        } finally {f.closeSchemaConnection();}
    }

    private static void installTopupFinance(WeChatPurchasesTest f) throws Exception {
        f.db.execute("CREATE TABLE p0_credit_payment_binding(order_id VARCHAR(36) PRIMARY KEY,provider VARCHAR(24),merchant VARCHAR(80),environment VARCHAR(16),owner_id VARCHAR(36),capture_id VARCHAR(128))");
        f.db.execute("CREATE TABLE payment_risk_case(id VARCHAR(36),order_id VARCHAR(36),owner_id VARCHAR(36),provider VARCHAR(24),status VARCHAR(24))");
        try(var ddl=f.schemaConnection.createStatement()) {
            String schema=new ClassPathResource("db/migration/V45__credit_entitlement_integration.sql").getContentAsString(StandardCharsets.UTF_8);
            for(String table:List.of("refund","dispute","return","financial_audit","refund_terminal","refund_return","native_identity")) {
                int start=schema.indexOf("CREATE TABLE p0_credit_"+table+" (");
                ddl.execute(schema.substring(start,schema.indexOf(") ENGINE=InnoDB;",start)+1).replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin",""));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings={"currency","intent","charge","amount","duplicate","pagination","failed","unknown"})
    void incompleteOrMismatchedNativeRefundProofCannotGrantATopup(String mutation) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            installTopupFinance(f);f.buy();
            String period=f.ledger.membershipPeriods().active("a").orElseThrow().invoice();
            String id=f.reserve(f.quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period));var session=f.session(id);
            String intent=session.path("payment_intent").asString();long paid=session.path("amount_total").asLong();
            var nativeIntent=f.nativePayment(intent,paid);String charge=nativeIntent.path("latest_charge").path("id").asString();
            var page=refundPage(f,intent,charge,paid);
            var refund=(tools.jackson.databind.node.ObjectNode)page.path("data").get(0);
            switch(mutation) {
                case "currency"->refund.put("currency","usd");case "intent"->refund.put("payment_intent","pi_other");
                case "charge"->refund.put("charge","ch_other");case "amount"->refund.put("amount",paid-1);
                case "duplicate"->((tools.jackson.databind.node.ArrayNode)page.path("data")).add(refund.deepCopy());
                case "pagination"->page.put("has_more",true);case "failed"->refund.put("status","failed");
                case "unknown"->refund.put("status","mystery");
            }
            doReturn(nativeIntent).when(f.gateway).retrievePaymentIntent(intent);doReturn(page).when(f.gateway).refundsForCharge(charge);
            var payments=new StripePaymentService(f.db,f.tx,f.ledger,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session));
            assertEquals(100,f.ledger.balance("a"));
            assertNotEquals("PAID",f.db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
            assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE reference=?",Integer.class,"payment:"+id));
        } finally {f.closeSchemaConnection();}
    }

    @Test void refundLedgerFailureRollsBackTheGrantPaymentBindingAndPaidStatus() throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            installTopupFinance(f);f.buy();
            String period=f.ledger.membershipPeriods().active("a").orElseThrow().invoice();
            String id=f.reserve(f.quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period));var session=f.session(id);
            String intent=session.path("payment_intent").asString();long paid=session.path("amount_total").asLong();
            var nativeIntent=f.nativePayment(intent,paid);String charge=nativeIntent.path("latest_charge").path("id").asString();
            doReturn(nativeIntent).when(f.gateway).retrievePaymentIntent(intent);doReturn(refundPage(f,intent,charge,paid)).when(f.gateway).refundsForCharge(charge);
            var failing=spy(f.ledger);
            doThrow(new IllegalStateException("isolated refund writer failure")).when(failing).paymentRefund(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyLong(),anyString());
            ReflectionTestUtils.setField(f.purchases,"ledger",failing);
            var payments=new StripePaymentService(f.db,f.tx,failing,new PaymentCatalog(f.env),f.gateway,f.json,new PaymentInbox(f.db,f.tx),f.env);
            ReflectionTestUtils.setField(payments,"wechat",f.purchases);
            assertThrows(IllegalStateException.class,()->ReflectionTestUtils.invokeMethod(payments,"settle",id,"cs_fixture",(JsonNode)session));
            assertEquals(100,f.ledger.balance("a"));
            assertNotEquals("PAID",f.db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
            assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_payment_binding WHERE order_id=?",Integer.class,id));
            assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM membership_pack_payment WHERE order_id=?",Integer.class,id));
        } finally {f.closeSchemaConnection();}
    }

    @Test void closedContractTracksEarlierPaidPagesAcrossRestartUntilAllReceiptsAreBooked() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");installInvoiceHistory(db);
        assertReceiptProgressAcrossRestart(db,ledger);
    }

    static void assertReceiptProgressAcrossRestart(JdbcTemplate db,JdbcFencedCreditsLedger ledger) {
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");
        var gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        doAnswer(i->{var page=new ObjectMapper().createObjectNode().put("has_more",i.getArgument(1)==null);
            page.putArray("data").addObject().put("id",i.getArgument(1)==null?"in_second":"in_first");return page;})
            .when(gateway).membershipInvoices(anyString(),any());
        ReflectionTestUtils.setField(service,"gateway",gateway);
        var queue=new ArrayList<String>();db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(queue::add);
        assertEquals("in_second",db.queryForObject("SELECT scan_cursor FROM stripe_membership_checkout",String.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_receipt_check",Integer.class));
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(db.getDataSource()));
        var restarted=new StripeMemberships(db,tx,gateway,ledger,(org.springframework.core.env.Environment)ReflectionTestUtils.getField(service,"env"));
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");restarted.reconcileDue(queue::add);
        assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->MembershipChannelReservations.requireOtherChannelFree(db,"a",true));
        restarted.verifyInvoice("in_second").apply().run();
        for(int n=0;n<2;n++) {db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");restarted.reconcileDue(queue::add);}
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_receipt_check",Integer.class));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(100,ledger.balance("a"));
    }

    @Test void durableReceiptPointersSurviveAFailedInboxEnqueue() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");installInvoiceHistory(db);
        var scenario=new StripeMembershipScenario(db,ledger);
        StripeMemberships service=ReflectionTestUtils.invokeMethod(scenario,"service");
        service.create(new CreatorPrincipal("a"),"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();ReflectionTestUtils.setField(scenario,"nextPeriod",true);
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(i->{throw new IllegalStateException("isolated inbox failure");});
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_receipt_check WHERE invoice_id='in_second'",Integer.class));
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(db.getDataSource()));
        var restarted=new StripeMemberships(db,tx,(StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"),ledger,(org.springframework.core.env.Environment)ReflectionTestUtils.getField(service,"env"));
        // No checkout is due; the durable outstanding table alone must recover the enqueue.
        db.update("UPDATE stripe_membership_checkout SET next_check=TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP)");
        db.update("DELETE FROM stripe_membership_invoice WHERE invoice_id='in_second'");
        var queue=new ArrayList<String>();restarted.reconcileDue(queue::add);
        assertTrue(queue.contains("in_second"));assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
    }

    private static tools.jackson.databind.node.ObjectNode refundPage(WeChatPurchasesTest f,String intent,String charge,long amount) {
        var page=f.json.createObjectNode().put("has_more",false);
        if(amount>0)page.putArray("data").addObject().put("object","refund").put("id","re_before_booking")
            .put("charge",charge).put("payment_intent",intent).put("currency","cny").put("amount",amount).put("status","succeeded");
        else page.putArray("data");
        return page;
    }

    @ParameterizedTest @ValueSource(longs={4680,9360})
    void nativeQrTopupAlsoBooksTheRefundBeforeCreditsBecomeSpendable(long returned) throws Exception {
        var f=new WeChatPurchasesTest();f.setup();
        try {
            installTopupFinance(f);f.buy();
            String period=f.ledger.membershipPeriods().active("a").orElseThrow().invoice();
            var quote=f.quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period);String id=(String)quote.get("quoteId");
            var service=f.qrService();
            doAnswer(c->{var open=f.qrIntent(id,"requires_action");doReturn(open).when(f.gateway).retrievePaymentIntent(open.path("id").asString());return open;})
                .when(f.gateway).createRechargeWeChatQr(eq(id),anyMap());
            assertTrue(service.createWeChat(f.a,id).containsKey("wechatQrData"));assertEquals(100,f.ledger.balance("a"));
            var paid=f.qrIntent(id,"succeeded");String intent=paid.path("id").asString();
            paid.set("latest_charge",f.nativePayment(intent,returned).path("latest_charge"));
            doAnswer(c->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return paid;})
                .when(f.gateway).retrievePaymentIntent(intent);
            doAnswer(c->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                return refundPage(f,intent,paid.path("latest_charge").path("id").asString(),returned);})
                .when(f.gateway).refundsForCharge(paid.path("latest_charge").path("id").asString());
            var row=f.db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            StripePaymentService.Resolution resolution=ReflectionTestUtils.invokeMethod(service,"nativeQrResolution",row,paid);
            f.tx.executeWithoutResult(t->resolution.apply().run());
            long expected=200-(100*returned+9359)/9360;
            assertEquals(expected,f.ledger.balance("a"));
            f.tx.executeWithoutResult(t->resolution.apply().run());
            assertEquals(expected,f.ledger.balance("a"));
            assertEquals("PAID",service.order(f.a,id).get("status"));
            assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_refund WHERE order_id=?",Integer.class,id));
        } finally {f.closeSchemaConnection();}
    }
}
