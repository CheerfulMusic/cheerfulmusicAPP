package com.qingfeng.music.server.payment;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PayPalCheckoutCancellationTest {
    @Test void receiptProofComparesAllIdentifiersWithTheSameExplicitMySqlCollation() {
        for(String column:List.of("subscription_id","merchant","environment","owner_id"))
            assertTrue(PayPalCheckoutLifecycle.paymentReceiptJoin(true).contains("(a."+column+" COLLATE utf8mb4_bin)=(p."+column+" COLLATE utf8mb4_bin)"));
        assertFalse(PayPalCheckoutLifecycle.paymentReceiptJoin(false).contains("COLLATE"));
    }
    PayPalMembershipsTest f;Connection schema;int activations,refunds;String refundState="completed";
    final List<String> refundKeys=new ArrayList<>();
    @BeforeEach void setup() throws Exception {
        f=new PayPalMembershipsTest();f.setup();schema=f.db.getDataSource().getConnection();
        when(f.gateway.createMembership(anyString(),eq("P-BASIC"),anyString(),eq(true))).thenAnswer(i->{f.creates++;f.reference=i.getArgument(0);return f.subscription();});
        doAnswer(i->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());activations++;f.state="ACTIVE";f.paid=true;return null;}).when(f.gateway).activateMembership("I-MEMBER");
        when(f.gateway.refundMembershipSale(anyString(),anyString())).thenAnswer(i->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());refunds++;refundKeys.add(i.getArgument(1));return refund(i.getArgument(0));
        });
        when(f.gateway.membershipRefund("REFUND1")).thenAnswer(i->refund("SALE1"));
    }
    @AfterEach void close() throws Exception {schema.close();}
    void enable() {org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(schema,new ClassPathResource("db/migration/V86__paypal_checkout_cancellation.sql"));}
    PayPalCheckoutLifecycle lifecycle() {return new PayPalCheckoutLifecycle(f.db,new TransactionTemplate(new JdbcTransactionManager(f.db.getDataSource())),()->f.gateway,"merchant","sandbox");}
    ObjectNode refund(String sale) {var p=f.json.createObjectNode().put("id","REFUND1").put("sale_id",sale).put("state",refundState);p.putObject("amount").put("currency","USD").put("total","9.90");return p;}
    void settle() {f.db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP");f.service.reconcileDue();}
    void legacyCancelled() {f.service.create(f.owner,"basic");enable();assertTrue(f.service.cancel(f.owner,f.reference));}
    @Test void closedMembershipStatusKeepsCancelledHistoryWithoutProviderCredentials() {
        legacyCancelled();
        f.env.setProperty("qingfeng.paypal.memberships.enabled", "false");
        doThrow(new IllegalArgumentException("Missing PayPal credentials")).when(f.payments).gateway();

        var status = f.service.status(f.owner);
        assertEquals(false, status.get("available"));
        assertEquals(false, status.get("annualAvailable"));
        assertEquals(f.reference, status.get("cancelledPayPalCheckoutId"));
        assertNoBenefits();
    }

    void latePayment() {f.state="ACTIVE";f.paid=true;settle();}
    void assertNoBenefits() {assertEquals(0,f.ledger.balance("owner"));assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));}

    @Test void limitedReleaseCannotResumeACancellationOrExposeItsApprovalLink() {
        f.service.create(f.owner,"basic");
        assertFalse(f.service.cancel(f.owner,f.reference));
        enable();
        f.env.setProperty("qingfeng.singer.limited","true");
        var before=f.db.queryForMap("SELECT * FROM paypal_membership_checkout WHERE id=?",f.reference);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->f.service.resumeCheckout(f.owner,f.reference));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->f.service.create(f.owner,"basic"));
        assertEquals(before,f.db.queryForMap("SELECT * FROM paypal_membership_checkout WHERE id=?",f.reference));
        assertEquals(false,f.service.status(f.owner).get("canResumeCheckout"));
        assertEquals(0,activations);assertNoBenefits();
    }

    @Test void limitedReleaseOnlyObservesAnApprovedOrderAndStillPostsItsProvenPaymentOnce() {
        enable();f.service.create(f.owner,"basic");f.service.completeCheckout(f.owner,f.reference);
        f.env.setProperty("qingfeng.singer.limited","true");f.state="APPROVED";
        f.service.completeCheckout(f.owner,f.reference);f.service.checkCheckout(f.owner,f.reference);settle();
        assertEquals(0,activations);assertNoBenefits();
        f.state="ACTIVE";f.paid=true;f.service.completeCheckout(f.owner,f.reference);settle();
        assertEquals(0,activations);assertEquals(100,f.ledger.balance("owner"));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }

    @Test void aNewUnpaidPurchaseCancelsImmediatelyAndStaysCancelledAcrossRefreshAndRestart() {
        enable();var created=f.service.create(f.owner,"basic");assertEquals(f.reference,created.get("checkoutId"));
        assertTrue(lifecycle().control(f.reference,"owner").merchant());assertTrue(f.service.cancel(f.owner,f.reference));
        assertEquals("APPROVAL_PENDING",f.db.queryForObject("SELECT state FROM paypal_membership_checkout",String.class));
        assertNull(f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));
        assertEquals(f.reference,f.service.status(f.owner).get("cancelledPayPalCheckoutId"));
        assertFalse(f.service.status(f.owner).containsKey("plan"));assertFalse(f.service.status(f.owner).containsKey("pendingCheckoutId"));
        f.service.checkCheckout(f.owner,f.reference);assertTrue(lifecycle().control(f.reference,"owner").cancelled());
        assertThrows(RuntimeException.class,()->f.service.resumeCheckout(f.owner,f.reference));
        assertDoesNotThrow(()->MembershipChannelReservations.requireOtherChannelFree(f.db,"owner",false));
        verify(f.gateway,never()).cancelMembership(anyString());verify(f.gateway,never()).activateMembership(anyString());assertNoBenefits();
    }
    @Test void cancellingAnUnpaidControlledPurchaseDoesNotDependOnProviderAvailability() {
        enable();f.service.create(f.owner,"basic");clearInvocations(f.gateway);
        doThrow(new IllegalStateException("offline")).when(f.gateway).membership(anyString());
        assertTrue(f.service.cancel(f.owner,f.reference));assertTrue(f.service.cancel(f.owner,f.reference));
        verifyNoInteractions(f.gateway);assertNoBenefits();
    }
    @Test void anOldUnconfirmedControlledCreationCanStillBeCancelledWithoutRecoveringOrApprovingIt() {
        enable();f.service.create(f.owner,"basic");f.db.update("UPDATE paypal_membership_checkout SET state='MANUAL',subscription_id=NULL,created_at=TIMESTAMPADD(DAY,-3,CURRENT_TIMESTAMP)");
        assertEquals(true,f.service.status(f.owner).get("canCancelPurchase"));assertEquals(f.reference,f.service.status(f.owner).get("pendingCheckoutId"));
        clearInvocations(f.gateway);assertTrue(f.service.cancel(f.owner,f.reference));verifyNoInteractions(f.gateway);assertNoBenefits();
    }
    @Test void onlyExplicitCompletionOfTheOwnedApprovedPurchaseCanActivateAndGrantOnce() {
        enable();f.service.create(f.owner,"basic");f.state="APPROVED";settle();assertEquals(0,activations);
        assertThrows(RuntimeException.class,()->f.service.completeCheckout(new com.qingfeng.music.server.security.CreatorPrincipal("other"),f.reference));
        f.service.completeCheckout(f.owner,f.reference);f.service.completeCheckout(f.owner,f.reference);settle();
        assertEquals(1,activations);assertEquals(100,f.ledger.balance("owner"));assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
    @Test void delayedApprovalAfterTheReturnIsRecoveredButCancellationBeforeItPreventsActivation() {
        enable();f.service.create(f.owner,"basic");f.service.completeCheckout(f.owner,f.reference);
        assertEquals(0,activations);assertTrue(f.service.cancel(f.owner,f.reference));f.state="APPROVED";settle();
        f.service.completeCheckout(f.owner,f.reference);assertEquals(0,activations);assertNoBenefits();
    }
    @Test void aReturnObservedBeforePaypalApprovalEventuallyActivatesTheSameContract() {
        enable();f.service.create(f.owner,"basic");f.service.completeCheckout(f.owner,f.reference);assertEquals(0,activations);
        f.state="APPROVED";settle();assertEquals(1,activations);assertEquals(100,f.ledger.balance("owner"));assertEquals(1,f.creates);
    }
    @Test void cancellationDuringCreationDoesNotLeakAnApprovalLinkOrLoseTheRemoteIdentity() {
        enable();when(f.gateway.createMembership(anyString(),eq("P-BASIC"),anyString(),eq(true))).thenAnswer(i->{
            f.reference=i.getArgument(0);assertTrue(f.service.cancel(f.owner,f.reference));return f.subscription();
        });
        assertThrows(RuntimeException.class,()->f.service.create(f.owner,"basic"));
        assertEquals("I-MEMBER",f.db.queryForObject("SELECT subscription_id FROM paypal_membership_checkout",String.class));
        assertNull(f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));assertNoBenefits();
    }
    @Test void aLegacyUnapprovedPurchaseReleasesItsSlotWithoutCallingApprovalOrActivation() {
        legacyCancelled();assertEquals("AUTOMATIC",lifecycle().control(f.reference,"owner").mode());
        assertNull(f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));
        assertTrue(f.service.cancel(f.owner,f.reference));verify(f.gateway,never()).activateMembership(anyString());assertNoBenefits();
    }
    @Test void aLegacyApprovedButNotYetPaidPurchaseCanBeCancelledAndItsLaterPaymentIsRefunded() {
        f.service.create(f.owner,"basic");enable();f.state="APPROVED";f.service.checkCheckout(f.owner,f.reference);
        assertEquals(true,f.service.status(f.owner).get("canCancelPurchase"));assertTrue(f.service.cancel(f.owner,f.reference));
        latePayment();assertEquals(1,refunds);verify(f.gateway,never()).activateMembership(anyString());assertNoBenefits();
    }
    @Test void aPreviouslyStuckLegacyCancellationCanBeCancelledAgainAfterTheMigration() {
        f.service.create(f.owner,"basic");assertFalse(f.service.cancel(f.owner,f.reference));enable();
        assertEquals(true,f.service.status(f.owner).get("canCancelPurchase"));assertTrue(f.service.cancel(f.owner,f.reference));
        assertFalse(f.service.status(f.owner).containsKey("pendingCheckoutId"));assertNoBenefits();
    }
    @Test void anOfflineLegacyProviderDoesNotLetTheSiteClaimItsAutomaticContractIsUnpaid() {
        f.service.create(f.owner,"basic");enable();doThrow(new IllegalStateException("offline")).when(f.gateway).membership(anyString());
        assertFalse(f.service.cancel(f.owner,f.reference));assertEquals("owner",f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));
        assertFalse(lifecycle().control(f.reference,"owner").cancelled());assertNoBenefits();
    }
    @Test void paymentThatWonBeforeCancellationKeepsItsPaidBenefitsAndOnlyStopsRenewal() {
        f.service.create(f.owner,"basic");enable();f.state="ACTIVE";f.paid=true;
        assertTrue(f.service.cancel(f.owner,f.reference));assertEquals(100,f.ledger.balance("owner"));assertEquals(0,refunds);
        assertFalse(lifecycle().control(f.reference,"owner").cancelled());assertEquals(true,f.service.status(f.owner).get("cancelAtEnd"));
    }
    @Test void latePaymentOnACancelledLegacyLinkIsRefundedWithoutOpeningAnyPaidPeriod() {
        legacyCancelled();latePayment();settle();
        assertEquals(1,refunds);assertEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        assertEquals("CANCELLED",f.state);assertNoBenefits();
        var bills=new MembershipBillsController(f.db).list(f.owner,0,false,"refund");
        assertEquals(1,bills.items().size());assertEquals(990,bills.items().get(0).refundMinor());assertEquals("REFUND",bills.items().get(0).kind());
        assertTrue(new MembershipBillsController(f.db).list(f.owner,0,false,"closed").items().stream().anyMatch(b->"CANCELLED".equals(b.state())));
    }
    @Test void aPendingNativeRefundRemainsVisibleAndARefundWebhookCanFinishIt() {
        legacyCancelled();refundState="pending";latePayment();assertEquals(true,f.service.status(f.owner).get("paypalRefundPending"));
        refundState="completed";
        assertTrue(f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","I-MEMBER","SALE1"));
        assertEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));assertEquals(1,refunds);assertNoBenefits();
    }
    @Test void aLostRefundResponseReusesItsSavedIdempotencyKeyAfterProcessReconstruction() {
        legacyCancelled();doAnswer(i->{refunds++;refundKeys.add(i.getArgument(1));throw new IllegalStateException("lost response");}).when(f.gateway).refundMembershipSale(anyString(),anyString());
        latePayment();assertEquals("SENDING",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        f.db.update("UPDATE paypal_checkout_refund SET next_check=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        doAnswer(i->{refunds++;refundKeys.add(i.getArgument(1));return refund(i.getArgument(0));}).when(f.gateway).refundMembershipSale(anyString(),anyString());
        lifecycle().reconcileRefunds();assertEquals(2,refunds);assertEquals(1,new HashSet<>(refundKeys).size());assertNoBenefits();
    }
    @Test void aNativeFullRefundAfterALostResponseNeverCreatesASecondRefundRequest() {
        legacyCancelled();doThrow(new IllegalStateException("lost")).when(f.gateway).refundMembershipSale(anyString(),anyString());latePayment();
        var original=(ObjectNode)f.gateway.membershipSale("SALE1");original.put("state","refunded");when(f.gateway.membershipSale("SALE1")).thenReturn(original);
        f.db.update("UPDATE paypal_checkout_refund SET next_check=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        lifecycle().reconcileRefunds();assertEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        verify(f.gateway,times(1)).refundMembershipSale(anyString(),anyString());assertNoBenefits();
    }
    @Test void refundRetriesNeverOutliveTheProvidersThirtyDayIdempotencyWindow() {
        legacyCancelled();doThrow(new IllegalStateException("lost")).when(f.gateway).refundMembershipSale(anyString(),anyString());latePayment();
        f.db.update("UPDATE paypal_checkout_refund SET first_sent_at=TIMESTAMPADD(DAY,-31,CURRENT_TIMESTAMP),next_check=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        lifecycle().reconcileRefunds();assertEquals("REVIEW",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        verify(f.gateway,times(1)).refundMembershipSale(anyString(),anyString());assertEquals(true,f.service.status(f.owner).get("paypalRefundReview"));assertNoBenefits();
    }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"wrongSale","wrongAmount","wrongSubscription"})
    void foreignOrMalformedRefundProofNeverBecomesAConfirmedRefund(String fault) {
        legacyCancelled();
        if(fault.equals("wrongSubscription")) {
            var original=f.json.createObjectNode().put("id","SALE1").put("billing_agreement_id","I-OTHER").put("create_time",f.paidAt.toString()).put("state","completed");
            original.putObject("amount").put("currency","USD").put("total","9.90");doReturn(original).when(f.gateway).membershipSale("SALE1");
        } else doAnswer(i->{var p=refund("SALE1");if(fault.equals("wrongSale"))p.put("sale_id","OTHER");else p.putObject("amount").put("currency","USD").put("total","99.00");return p;}).when(f.gateway).refundMembershipSale(anyString(),anyString());
        latePayment();assertNotEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));assertNoBenefits();
    }
    @Test void repeatedAndOutOfOrderSaleCallbacksNeverGrantOrRefundTwice() {
        legacyCancelled();latePayment();
        assertTrue(f.service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertTrue(f.service.verifiedEvent("BILLING.SUBSCRIPTION.ACTIVATED","I-MEMBER",null));
        assertEquals(1,refunds);assertNoBenefits();
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_checkout_refund",Integer.class));
    }
    @Test void aFailedContractCancellationCannotStarveTheRefundForALateCancelledPurchase() {
        legacyCancelled();doThrow(new IllegalStateException("cancel endpoint offline")).when(f.gateway).cancelMembership("I-MEMBER");
        latePayment();assertEquals(1,refunds);assertEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        assertNull(f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));assertNoBenefits();
    }
    @Test void failedRefundsAreShownForReviewRatherThanReportedAsCompleted() {
        legacyCancelled();refundState="failed";latePayment();assertEquals(true,f.service.status(f.owner).get("paypalRefundReview"));
        assertEquals("REVIEW",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));assertNoBenefits();
    }
    @Test void anAuthoritativeCompletedRefundCanResolveAnEarlierManualReview() {
        legacyCancelled();refundState="failed";latePayment();assertEquals("REVIEW",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));
        refundState="completed";assertTrue(f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","REFUND1","I-MEMBER","SALE1"));
        assertEquals("REFUNDED",f.db.queryForObject("SELECT state FROM paypal_checkout_refund",String.class));assertNoBenefits();
    }
    @Test void olderQueuedRefundEventsUsingTheOriginalSaleAreVerifiedWithoutCallingTheWrongResource() {
        legacyCancelled();latePayment();
        var original=(ObjectNode)f.gateway.membershipSale("SALE1");original.put("state","refunded");doReturn(original).when(f.gateway).membershipSale("SALE1");
        assertTrue(f.service.verifiedEvent("PAYMENT.SALE.REFUNDED","SALE1","I-MEMBER"));
        verify(f.gateway,never()).membershipRefund("SALE1");assertEquals(1,refunds);assertNoBenefits();
    }
    @Test void aCancelledLinkIsStillReconciledAfterTheOldOneHundredEightyDayWindow() {
        legacyCancelled();f.db.update("UPDATE paypal_membership_checkout SET created_at=TIMESTAMPADD(DAY,-366,CURRENT_TIMESTAMP)");
        latePayment();assertEquals(1,refunds);assertNoBenefits();
    }
    @Test void anActivationAlreadyInFlightIsResolvedAsPaymentRatherThanSilentlyErased() throws Exception {
        enable();f.service.create(f.owner,"basic");f.state="APPROVED";
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));activations++;f.state="ACTIVE";f.paid=true;return null;}).when(f.gateway).activateMembership("I-MEMBER");
        var pool=Executors.newSingleThreadExecutor();
        try {
            var complete=pool.submit(()->{try {f.service.completeCheckout(f.owner,f.reference);}catch(RuntimeException concurrentCancellation) {}});
            assertTrue(entered.await(8,TimeUnit.SECONDS));assertFalse(f.service.cancel(f.owner,f.reference));
            assertFalse(lifecycle().control(f.reference,"owner").cancelled());release.countDown();complete.get(8,TimeUnit.SECONDS);settle();
            assertEquals("CANCELLED",f.state);assertEquals(1,activations);assertEquals(100,f.ledger.balance("owner"));assertEquals(0,refunds);
        }finally {release.countDown();pool.shutdownNow();}
    }
    @Test void concurrentCompletionAndWebhookCannotStartTwoActivationRequests() throws Exception {
        enable();f.service.create(f.owner,"basic");f.state="APPROVED";
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        doAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));activations++;f.state="ACTIVE";f.paid=true;return null;}).when(f.gateway).activateMembership("I-MEMBER");
        try {
            var first=pool.submit(()->f.service.completeCheckout(f.owner,f.reference));assertTrue(entered.await(8,TimeUnit.SECONDS));
            assertEquals("processing",f.service.status(f.owner).get("status"));assertEquals(false,f.service.status(f.owner).get("canResumeCheckout"));
            f.service.completeCheckout(f.owner,f.reference);f.service.checkCheckout(f.owner,f.reference);
            release.countDown();first.get(8,TimeUnit.SECONDS);assertEquals(1,activations);assertEquals(100,f.ledger.balance("owner"));
        }finally {release.countDown();pool.shutdownNow();}
    }
}
