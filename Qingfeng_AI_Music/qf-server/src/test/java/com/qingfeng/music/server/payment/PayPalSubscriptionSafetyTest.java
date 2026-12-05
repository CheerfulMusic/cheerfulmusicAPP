package com.qingfeng.music.server.payment;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Financial regression tests use an isolated H2 ledger and authenticated-provider response fixtures. */
class PayPalSubscriptionSafetyTest {
    private PayPalMembershipsTest fixture(boolean annual) {
        var f=new PayPalMembershipsTest();f.setup();if(annual)f.new Annual().prepareAnnual();return f;
    }
    private String code(boolean annual){return annual?"basic-annual":"basic";}
    private void settle(PayPalMembershipsTest f) {
        f.db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP");f.service.reconcileDue();
    }
    private void activate(PayPalMembershipsTest f,boolean annual) {
        f.service.create(f.owner,code(annual));f.paid=true;f.state="ACTIVE";settle(f);assertEquals(100,f.ledger.balance("owner"));
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void changedPriceBetweenPreflightAndSubscriptionReadCannotReturnApproval(boolean annual) {
        var f=fixture(annual);
        doAnswer(i->{f.reference=i.getArgument(0);f.creates++;f.planPriceMinor+=1000;return f.subscription();})
            .when(f.gateway).createMembership(anyString(),anyString(),anyString());
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,code(annual)));
        verify(f.gateway,never()).membershipApproval(any());assertEquals(0,f.ledger.balance("owner"));
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void savedCheckoutRevalidatesPriceAndCanResumeAfterTheCorrectPlanIsRestored(boolean annual) {
        var f=fixture(annual);f.service.create(f.owner,code(annual));int quoted=f.planPriceMinor;
        f.env.withProperty("qingfeng.paypal.memberships.enabled","false");clearInvocations(f.gateway);
        f.planPriceMinor+=1000;assertThrows(RuntimeException.class,()->f.service.create(f.owner,code(annual)));
        verify(f.gateway,never()).membershipApproval(any());
        f.planPriceMinor=quoted;assertNotNull(f.service.create(f.owner,code(annual)).get("checkoutUrl"));assertEquals(1,f.creates);
    }
    @Test void savedAnnualCheckoutAlsoRejectsAnUnexpectedBillingIntervalAndAdditionalTax() {
        var f=fixture(true);f.service.create(f.owner,"basic-annual");clearInvocations(f.gateway);
        f.interval="MONTH";assertThrows(RuntimeException.class,()->f.service.create(f.owner,"basic-annual"));
        f.interval="YEAR";doAnswer(i->{var sub=f.subscription();((ObjectNode)sub.path("plan")).putObject("taxes").put("percentage","20").put("inclusive",false);return sub;})
            .when(f.gateway).membership("I-MEMBER");
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,"basic-annual"));verify(f.gateway,never()).membershipApproval(any());
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void cancellationKeepsUnreconciledPaidReservationAcrossRestartAndRecovery(boolean annual) {
        var f=fixture(annual);f.service.create(f.owner,code(annual));f.paid=true;f.state="ACTIVE";
        doThrow(new IllegalStateException("financial reads offline")).when(f.gateway).membershipTransactions(anyString(),any(),any());
        f.service.stop(f.owner);
        assertEquals("CANCELLED",f.db.queryForObject("SELECT state FROM paypal_membership_checkout",String.class));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner='owner'",Integer.class));
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,code(annual)));assertEquals(1,f.creates);
        assertThrows(RuntimeException.class,()->MembershipChannelReservations.requireOtherChannelFree(f.db,"owner",false));
        var payments=mock(PayPalPaymentService.class);when(payments.gateway()).thenReturn(f.gateway);when(payments.membershipSettlementReady()).thenReturn(true);
        var tx=new TransactionTemplate(new JdbcTransactionManager(f.db.getDataSource()));
        f.service=new PayPalMemberships(f.db,tx,payments,f.ledger,f.env);
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,code(annual)));
        doAnswer(i->f.transactions(i.getArgument(1),i.getArgument(2))).when(f.gateway).membershipTransactions(anyString(),any(),any());
        settle(f);assertEquals(100,f.ledger.balance("owner"));
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        assertEquals(true,f.service.status(f.owner).get("cancelAtEnd"));
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,code(annual)));assertEquals(1,f.creates);
    }
    @Test void confirmedUnpaidCancellationEventuallyReleasesReservationAndNeverCreatesBenefits() {
        var f=fixture(true);f.service.create(f.owner,"basic-annual");
        // Provider-confirmed closure, not an impossible cancellation of APPROVAL_PENDING.
        f.state="CANCELLED";
        doThrow(new IllegalStateException("financial reads offline")).when(f.gateway).membershipTransactions(anyString(),any(),any());
        f.service.stop(f.owner);assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        doAnswer(i->f.transactions(i.getArgument(1),i.getArgument(2))).when(f.gateway).membershipTransactions(anyString(),any(),any());
        settle(f);assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        MembershipChannelReservations.requireOtherChannelFree(f.db,"owner",false);assertEquals(0,f.ledger.balance("owner"));
    }
    @Test void aPreviouslyBookedLastChargeKeepsItsPeriodProtectionWhenHistoricalReadsFail() {
        var f=fixture(true);activate(f,true);
        doThrow(new IllegalStateException("historical reads offline")).when(f.gateway).membershipTransactions(anyString(),any(),any());
        f.service.stop(f.owner);
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        assertEquals(100,f.ledger.balance("owner"));assertThrows(RuntimeException.class,()->f.service.create(f.owner,"basic-annual"));
    }
    @Test void emptyHistoryCannotReleaseAContractWithAKnownUnrecordedCharge() {
        var f=fixture(true);f.service.create(f.owner,"basic-annual");f.paid=true;f.state="ACTIVE";
        doAnswer(i->{var page=f.json.createObjectNode().put("total_pages",1);page.putArray("transactions");return page;})
            .when(f.gateway).membershipTransactions(anyString(),any(),any());
        f.service.stop(f.owner);
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,"basic-annual"));
    }
    @Test void incompleteClosedHistoryKeepsReservationUntilAllWindowsAreChecked() {
        var f=fixture(true);f.anchor=Instant.now().minus(100,ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        f.next=f.anchor.atZone(java.time.ZoneOffset.UTC).plusYears(1).toInstant();f.service.create(f.owner,"basic-annual");
        f.state="CANCELLED";
        f.service.stop(f.owner);
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
        for(int i=0;i<4;i++)settle(f);
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner IS NOT NULL",Integer.class));
    }
    private ObjectNode refund(PayPalMembershipsTest f,String sale,String value) {
        var r=f.json.createObjectNode().put("id","REFUND1").put("sale_id",sale).put("state","completed");
        r.putObject("amount").put("currency","USD").put("total",value);return r;
    }
    private void nativeRefund(PayPalMembershipsTest f,String amount) {
        doAnswer(i->refund(f,"SALE1",amount)).when(f.gateway).membershipRefund("REFUND1");
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void nativeRefundFreezesCurrentAndFutureCreditsEvenWhenTransactionReadsAreStale(boolean annual) {
        var f=fixture(annual);activate(f,annual);nativeRefund(f,annual?"95.04":"9.90");
        assertTrue(f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1"));
        assertEquals(0,f.ledger.balance("owner"));assertTrue(f.ledger.membershipPeriods().active("owner").isEmpty());
        assertEquals(annual?12:1,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE status='UNFUNDED'",Integer.class));
        settle(f);assertEquals(0,f.ledger.balance("owner"));
        f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1");
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
    @Test void partialNativeRefundFreezesWithoutDependingOnTheTransactionEndpoint() {
        var f=fixture(true);activate(f,true);nativeRefund(f,"1.00");
        doThrow(new IllegalStateException("transactions offline")).when(f.gateway).membershipTransactions(anyString(),any(),any());
        f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1");assertEquals(0,f.ledger.balance("owner"));
    }
    @Test void refundBeforeCompletedWebhookCreatesOnlyUnfundedWindows() {
        var f=fixture(true);f.service.create(f.owner,"basic-annual");f.paid=true;f.state="ACTIVE";
        f.transactions(f.paidAt.minusSeconds(1),f.paidAt.plusSeconds(1));nativeRefund(f,"95.04");
        f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1");
        assertEquals(0,f.ledger.balance("owner"));
        assertEquals(12,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE status='UNFUNDED'",Integer.class));
        f.service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER");assertEquals(0,f.ledger.balance("owner"));
    }
    @Test void mismatchedSaleSubscriptionCurrencyOrRefundAmountCannotTouchBenefits() {
        var f=fixture(true);activate(f,true);var r=refund(f,"SALE1","95.04");doAnswer(i->r.deepCopy()).when(f.gateway).membershipRefund("REFUND1");
        assertThrows(RuntimeException.class,()->f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","OTHER"));
        assertThrows(RuntimeException.class,()->f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","I-OTHER","SALE1"));
        ((ObjectNode)r.path("amount")).put("currency","EUR");assertThrows(RuntimeException.class,()->f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1"));
        ((ObjectNode)r.path("amount")).put("currency","USD").put("total","95.05");assertThrows(RuntimeException.class,()->f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","","SALE1"));
        assertEquals(100,f.ledger.balance("owner"));assertEquals(0,f.ledger.balance("other"));
    }
    private record Processor(PayPalPaymentService service,PaymentInbox inbox,AtomicReference<String> pointer) {}
    private Processor processor(PayPalMembershipsTest f) {
        var tx=new TransactionTemplate(new JdbcTransactionManager(f.db.getDataSource()));
        var paypal=new PayPalPaymentService(f.db,tx,f.ledger,mock(PaymentCatalog.class),f.env);
        ReflectionTestUtils.setField(paypal,"enabled",true);ReflectionTestUtils.setField(paypal,"environment","sandbox");
        ReflectionTestUtils.setField(paypal,"clientId","audit-client");ReflectionTestUtils.setField(paypal,"clientSecret","audit-placeholder");
        ReflectionTestUtils.setField(paypal,"merchantId","merchant");ReflectionTestUtils.setField(paypal,"webhookId","WH-AUDIT");
        ReflectionTestUtils.setField(paypal,"sharedGateway",f.gateway);var inbox=mock(PaymentInbox.class);paypal.infrastructure(inbox,mock(PaymentRiskService.class));
        @SuppressWarnings("unchecked") ObjectProvider<PayPalMemberships> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(f.service);paypal.memberships(provider);
        when(f.gateway.verifyWebhook(isNull(),any())).thenReturn(true);
        var pointer=new AtomicReference<String>();doAnswer(i->{pointer.set(i.getArgument(5));return null;}).when(inbox)
            .acceptVerified(eq("PAYPAL_SANDBOX"),eq("merchant"),eq("sandbox"),anyString(),anyString(),anyString());
        return new Processor(paypal,inbox,pointer);
    }
    @Test void realRefundPointerIsKeptAndFailedNativeLookupRetriesInsteadOfCompleting() {
        var f=fixture(true);activate(f,true);var p=processor(f);nativeRefund(f,"95.04");
        String body="""
            {"id":"WH-REFUND-AUDIT","event_type":"PAYMENT.SALE.REFUNDED","resource_type":"refund",
             "resource":{"id":"REFUND1","sale_id":"SALE1","state":"completed","amount":{"currency":"USD","total":"95.04"}}}
            """;
        p.service.webhook(null,body.getBytes(StandardCharsets.UTF_8));
        assertEquals("SALE1",f.json.readTree(p.pointer.get()).path("saleId").asString());
        var event=new PaymentInbox.Delivery("PAYPAL_SANDBOX","WH-REFUND-AUDIT","PAYMENT.SALE.REFUNDED",p.pointer.get(),"audit-token",1,"merchant","sandbox");
        when(p.inbox.claim("PAYPAL_SANDBOX","merchant","sandbox")).thenReturn(Optional.of(event));
        doThrow(new IllegalStateException("native refund offline")).when(f.gateway).membershipRefund("REFUND1");
        assertTrue(p.service.processNextEvent());verify(p.inbox).retry(eq(event),any(RuntimeException.class));verify(p.inbox,never()).complete(any(),any());
        assertEquals(100,f.ledger.balance("owner"));
        clearInvocations(p.inbox);nativeRefund(f,"95.04");p.service.processNextEvent();verify(p.inbox).complete(eq(event),any());
        assertEquals(0,f.ledger.balance("owner"));
    }
    @Test void previouslyQueuedRefundWithoutSaleHintStillResolvesAuthoritatively() {
        var f=fixture(true);activate(f,true);nativeRefund(f,"95.04");var p=processor(f);
        var event=new PaymentInbox.Delivery("PAYPAL_SANDBOX","WH-LEGACY","PAYMENT.SALE.REFUNDED","{\"resourceId\":\"REFUND1\"}","audit-token",1,"merchant","sandbox");
        when(p.inbox.claim("PAYPAL_SANDBOX","merchant","sandbox")).thenReturn(Optional.of(event));
        p.service.processNextEvent();verify(p.inbox).complete(eq(event),any());assertEquals(0,f.ledger.balance("owner"));
    }
    @Test void uncorrelatedRefundCannotBeSilentlyMarkedDone() {
        var f=fixture(true);activate(f,true);nativeRefund(f,"95.04");var p=processor(f);
        doAnswer(i->f.json.createObjectNode().put("id","SALE1").put("billing_agreement_id","I-UNKNOWN")).when(f.gateway).membershipSale("SALE1");
        doAnswer(i->f.json.createObjectNode().put("id","I-UNKNOWN").put("custom_id","unknown")).when(f.gateway).membership("I-UNKNOWN");
        var event=new PaymentInbox.Delivery("PAYPAL_SANDBOX","WH-UNKNOWN","PAYMENT.SALE.REFUNDED","{\"resourceId\":\"REFUND1\",\"saleId\":\"SALE1\"}","audit-token",1,"merchant","sandbox");
        when(p.inbox.claim("PAYPAL_SANDBOX","merchant","sandbox")).thenReturn(Optional.of(event));
        p.service.processNextEvent();verify(p.inbox).retry(eq(event),any(RuntimeException.class));verify(p.inbox,never()).complete(any(),any());assertEquals(100,f.ledger.balance("owner"));
    }
}
