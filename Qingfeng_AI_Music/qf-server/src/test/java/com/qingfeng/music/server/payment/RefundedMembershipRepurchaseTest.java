package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real isolated ledger transactions, with the existing authenticated Stripe transport fixture. */
class RefundedMembershipRepurchaseTest {
    static final String SCOPE="acct_offline12345678:sandbox:",OLD=SCOPE+"in_first";
    final CreatorPrincipal owner=new CreatorPrincipal("a");
    JdbcTemplate db;JdbcFencedCreditsLedger ledger;StripeMembershipScenario scenario;
    StripeMemberships service;StripeCheckoutGateway gateway;ObjectNode refund;

    @BeforeEach void setup() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        scenario=new StripeMembershipScenario(db,ledger);
        service=ReflectionTestUtils.invokeMethod(scenario,"service");
        gateway=spy((StripeCheckoutGateway)ReflectionTestUtils.getField(service,"gateway"));
        ReflectionTestUtils.setField(service,"gateway",gateway);
        service.create(owner,"basic");ReflectionTestUtils.setField(scenario,"completed",true);
        service.verifyInvoice("in_first").apply().run();
        refund=ReflectionTestUtils.invokeMethod(scenario,"refund","re_full",990L);
    }

    @SuppressWarnings("unchecked") void refund() {
        ((List<JsonNode>)ReflectionTestUtils.getField(scenario,"refunds")).add(refund);
        service.verifyFinancial("refund.updated",refund,"pi_in_first").apply().run();
    }
    void reconcile() {
        db.update("UPDATE stripe_membership_checkout SET next_check=CURRENT_TIMESTAMP");
        service.reconcileDue(invoice->{});
    }
    void replacePeriod() {
        var old=db.queryForMap("SELECT starts_at,ends_at FROM membership_period WHERE invoice_ref=?",OLD);
        var start=((java.sql.Timestamp)old.get("starts_at")).toInstant().plusSeconds(60);
        var end=((java.sql.Timestamp)old.get("ends_at")).toInstant().plusSeconds(60);
        var payment=new StripeMembershipFunds.Payment(SCOPE+"in_new","a","cus_member","pi_new","ch_new",990);
        var period=new Period(payment.invoice(),SCOPE+"sub_new","basic",start,end,100,990,"USD");
        var funds=new StripeMembershipFunds.Snapshot(0,0,"none",false,false,false,StripeMembershipFunds.Evidence.empty());
        var store=new StripeMembershipPayments(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),
            ledger.membershipPeriods(),"acct_offline12345678","sandbox");
        store.recordInvoice(period,payment,funds,false);store.recordInvoice(period,payment,funds,false);
    }

    @Test void fullRefundOfStoppedContractAllowsNewCheckoutAndOneNewPaidPeriod() {
        var original=db.queryForMap("SELECT starts_at,ends_at,price_minor FROM membership_period WHERE invoice_ref=?",OLD);
        service.cancel(owner);refund();reconcile();
        verify(gateway).finishRefundedCancellation("sub_member");
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        var status=service.status(owner,true);
        assertFalse(status.containsKey("nextPurchaseAt"));assertFalse(status.containsKey("status"));
        assertFalse(status.containsKey("paidUntil"));assertEquals(0,ledger.balance("a"));
        assertNull(new MemberPackOrders(db,ledger).quote("a",java.time.Duration.ZERO));
        ReflectionTestUtils.setField(scenario,"completed",false);
        doAnswer(call->{var session=(ObjectNode)call.callRealMethod();return session.put("id","cs_replacement");})
            .when(gateway).frozenCheckout(anyString(),anyString(),anyMap());
        assertTrue(service.create(owner,"basic").get("checkoutUrl").startsWith("https://checkout.stripe.com/"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout WHERE active_owner='a'",Integer.class));
        replacePeriod();assertEquals(100,ledger.balance("a"));
        assertEquals(SCOPE+"in_new",ledger.membershipPeriods().active("a").orElseThrow().invoice());
        assertNotNull(new MemberPackOrders(db,ledger).quote("a",java.time.Duration.ZERO));
        assertEquals(original,db.queryForMap("SELECT starts_at,ends_at,price_minor FROM membership_period WHERE invoice_ref=?",OLD));
        assertEquals("UNFUNDED",db.queryForObject("SELECT status FROM p0_credit_batch WHERE membership_period_ref=?",String.class,OLD));
    }

    @Test void cancelledAndAlreadyRefundedContractDoesNotNeedAnotherCancellation() {
        refund();ReflectionTestUtils.setField(scenario,"subscriptionState","canceled");reconcile();
        assertTrue(ledger.membershipPeriods().nextNonOverlappingStart("a").isEmpty());
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        verify(gateway,never()).finishRefundedCancellation(anyString());
    }

    @Test void refundDoesNotCancelAnOtherwiseRenewingContract() {
        refund();reconcile();
        assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));
        verify(gateway,never()).finishRefundedCancellation(anyString());
    }

    @ParameterizedTest @ValueSource(strings={"partial","pending","dispute","review"})
    void uncertainOrIncompleteFundsKeepTheCalendarReservation(String kind) {
        service.cancel(owner);
        if(kind.equals("partial"))refund.put("amount",200);
        if(kind.equals("pending"))refund.put("status","pending");
        refund();
        if(kind.equals("dispute"))db.update("UPDATE stripe_membership_payment SET dispute_status='lost'");
        if(kind.equals("review"))db.update("UPDATE stripe_membership_payment SET review_required=TRUE");
        assertTrue(ledger.membershipPeriods().nextNonOverlappingStart("a").isPresent());
        assertThrows(IllegalStateException.class,this::replacePeriod);
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));
        verify(gateway,never()).finishRefundedCancellation(anyString());
    }

    @Test void lostCancellationResponseKeepsReservationUntilTheOriginalContractIsReadClosed() {
        service.cancel(owner);refund();
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("response lost");})
            .when(gateway).finishRefundedCancellation("sub_member");
        reconcile();assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));
        reconcile();assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        verify(gateway,times(1)).finishRefundedCancellation("sub_member");
    }

    @Test void oldFundsCannotReviveAnOverlappingPeriodAfterRepurchase() {
        service.cancel(owner);refund();reconcile();replacePeriod();
        refund.put("status","failed").put("balance_transaction","txn_full_debit").put("failure_balance_transaction","txn_full_return");
        var returned=service.verifyFinancial("refund.failed",refund,"pi_in_first");
        assertThrows(IllegalStateException.class,()->returned.apply().run());
        assertEquals(true,db.queryForObject("SELECT unfunded FROM stripe_membership_payment WHERE invoice_ref=?",Boolean.class,OLD));
        assertEquals(990,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment WHERE invoice_ref=?",Long.class,OLD));
        assertEquals(100,ledger.balance("a"));
        assertEquals(SCOPE+"in_new",ledger.membershipPeriods().active("a").orElseThrow().invoice());
    }

    @Test void unknownPaidReceiptRetainsTheContractWhileRefundedBillIsAlreadyKnown() {
        service.cancel(owner);refund();
        var page=new tools.jackson.databind.ObjectMapper().createObjectNode().put("has_more",false);
        page.putArray("data").addObject().put("id","in_unknown");
        doReturn(page).when(gateway).membershipInvoices(anyString(),any());
        reconcile();assertEquals("a",db.queryForObject("SELECT active_owner FROM stripe_membership_checkout",String.class));
        verify(gateway,never()).finishRefundedCancellation(anyString());
    }

    @Test void oldFullRefundIsScheduledForPromptReconciliationWithoutAnyGetMutation() {
        service.cancel(owner);refund();
        db.update("UPDATE stripe_membership_checkout SET next_check=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP)");
        service.verifyInvoice("in_first").apply().run();
        Instant due=db.queryForObject("SELECT next_check FROM stripe_membership_checkout",java.sql.Timestamp.class).toInstant();
        assertTrue(due.isBefore(Instant.now().plusSeconds(65)));
        var before=db.queryForMap("SELECT * FROM stripe_membership_checkout");
        clearInvocations(gateway);service.status(owner,true);
        verify(gateway,never()).subscription(anyString());verify(gateway,never()).membershipInvoice(anyString());
        verify(gateway,never()).finishRefundedCancellation(anyString());
        assertEquals(before,db.queryForMap("SELECT * FROM stripe_membership_checkout"));
    }
}
