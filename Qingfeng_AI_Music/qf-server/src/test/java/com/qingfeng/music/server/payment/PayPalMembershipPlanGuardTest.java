package com.qingfeng.music.server.payment;

import java.sql.Connection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Isolated ledger transactions; provider calls are mocked and never charge a real account. */
class PayPalMembershipPlanGuardTest {
    PayPalMembershipsTest f;
    Connection schema;
    int activations;

    void setup(boolean annual) throws Exception {
        f=new PayPalMembershipsTest();f.setup();
        if(annual)f.new Annual().prepareAnnual();
        schema=f.db.getDataSource().getConnection();
        ScriptUtils.executeSqlScript(schema,new ClassPathResource("db/migration/V86__paypal_checkout_cancellation.sql"));
        doAnswer(call->{f.creates++;f.reference=call.getArgument(0);return f.subscription();})
            .when(f.gateway).createMembership(anyString(),anyString(),anyString(),eq(true));
        doAnswer(call->{activations++;f.state="ACTIVE";f.paid=true;return null;})
            .when(f.gateway).activateMembership("I-MEMBER");
    }
    @AfterEach void close() throws Exception {if(schema!=null)schema.close();}
    String code(boolean annual) {return annual?"basic-annual":"basic";}
    void settle() {f.db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP");f.service.reconcileDue();}
    void noBenefits() {
        assertEquals(0,f.ledger.balance("owner"));
        assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
    }
    void unavailable(org.junit.jupiter.api.function.Executable request) {
        assertEquals(503,assertThrows(ResponseStatusException.class,request).getStatusCode().value());
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void outstandingBalanceCollectionIsBlockedBeforeReservingOrCreatingAPurchase(boolean annual) throws Exception {
        setup(annual);f.paymentPreferences.put("auto_bill_outstanding",true);
        unavailable(()->f.service.create(f.owner,code(annual)));
        assertEquals(0,f.creates);assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout",Integer.class));
        verify(f.gateway,never()).membershipApproval(any());noBenefits();
    }

    @ParameterizedTest @ValueSource(strings={
        "{}", "null", "[]", "{\"auto_bill_outstanding\":\"false\",\"payment_failure_threshold\":1}",
        "{\"auto_bill_outstanding\":0,\"payment_failure_threshold\":1}",
        "{\"auto_bill_outstanding\":false}",
        "{\"auto_bill_outstanding\":false,\"payment_failure_threshold\":0}",
        "{\"auto_bill_outstanding\":false,\"payment_failure_threshold\":2}",
        "{\"auto_bill_outstanding\":false,\"payment_failure_threshold\":\"1\"}",
        "{\"auto_bill_outstanding\":false,\"payment_failure_threshold\":1.0}"
    })
    void missingOrMalformedPaymentPreferencesCannotDefaultToTheProviderPolicy(String json) throws Exception {
        setup(false);var plan=f.plan();plan.set("payment_preferences",f.json.readTree(json));
        doReturn(plan).when(f.gateway).membershipPlan("P-BASIC");
        unavailable(()->f.service.create(f.owner,"basic"));assertEquals(0,f.creates);noBenefits();
    }

    @ParameterizedTest @ValueSource(strings={"basic","standard","premium","basic-annual","standard-annual","premium-annual"})
    void supportedMonthlyAndAnnualPlansStillActivateAndGrantOnlyOnce(String code) throws Exception {
        boolean annual=code.endsWith("-annual");setup(annual);
        var plan=StripeMemberships.plans(annual).stream().filter(p->p.code().equals(code)).findFirst().orElseThrow();
        f.billingPlanId=f.env.getProperty("qingfeng.paypal.memberships."+code+"-plan-id");
        f.planPriceMinor=plan.priceMinor();f.amount=plan.priceMinor();
        doAnswer(call->f.plan()).when(f.gateway).membershipPlan(f.billingPlanId);
        f.service.create(f.owner,code);f.state="APPROVED";f.service.completeCheckout(f.owner,f.reference);
        settle();f.service.completeCheckout(f.owner,f.reference);
        assertEquals(1,activations);assertEquals(plan.credits(),f.ledger.balance("owner"));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }

    @Test void backgroundCreationRecoveryRechecksThePlanBeforeProviderWrite() throws Exception {
        setup(false);var safe=f.plan();var unsafe=f.plan();((ObjectNode)unsafe.path("payment_preferences")).put("auto_bill_outstanding",true);
        doReturn(safe,unsafe).when(f.gateway).membershipPlan("P-BASIC");
        unavailable(()->f.service.create(f.owner,"basic"));assertEquals(0,f.creates);
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout",Integer.class));
        noBenefits();
    }

    @Test void aPreferenceChangeDuringCreationCannotReturnAnApprovalLink() throws Exception {
        setup(false);
        doAnswer(call->{f.creates++;f.reference=call.getArgument(0);f.paymentPreferences.put("auto_bill_outstanding",true);return f.subscription();})
            .when(f.gateway).createMembership(anyString(),anyString(),anyString(),eq(true));
        unavailable(()->f.service.create(f.owner,"basic"));
        verify(f.gateway,never()).membershipApproval(any());assertEquals(0,activations);noBenefits();
    }

    @Test void continuingAnExistingUnpaidPurchaseRechecksPreferencesBeforeResuming() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.paymentPreferences.put("auto_bill_outstanding",true);clearInvocations(f.gateway);
        unavailable(()->f.service.resumeCheckout(f.owner,f.reference));
        verify(f.gateway,never()).membershipApproval(any());assertEquals(1,f.creates);noBenefits();
    }

    @Test void explicitCompletionCannotClaimActivationAfterThePlanChanges() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.state="APPROVED";f.paymentPreferences.put("auto_bill_outstanding",true);
        unavailable(()->f.service.completeCheckout(f.owner,f.reference));
        assertEquals("OPEN",f.db.queryForObject("SELECT phase FROM paypal_checkout_lifecycle",String.class));
        assertEquals(false,f.db.queryForObject("SELECT completion_requested FROM paypal_checkout_lifecycle",Boolean.class));
        assertEquals(0,activations);noBenefits();
    }

