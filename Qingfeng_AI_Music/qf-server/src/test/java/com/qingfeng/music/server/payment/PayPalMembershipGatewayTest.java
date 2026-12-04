package com.qingfeng.music.server.payment;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class PayPalMembershipGatewayTest {
    @Test void controlledPurchasesReturnToTheirOwnAttemptAndUseContinueRatherThanAutomaticActivation() {
        var json=new ObjectMapper();String reference="12345678-1234-4234-8234-123456789abc";
        var gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"merchant","webhook",(method,path,headers,body)->{
            assertEquals("POST",method);assertEquals("/v1/billing/subscriptions",path);
            var payload=json.readTree(body);var context=payload.path("application_context");
            assertEquals("CONTINUE",context.path("user_action").asString());
            assertEquals("https://cheerfulmusic.com/recharge?membership=return&membership_checkout="+reference,context.path("return_url").asString());
            assertEquals("https://cheerfulmusic.com/recharge?membership=cancel&membership_checkout="+reference,context.path("cancel_url").asString());
            return json.createObjectNode().put("id","I-MEMBER");
        });
        gateway.createMembership(reference,"P-BASIC","https://cheerfulmusic.com/recharge",true);
    }
    @Test void lateSubscriptionPaymentsUseAnIdempotentNativeSaleRefundWithoutAClientSuppliedAmount() {
        var json=new ObjectMapper();var calls=new ArrayList<String>();String request=UUID.randomUUID().toString();
        var gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"merchant","webhook",(method,path,headers,body)->{
            calls.add(path);assertEquals("POST",method);assertEquals("/v1/payments/sale/SALE1/refund",path);
            assertEquals(request,headers.get("PayPal-Request-Id"));assertEquals(0,json.readTree(body).size());
            return json.createObjectNode().put("id","REFUND1");
        });
        gateway.refundMembershipSale("SALE1",request);gateway.refundMembershipSale("SALE1",request);
        assertEquals(2,calls.size());assertThrows(IllegalArgumentException.class,()->gateway.refundMembershipSale("../capture",request));
    }
    @Test void subscriptionRefundsUseNativeV1AndRejectUntrustedResourcePaths() {
        var calls=new ArrayList<String>();var json=new ObjectMapper();
        var gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"merchant","webhook",(method,path,headers,body)->{
            calls.add(method+" "+path);return json.createObjectNode().put("id","REFUND1").put("sale_id","SALE1");
        });
        assertEquals("SALE1",gateway.membershipRefund("REFUND1").path("sale_id").asString());
        assertEquals(List.of("GET /v1/payments/refund/REFUND1"),calls);
        assertThrows(IllegalArgumentException.class,()->gateway.membershipRefund("../../secrets"));
    }
    @Test void createUsesSubscriptionApiAndSavedIdempotencyKeyWithoutCreatingAnOrdersCapture() {
        var json=new ObjectMapper();var calls=new ArrayList<String>();
        var gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"merchant","webhook",(method,path,headers,body)->{
            calls.add(method+" "+path);
            assertEquals("/v1/billing/subscriptions",path);
            assertEquals("member-request",headers.get("PayPal-Request-Id"));
            var payload=json.readTree(body);
            assertEquals("P-BASIC",payload.path("plan_id").asString());assertEquals("request",payload.path("custom_id").asString());
            assertEquals("SUBSCRIBE_NOW",payload.path("application_context").path("user_action").asString());
            assertEquals("https://cheerfulmusic.com/recharge?membership=return",payload.path("application_context").path("return_url").asString());
            return json.createObjectNode().put("id","I-MEMBER");
        });
        gateway.createMembership("request","P-BASIC","https://cheerfulmusic.com/recharge");
        assertEquals(List.of("POST /v1/billing/subscriptions"),calls);
        assertThrows(IllegalArgumentException.class,()->gateway.membership("I-../../bad"));
    }
    @Test void aSuccessfulNoContentCancellationDoesNotBecomeAnUnconfirmedJsonParseFailure() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var calls=new ArrayList<String>();
        server.createContext("/",exchange->{
            calls.add(exchange.getRequestURI().getPath());
            if(exchange.getRequestURI().getPath().equals("/v1/oauth2/token")) {
                byte[] token="{\"access_token\":\"local-fixture\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,token.length);exchange.getResponseBody().write(token);
            } else exchange.sendResponseHeaders(204,-1);
            exchange.close();
        });
        server.start();
        try {
            var transport=new PayPalCheckoutGateway.HttpTransport(PayPalCheckoutGateway.Environment.SANDBOX,"local-client","local-secret");
            ReflectionTestUtils.setField(transport,"base","http://127.0.0.1:"+server.getAddress().getPort());
            var gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"merchant","webhook",transport);
            assertDoesNotThrow(()->gateway.cancelMembership("I-MEMBER"));
            assertEquals(List.of("/v1/oauth2/token","/v1/billing/subscriptions/I-MEMBER/cancel"),calls);
        } finally {server.stop(0);}
    }
}
