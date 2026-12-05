package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MembershipChannelAvailabilityTest {
    final CreatorPrincipal owner=new CreatorPrincipal("owner");
    final StripePaymentService payments=mock(StripePaymentService.class);
    final StripeMemberships stripe=mock(StripeMemberships.class);
    final PayPalMemberships paypal=mock(PayPalMemberships.class);
    final StripePaymentController controller=new StripePaymentController(payments);
    @BeforeEach void setup() {
        ReflectionTestUtils.setField(controller,"memberships",stripe);
        ReflectionTestUtils.setField(controller,"paypalMemberships",paypal);
        when(payments.membershipSalesAllowed(owner)).thenReturn(true);
    }
    @Test void paypalAnnualWorksIndependentlyOfStripeAnnualPricingAndKeepsMonthlyChannelsSeparate() {
        when(stripe.status(owner,true)).thenReturn(Map.of("available",true,"annualAvailable",false,
            "annualPricing",Map.of("ready",false,"needsCheck",false,"reason","SALES_DISABLED"),
            "paymentMethods",List.of(Map.of("id","card","enabled",true)),"annualPaymentMethods",List.of()));
        when(paypal.status(owner)).thenReturn(Map.of("available",false,"annualAvailable",true));
        var result=controller.membership(owner);
        assertEquals(true,result.get("available"));assertEquals(true,result.get("annualAvailable"));
        assertEquals(List.of(Map.of("id","card","enabled",false),Map.of("id","apple_pay","enabled",false),Map.of("id","paypal","enabled",true)),result.get("annualPaymentMethods"));
        assertEquals(StripeMemberships.plans(true),result.get("annualPlans"));
        assertEquals("stripe",result.get("provider"));
    }
    @Test void selectedPaypalAnnualRetainsItsOwnerStateAndCatalogWhenAllNewPurchasesAreClosed() {
        when(stripe.status(owner,true)).thenReturn(Map.of("available",false,"annualAvailable",false));
        when(paypal.status(owner)).thenReturn(Map.of("available",false,"annualAvailable",false,"plan","standard-annual",
            "status","open","pendingCheckoutId","original","paymentMethod","paypal"));
        var result=controller.membership(owner);
        assertEquals("paypal",result.get("provider"));assertEquals("standard-annual",result.get("plan"));
        assertEquals("original",result.get("pendingCheckoutId"));assertEquals(false,result.get("annualAvailable"));
        assertEquals(StripeMemberships.plans(true),result.get("annualPlans"));
    }
    @Test void stripeAnnualAndPaypalMonthlyContinueToHaveIndependentGates() {
        when(stripe.status(owner,true)).thenReturn(Map.of("available",false,"annualAvailable",true,
            "annualPaymentMethods",List.of(Map.of("id","card","enabled",true),Map.of("id","apple_pay","enabled",true))));
        when(paypal.status(owner)).thenReturn(Map.of("available",true,"annualAvailable",false));
        var result=controller.membership(owner);
        assertEquals(true,result.get("available"));assertEquals(true,result.get("annualAvailable"));
        assertEquals(List.of(Map.of("id","card","enabled",true),Map.of("id","apple_pay","enabled",true),Map.of("id","paypal","enabled",false)),result.get("annualPaymentMethods"));
    }
    @Test void aPendingPaypalOrderDoesNotHideStripePricingChecks() {
        var readiness=Map.of("ready",false,"needsCheck",true,"reason","PRICING_UNCONFIRMED");
        when(stripe.status(owner,true)).thenReturn(Map.of("available",false,"annualAvailable",false,"pricing",readiness,"annualPricing",readiness));
        when(paypal.status(owner)).thenReturn(Map.of("available",true,"status","cancel_requested","pendingCheckoutId","old"));
        var result=controller.membership(owner);
        assertEquals("paypal",result.get("provider"));assertEquals("old",result.get("pendingCheckoutId"));
        assertEquals(readiness,result.get("pricing"));assertEquals(readiness,result.get("annualPricing"));
    }
}