    @Test void queuedActivationRechecksPreferencesAndRecoversAfterTheyAreCorrected() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.service.completeCheckout(f.owner,f.reference);
        f.state="APPROVED";f.paymentPreferences.put("auto_bill_outstanding",true);settle();
        assertEquals(0,activations);assertEquals("OPEN",f.db.queryForObject("SELECT phase FROM paypal_checkout_lifecycle",String.class));noBenefits();
        f.paymentPreferences.put("auto_bill_outstanding",false);settle();settle();
        assertEquals(1,activations);assertEquals(100,f.ledger.balance("owner"));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void changedPurchasePreferencesDoNotBlockPaidReceiptRecoveryOrStoppingRenewal(boolean annual) throws Exception {
        setup(annual);f.service.create(f.owner,code(annual));f.paymentPreferences.put("auto_bill_outstanding",true);
        f.state="ACTIVE";f.paid=true;f.service.completeCheckout(f.owner,f.reference);settle();
        assertEquals(100,f.ledger.balance("owner"));assertEquals(0,activations);
        assertTrue(f.service.cancel(f.owner,f.reference));settle();
        assertEquals(100,f.ledger.balance("owner"));assertTrue(f.service.status(f.owner).containsKey("paidUntil"));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }

    @Test void unpaidCancellationStillWorksWhenThePurchaseConfigurationIsUnsafe() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.paymentPreferences.put("auto_bill_outstanding",true);clearInvocations(f.gateway);
        assertTrue(f.service.cancel(f.owner,f.reference));verifyNoInteractions(f.gateway);
        assertNull(f.db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));noBenefits();
    }

    @Test void activationUsesTheFreshCatalogEvenWhenTheSubscriptionSnapshotStillLooksSafe() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.state="APPROVED";
        var unsafe=f.plan();((ObjectNode)unsafe.path("payment_preferences")).put("auto_bill_outstanding",true);
        doReturn(unsafe).when(f.gateway).membershipPlan("P-BASIC");
        unavailable(()->f.service.completeCheckout(f.owner,f.reference));assertEquals(0,activations);noBenefits();
    }

    @Test void anUnsafeSubscriptionSnapshotCannotBeHiddenByASafeCatalog() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.state="APPROVED";
        var unsafe=f.subscription();((ObjectNode)unsafe.path("plan").path("payment_preferences")).put("auto_bill_outstanding",true);
        doReturn(unsafe).when(f.gateway).membership("I-MEMBER");
        unavailable(()->f.service.completeCheckout(f.owner,f.reference));assertEquals(0,activations);noBenefits();
    }

    @Test void anAlreadyPaidReceiptCanSettleWhenTheCurrentPlanCatalogIsOffline() throws Exception {
        setup(false);f.service.create(f.owner,"basic");f.state="ACTIVE";f.paid=true;
        doThrow(new PayPalCheckoutGateway.ProviderHttpException(503)).when(f.gateway).membershipPlan("P-BASIC");
        f.service.completeCheckout(f.owner,f.reference);settle();
        assertEquals(100,f.ledger.balance("owner"));assertEquals(0,activations);
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
}
