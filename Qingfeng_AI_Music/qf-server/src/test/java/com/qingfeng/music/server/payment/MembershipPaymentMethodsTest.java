package com.qingfeng.music.server.payment;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MembershipPaymentMethodsTest {
    private JdbcTemplate db(boolean migrated) {
        var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa",""));
        db.execute("CREATE TABLE stripe_membership_checkout(id INT"+(migrated?",payment_method VARCHAR(16) DEFAULT 'card'":"")+")");
        return db;
    }
    @Test void oldSchemasRemainCardOnlyAndRejectUnapprovedWalletsBeforeProviderWrite() {
        var gateway=mock(StripeCheckoutGateway.class);
        var methods=new MembershipPaymentMethods(db(false),new MockEnvironment(),gateway);
        assertEquals("card",methods.require(null));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->methods.require("paypal")).getStatusCode().value());
        assertEquals(503,assertThrows(ResponseStatusException.class,()->methods.require("apple_pay")).getStatusCode().value());
        assertEquals(400,assertThrows(ResponseStatusException.class,()->methods.require("wechat_pay")).getStatusCode().value());
        verifyNoInteractions(gateway);
    }
    @Test void paypalNeedsExplicitRecurringApprovalAndSupportedMerchant() {
        var gateway=mock(StripeCheckoutGateway.class);
        var env=new MockEnvironment().withProperty("qingfeng.stripe.memberships.paypal-enabled","true");
        var methods=new MembershipPaymentMethods(db(true),env,gateway);
        assertThrows(ResponseStatusException.class,()->methods.require("paypal"));
        verifyNoInteractions(gateway);
        env.withProperty("qingfeng.stripe.memberships.paypal-recurring-approved","true");
        assertThrows(ResponseStatusException.class,()->methods.require("paypal"));
        when(gateway.paypalSubscriptionsSupported()).thenReturn(true);
        assertEquals("paypal",methods.require("paypal"));
        assertEquals("apple_pay",methods.require("apple_pay"));
        env.withProperty("qingfeng.stripe.payment-methods.apple-pay.enabled","false");
        assertThrows(ResponseStatusException.class,()->methods.require("apple_pay"));
    }
    @Test void checkoutUsesOnlyTheSelectedMethodAndRejectsUnsupportedPaypalCountries() {
        var json=new ObjectMapper();var sent=new java.util.ArrayList<java.util.Map<String,String>>();
        var gateway=new StripeCheckoutGateway(json,(method,path,fields)->{
            if("/account".equals(path))return json.createObjectNode().put("id","acct_offline12345678").put("country","GB");
            if("/prices/price_Basic".equals(path))return json.createObjectNode().put("tax_behavior","exclusive");
            assertEquals("/checkout/sessions",path);sent.add(fields);return json.createObjectNode();
        },"acct_offline12345678","whsec_offline");
        gateway.membershipCheckout("attempt","price_Basic",1234,"paypal");
        gateway.membershipCheckout("attempt2","price_Basic",1234,"apple_pay");
        assertEquals("subscription",sent.get(0).get("mode"));
        assertEquals("paypal",sent.get(0).get("payment_method_types[0]"));
        assertEquals("card",sent.get(1).get("payment_method_types[0]"));
        assertEquals("apple_pay",sent.get(1).get("metadata[qf_payment_method]"));
        assertFalse(sent.get(0).containsKey("automatic_tax[enabled]"));
        var us=new StripeCheckoutGateway(json,(method,path,fields)->{
            assertEquals("/account",path);return json.createObjectNode().put("id","acct_offline12345678").put("country","US");
        },"acct_offline12345678","whsec_offline");
        assertThrows(ResponseStatusException.class,()->us.membershipCheckout("attempt","price_Basic",1234,"paypal"));
    }

    @Test void inclusiveCheckoutEnablesTaxWithoutAddingToThePriceOrConvertingUsd() {
        var json=new ObjectMapper();var sent=new java.util.ArrayList<java.util.Map<String,String>>();
        var gateway=new StripeCheckoutGateway(json,(method,path,fields)->{
            if("/account".equals(path))return json.createObjectNode().put("id","acct_offline12345678").put("country","GB");
            if("/prices/price_Inclusive".equals(path)) {
                var price=json.createObjectNode().put("tax_behavior","inclusive");
                price.putObject("metadata").put("qf_tax_policy",MembershipPricing.POLICY);return price;
            }
            assertEquals("/checkout/sessions",path);sent.add(fields);return json.createObjectNode();
        },"acct_offline12345678","whsec_offline");
        gateway.frozenCheckout(StripeCheckoutRequests.MEMBERSHIP,"new-attempt",gateway.membershipRequest("new-attempt","price_Inclusive",1234,"card"));
        assertEquals("true",sent.get(0).get("automatic_tax[enabled]"));
        assertEquals("false",sent.get(0).get("adaptive_pricing[enabled]"));
        assertEquals("price_Inclusive",sent.get(0).get("line_items[0][price]"));
        assertEquals(MembershipPricing.POLICY,sent.get(0).get("metadata[qf_tax_policy]"));
    }
}
