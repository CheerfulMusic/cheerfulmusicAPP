package com.qingfeng.music.server.payment;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DistributionFinancialEventsTest {
    private final ObjectMapper json=new ObjectMapper();
    private JdbcTemplate db;
    private DistributionService releases;
    private DistributionPayments payments;
    private StripeCheckoutGateway stripe;
    private PayPalPaymentService paypal;
    private PayPalCheckoutGateway paypalApi;
    private DistributionFinancialEvents funds;
    private final String account="acct_offline12345678";

    @BeforeEach void isolatedRealOrderAndJournal() {
        var fixture=new DistributionPaymentFinanceTest();
        fixture.isolatedOrderWithTwoEquallyPricedPlatforms();
        db=fixture.db;releases=fixture.releases;
        var source=db.getDataSource();
        new ResourceDatabasePopulator(new ClassPathResource("db/distribution/V8__wechat_qr_checkout.sql"),
            new ClassPathResource("db/distribution/V9__payment_financial_events.sql")).execute(source);
        db.execute("CREATE TABLE creator(id VARCHAR(64) PRIMARY KEY)");db.update("INSERT INTO creator VALUES('owner')");
        db.execute("CREATE TABLE payment_order(id VARCHAR(64),provider VARCHAR(32),provider_capture_id VARCHAR(128))");
        db.update("UPDATE distribution_payment SET merchant=? WHERE order_id='release'",account);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        stripe=mock(StripeCheckoutGateway.class);paypal=mock(PayPalPaymentService.class);paypalApi=mock(PayPalCheckoutGateway.class);
        when(stripe.provider()).thenReturn("STRIPE_SANDBOX");when(stripe.merchantId()).thenReturn(account);
        when(stripe.environment()).thenReturn("sandbox");when(stripe.isLive()).thenReturn(false);
        when(paypal.gateway()).thenReturn(paypalApi);when(paypal.provider()).thenReturn("PAYPAL_SANDBOX");
        when(paypal.discoveryMerchant()).thenReturn("FIXTUREMERCHANT");when(paypal.discoveryEnvironment()).thenReturn("sandbox");
        payments=new DistributionPayments(db,tx,releases,stripe,mock(ObjectProvider.class));
        funds=new DistributionFinancialEvents(db,tx,payments,stripe,paypal,true);
    }

    @Test void disabledRolloutKeepsOldPayloadAndWaitsWithoutAcknowledgingTheReleaseEvent() {
        var disabled=new DistributionFinancialEvents(db,new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())),
            payments,stripe,paypal,false);
        String before=db.queryForObject("SELECT payload FROM distribution_order WHERE id='release'",String.class);
        var result=disabled.stripeDispute(dispute("dp_review","under_review",5000,List.of()),"pi_release");
        assertNotNull(result);assertTrue(result.pending());result.apply().run();
        assertEquals(before,db.queryForObject("SELECT payload FROM distribution_order WHERE id='release'",String.class));
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_payment_financial_event"));
    }

    @Test void anOwnedOpenDisputeBlocksNewActionsWhilePreservingExistingDeliveredRecords() {
        var payload=(tools.jackson.databind.node.ObjectNode)json.readTree(db.queryForObject("SELECT payload FROM distribution_order WHERE id='release'",String.class));
        ((tools.jackson.databind.node.ObjectNode)payload.path("platforms").get(0)).put("progress","LIVE").put("url","https://example.test/already-live");
        db.update("UPDATE distribution_order SET payload=? WHERE id='release'",json.writeValueAsString(payload));
        var result=funds.stripeDispute(dispute("dp_review","under_review",5000,List.of()),"pi_release");
        result.apply().run();result.apply().run();
        var order=releases.get("owner","release");
        assertEquals(DistributionOrder.Payment.PAYMENT_REVIEW,order.payment());assertFalse(order.hasFundsForDelivery());
        assertEquals(DistributionOrder.Progress.LIVE,order.platforms().get(0).progress());
        assertEquals("https://example.test/already-live",order.platforms().get(0).url());
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_refund"));
        assertEquals(1,count("SELECT COUNT(*) FROM distribution_payment_financial_event"));
        assertThrows(DomainException.class,()->releases.save("owner","release",order.revision(),null));
        assertThrows(DomainException.class,()->releases.previewReview("staff","release",order.revision(),DistributionOrder.Review.APPROVED,"",null));
        assertThrows(DomainException.class,()->releases.previewPlatform("staff","release",order.revision(),"apple",
            DistributionOrder.Progress.DELIVERED,"","","recipient@example.test","",null,"",null));
        assertEquals("PAID",db.queryForObject("SELECT status FROM distribution_payment",String.class));
    }

    @Test void disputedAmountAloneDoesNotBecomeARefundOrAProvenPrincipalLoss() {
        var result=funds.stripeDispute(dispute("dp_unknown","lost",10000,List.of()),"pi_release");
        assertTrue(result.pending());result.apply().run();
        assertEquals(DistributionOrder.Payment.PAYMENT_REVIEW,releases.get("owner","release").payment());
        assertEquals(0,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_refund"));
        assertEquals(1,payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_REVIEW,0).size());
        assertEquals("PAYMENT_REVIEW",payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_REVIEW,0).get(0).fundsStatus());
        assertTrue(payments.search("release","","PAYMENT_REVIEW",null,0).isEmpty());
    }

    @Test void exactStripePrincipalLossAndAvailableReturnAreRecordedSeparatelyFromRefunds() throws Exception {
        JsonNode debit=movement("txn_debit","adjustment","dp_loss",-10000,"available");
        JsonNode charge=json.valueToTree(Map.ofEntries(Map.entry("id","ch_release"),Map.entry("object","charge"),
            Map.entry("livemode",false),Map.entry("payment_intent","pi_release"),Map.entry("status","succeeded"),
            Map.entry("paid",true),Map.entry("captured",true),Map.entry("amount",10000),Map.entry("amount_captured",10000),
            Map.entry("currency","usd"),Map.entry("amount_refunded",0),Map.entry("refunded",false),Map.entry("balance_transaction","txn_original")));
        when(stripe.retrieveCharge("ch_release")).thenReturn(charge);
        when(stripe.retrieveBalanceTransaction("txn_original")).thenReturn(movement("txn_original","charge","ch_release",10000,"available"));
        when(stripe.refundsForCharge("ch_release")).thenReturn(list(List.of()));
        JsonNode lost=dispute("dp_loss","lost",10000,List.of(debit));
        when(stripe.disputesForCharge("ch_release")).thenReturn(list(List.of(lost)));
        payments.finance().request("release","apple","request before funds loss","applicant");
        String pendingRequest=payments.finance().detail("release","staff",true,true,false).requests().get(0).id();
        funds.stripeDispute(lost,"pi_release").apply().run();
        assertEquals(1,payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_LOST,0).size());
        assertEquals("FUNDS_LOST",payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_LOST,0).get(0).fundsStatus());
        assertFalse(payments.finance().detail("release","staff",true,true,false).channels().stream().anyMatch(DistributionPaymentFinance.Channel::canRequest));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->payments.finance().request("release","spotify","new refund after loss","applicant"));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->payments.finance().review("release",pendingRequest,true,"ordinary approval",
            new DistributionPaymentFinance.ReviewAccess("finance",true,false)));
        assertEquals(DistributionOrder.Payment.FUNDS_LOST,releases.get("owner","release").payment());
        assertEquals(10000,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        Thread.sleep(2);
        JsonNode pendingReturn=dispute("dp_loss","won",10000,List.of(debit,movement("txn_return","adjustment","dp_loss",10000,"pending")));
        when(stripe.disputesForCharge("ch_release")).thenReturn(list(List.of(pendingReturn)));
        var waiting=funds.stripeDispute(pendingReturn,"pi_release");assertTrue(waiting.pending());waiting.apply().run();
        assertFalse(releases.get("owner","release").hasFundsForDelivery());
        Thread.sleep(2);
        JsonNode returned=dispute("dp_loss","won",10000,List.of(debit,movement("txn_return","adjustment","dp_loss",10000,"available")));
        when(stripe.disputesForCharge("ch_release")).thenReturn(list(List.of(returned)));
        funds.stripeDispute(returned,"pi_release").apply().run();
        assertEquals(0,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        assertTrue(releases.get("owner","release").hasFundsForDelivery());
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_refund"));
        assertEquals("txn_return",db.queryForObject("SELECT return_id FROM distribution_payment_financial_event",String.class));
        payments.finance().review("release",pendingRequest,true,"funds restored",new DistributionPaymentFinance.ReviewAccess("finance",true,false));
    }

    @Test void winningOneDisputeCannotReleaseAnotherOpenDisputeOrAnUnallocatedCashRefund() throws Exception {
        funds.stripeDispute(dispute("dp_first","under_review",5000,List.of()),"pi_release").apply().run();
        funds.stripeDispute(dispute("dp_second","under_review",5000,List.of()),"pi_release").apply().run();
        Thread.sleep(2);
        funds.stripeDispute(dispute("dp_first","won",5000,List.of()),"pi_release").apply().run();
        assertFalse(releases.get("owner","release").hasFundsForDelivery());
        db.update("INSERT INTO distribution_refund VALUES('STRIPE_SANDBOX',?,'sandbox','re_cash','release',5000,'SUCCEEDED',CURRENT_TIMESTAMP(6))",account);
        Thread.sleep(2);
        funds.stripeDispute(dispute("dp_second","won",5000,List.of()),"pi_release").apply().run();
        var order=releases.get("owner","release");
        assertEquals(DistributionOrder.Payment.PARTIALLY_REFUNDED,order.payment());assertFalse(order.hasFundsForDelivery());
    }

    @Test void paypalRefundBeforePaidCallbackRecoversOnlyTheVerifiedOriginalReceiptAndReplaysOnce() {
        String attempt="1234567890abcdef1234567890abcdef";
        preparePayPal(attempt,"REFUNDED",false);
        JsonNode refund=json.valueToTree(Map.of("id","REFUND0001","status","COMPLETED","amount",Map.of("value","50.00","currency_code","USD"),
            "supplementary_data",Map.of("related_ids",Map.of("capture_id","CAPTURE0001"))));
        when(paypalApi.retrieveRefund("REFUND0001")).thenReturn(refund);
        var result=funds.paypal("PAYMENT.CAPTURE.REFUNDED","REFUND0001");
        assertFalse(result.pending());result.apply().run();result.apply().run();
        assertEquals(5000,count("SELECT SUM(amount_minor) FROM distribution_refund WHERE status='SUCCEEDED'"));
        assertEquals(1,count("SELECT COUNT(*) FROM distribution_refund"));
        assertEquals("CAPTURE0001",db.queryForObject("SELECT intent_id FROM distribution_payment",String.class));
        assertEquals(DistributionOrder.Payment.PARTIALLY_REFUNDED,releases.get("owner","release").payment());
        assertEquals(0,count("SELECT COUNT(*) FROM payment_order"));
    }

    @Test void paypalReversalWithNoIndependentPrincipalProofWaitsAndHoldsTheOwnedOrder() {
        preparePayPal("1234567890abcdef1234567890abcdef","REVERSED",true);
        var result=funds.paypal("PAYMENT.CAPTURE.REVERSED","CAPTURE0001");
        assertTrue(result.pending());result.apply().run();
        assertEquals(DistributionOrder.Payment.PAYMENT_REVIEW,releases.get("owner","release").payment());
        assertEquals(0,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_refund"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void paypalFinalNativeLossAndItsExactReturnPreserveTheCashRefundLedger(boolean partial) {
        String attempt="1234567890abcdef1234567890abcdef";
        preparePayPal(attempt,"COMPLETED",true);
        var facts=new PayPalFundsProofTest().new Facts().withdrawal();
        String movementAmount = partial ? "3.30" : "9.90";
        long expectedLoss = partial ? 330 : 10000;
        if (partial) {
            facts.nativeRow(1).set("transaction_amount", json.valueToTree(PayPalFundsProofTest.money("-3.30")));
            facts.dispute.set("fund_movements", json.valueToTree(List.of(PayPalFundsProofTest.movement("DEBIT", movementAmount))));
        }
        java.util.function.Function<JsonNode,JsonNode> scoped=value -> json.readTree(value.toString().replace("CAPTURE1","CAPTURE0001")
            .replace("REMOTE1","REMOTE0001").replace("MERCHANT123","FIXTUREMERCHANT")
            .replace("local-order","dp"+attempt).replace("9.90","100.00"));
        when(paypalApi.retrieveCapture("CAPTURE0001")).thenAnswer(call -> scoped.apply(facts.capture));
        when(paypalApi.retrieveDispute("PP-D-1")).thenAnswer(call -> scoped.apply(facts.dispute));
        when(paypalApi.disputesForCapture("CAPTURE0001")).thenAnswer(call -> scoped.apply(facts.list));
        when(paypalApi.financialReport(any(),any())).thenAnswer(call -> scoped.apply(facts.report));
        var loss=funds.paypal("CUSTOMER.DISPUTE.RESOLVED","PP-D-1");
        assertFalse(loss.pending());loss.apply().run();
        assertEquals(DistributionOrder.Payment.FUNDS_LOST,releases.get("owner","release").payment());
        assertEquals(expectedLoss,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        facts.won();
        facts.dispute.put("update_time","2026-11-12T01:00:01Z");
        ((tools.jackson.databind.node.ObjectNode)facts.list.path("items").get(0)).put("update_time","2026-11-12T01:00:01Z");
        facts.dispute.set("fund_movements",json.valueToTree(List.of(PayPalFundsProofTest.movement("DEBIT",movementAmount),PayPalFundsProofTest.movement("CREDIT",movementAmount))));
        facts.add(PayPalFundsProofTest.row("RETURN1","T1202",movementAmount,"S","WITHDRAWAL1"));
        var returned=funds.paypal("CUSTOMER.DISPUTE.RESOLVED","PP-D-1");
        assertFalse(returned.pending());returned.apply().run();
        var repeated=funds.paypal("CUSTOMER.DISPUTE.RESOLVED","PP-D-1");
        assertFalse(repeated.pending());repeated.apply().run();
        assertEquals(0,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        assertTrue(releases.get("owner","release").hasFundsForDelivery());
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_refund"));
        assertEquals("RETURN1",db.queryForObject("SELECT return_id FROM distribution_payment_financial_event",String.class));
    }

    @Test void partialUnallocatedLossBlocksNewRefundsButExistingCashReceiptsCanStillBeAllocated() {
        var finance=payments.finance();
        finance.request("release","spotify","before partial loss","applicant");
        String ordinary=finance.detail("release","finance",true,true,false).requests().get(0).id();
        var payment=payments.financeOrder("release");
        var journal=new DistributionFundsJournal(db);
        journal.record(payment,new DistributionFundsJournal.Fact("DISPUTE","dp_partial","pi_release","USD",5000,
            1,"LOST",5000,"txn_partial",null,"verified-original-principal"));
        finance.refresh(payment);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->finance.request("release","apple","new cash refund","applicant"));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->finance.review("release",ordinary,true,"new refund approval",
            new DistributionPaymentFinance.ReviewAccess("finance",true,false)));
        payments.applyVerifiedRefund(payment,"re_existing",5000,"SUCCEEDED",false);
        when(stripe.retrieveRefund("re_existing")).thenReturn(json.valueToTree(Map.of("id","re_existing","payment_intent","pi_release",
            "amount",5000,"currency","usd","status","succeeded")));
        org.springframework.test.util.ReflectionTestUtils.setField(payments,"stripeEnabled",true);
        finance.request("release","apple","claim actual cash receipt","applicant",true);
        String claim=finance.detail("release","finance",true,true,false).requests().stream().filter(request -> request.status().equals("CLAIM_REQUESTED")).findFirst().orElseThrow().id();
        finance.review("release",claim,true,"original receipt matched",new DistributionPaymentFinance.ReviewAccess("finance",true,false),"re_existing");
        assertEquals(5000,finance.detail("release","finance",true,true,false).refundedMinor());
        assertEquals(0,finance.detail("release","finance",true,true,false).unallocatedMinor());
        assertEquals(5000,count("SELECT SUM(loss_minor) FROM distribution_payment_financial_event"));
        assertFalse(releases.get("owner","release").hasFundsForDelivery());
    }

    @Test void supersededPayPalAttemptCannotBindItsCaptureToTheNewPaymentChoice() {
        String attempt="1234567890abcdef1234567890abcdef";
        preparePayPal(attempt,"COMPLETED",false);
        String newer="2234567890abcdef1234567890abcdef";
        db.update("""
            INSERT INTO distribution_payment_attempt(id,order_id,method,provider,merchant,environment,currency,amount_minor,platform_amounts,status,remote_id,created_at)
            VALUES(?,'release','PAYPAL','PAYPAL_SANDBOX','FIXTUREMERCHANT','sandbox','USD',10000,?,'OPEN','REMOTE0002',CURRENT_TIMESTAMP(6))
            """,newer,"{\"spotify\":5000,\"apple\":5000}");
        db.update("UPDATE distribution_payment SET active_attempt_id=? WHERE order_id='release'",newer);
        when(paypalApi.retrieveRefund("REFUND0001")).thenReturn(json.valueToTree(Map.of("id","REFUND0001","status","COMPLETED",
            "amount",Map.of("value","50.00","currency_code","USD"),"supplementary_data",Map.of("related_ids",Map.of("capture_id","CAPTURE0001")))));
        var result=funds.paypal("PAYMENT.CAPTURE.REFUNDED","REFUND0001");
        assertTrue(result.pending());result.apply().run();
        assertNull(db.queryForObject("SELECT intent_id FROM distribution_payment",String.class));
        assertEquals("OPEN",db.queryForObject("SELECT status FROM distribution_payment_attempt WHERE id=?",String.class,newer));
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_payment_financial_event"));
    }

    @Test void fundsFiltersAndOrdinaryRefundRequestsRemainCompatibleBeforeTheNewTableExists() {
        db.execute("DROP TABLE distribution_payment_financial_event");
        assertTrue(payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_REVIEW,0).isEmpty());
        assertTrue(payments.search("release","","",DistributionPayments.PaymentIssue.FUNDS_LOST,0).isEmpty());
        assertEquals("PAID",payments.search("release","","",null,0).get(0).fundsStatus());
        payments.finance().request("release","spotify","ordinary legacy refund","applicant");
        assertEquals(1,payments.finance().detail("release","finance",true,true,false).requests().size());
    }

    @Test void foreignPaymentScopeAndCurrencyCannotChangeTheRelease() {
        var wrong=(tools.jackson.databind.node.ObjectNode)dispute("dp_foreign","under_review",5000,List.of());wrong.put("currency","cny");
        assertThrows(IllegalStateException.class,()->funds.stripeDispute(wrong,"pi_release"));
        when(stripe.merchantId()).thenReturn("acct_othermerchant");
        when(stripe.retrievePaymentIntent("pi_release")).thenReturn(json.valueToTree(Map.of("id","pi_release","metadata",Map.of("order_id","dist_release"))));
        assertThrows(IllegalStateException.class,()->funds.stripeDispute(dispute("dp_foreign","under_review",5000,List.of()),"pi_release"));
        assertEquals(DistributionOrder.Payment.PAID,releases.get("owner","release").payment());
        assertEquals(0,count("SELECT COUNT(*) FROM distribution_payment_financial_event"));
    }

    private void preparePayPal(String attempt,String state,boolean alreadyPaid) {
        db.update("UPDATE distribution_payment SET provider='PAYPAL_SANDBOX',merchant='FIXTUREMERCHANT',session_id=?,intent_id=?,active_attempt_id=?,status=?",
            alreadyPaid?"REMOTE0001":null,alreadyPaid?"CAPTURE0001":null,attempt,alreadyPaid?"PAID":"PENDING");
        db.update("""
            INSERT INTO distribution_payment_attempt(id,order_id,method,provider,merchant,environment,currency,amount_minor,platform_amounts,status,remote_id,created_at)
            VALUES(?,'release','PAYPAL','PAYPAL_SANDBOX','FIXTUREMERCHANT','sandbox','USD',10000,?,'OPEN','REMOTE0001',CURRENT_TIMESTAMP(6))
            """,attempt,"{\"spotify\":5000,\"apple\":5000}");
        String time=Instant.now().minusSeconds(5*3600).toString();
        var capture=json.valueToTree(Map.ofEntries(Map.entry("id","CAPTURE0001"),Map.entry("status",state),Map.entry("final_capture",true),
            Map.entry("payee",Map.of("merchant_id","FIXTUREMERCHANT")),Map.entry("amount",Map.of("value","100.00","currency_code","USD")),
            Map.entry("supplementary_data",Map.of("related_ids",Map.of("order_id","REMOTE0001"))),Map.entry("create_time",time),Map.entry("update_time",time)));
        when(paypalApi.retrieveCapture("CAPTURE0001")).thenReturn(capture);
        when(paypalApi.retrieve("REMOTE0001")).thenReturn(new PayPalCheckoutGateway.Snapshot("REMOTE0001","dp"+attempt,"COMPLETED",
            "FIXTUREMERCHANT","CAPTURE0001",state,new BigDecimal("100.00"),"USD"));
    }
    private JsonNode dispute(String id,String state,long amount,List<JsonNode> balances) {
        return json.valueToTree(Map.of("id",id,"object","dispute","payment_intent","pi_release","charge","ch_release",
            "livemode",false,"currency","usd","amount",amount,"status",state,"balance_transactions",balances));
    }
    private JsonNode movement(String id,String type,String source,long amount,String state) {
        var fields=new LinkedHashMap<String,Object>();fields.put("id",id);fields.put("object","balance_transaction");
        fields.put("type",type);fields.put("source",source);fields.put("currency","usd");fields.put("amount",amount);
        fields.put("fee",0);fields.put("net",amount);fields.put("status",state);fields.put("exchange_rate",null);
        return json.valueToTree(fields);
    }
    private JsonNode list(List<JsonNode> values) {return json.valueToTree(Map.of("object","list","has_more",false,"data",values));}
    private long count(String sql) {return db.queryForObject(sql,Long.class);}
}
