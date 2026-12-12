package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class PayPalCheckoutGatewayTest {
    private static final String ORDER_PATH = "/v2/checkout/orders/ORDER123";
    private static final String MISSING_ORDER = """
            {"name":"RESOURCE_NOT_FOUND","debug_id":"private-trace",
             "details":[{"issue":"INVALID_RESOURCE_ID","description":"private-message"}]}
            """;
    private final ObjectMapper json=new ObjectMapper();
    private final ArrayList<Map<String,String>> headers=new ArrayList<>();
    private String response;
    private final PayPalCheckoutGateway gateway=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"MERCHANT1","WEBHOOK1",(method,path,h,body)->{headers.add(h);return json.readTree(response);});
    @Test void renewalDefersTheFirstChargeAndPreservesTheApprovalReturnRoute() {
        var start=java.time.Instant.parse("2027-01-02T00:00:00Z");
        var scheduled=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"MERCHANT1","WEBHOOK1",(method,path,h,body)->{
            assertEquals("POST",method);
            assertEquals("/v1/billing/subscriptions",path);
            assertEquals("member-reference-123",h.get("PayPal-Request-Id"));
            var request=json.readTree(body);
            assertEquals(start.toString(),request.path("start_time").asString());
            assertEquals("CONTINUE",request.path("application_context").path("user_action").asString());
            assertEquals("https://cheerfulmusic.com/recharge?membership=return&membership_checkout=reference-123",
                request.path("application_context").path("return_url").asString());
            return json.createObjectNode();
        });
        scheduled.createMembership("reference-123","P-BASIC","https://cheerfulmusic.com/recharge",true,start);
    }
    @Test void newOrderUsesTheOrdersV2CeilingAndCaptureCanReadTheFullStoredPrecision() {
        String address="https://cheerfulmusic.com/account";
        String max="999999999999999.99";
        var sent=new ArrayList<String>();
        var large=new PayPalCheckoutGateway(PayPalCheckoutGateway.Environment.SANDBOX,"MERCHANT1","WEBHOOK1",(method,path,h,body)->{
            if(path.endsWith("/orders")) {
                sent.add(json.readTree(body).at("/purchase_units/0/amount/value").asString());
                return json.valueToTree(Map.of("id","ORDER123","links",java.util.List.of(Map.of("rel","payer-action","href","https://www.sandbox.paypal.com/checkoutnow?token=ORDER123"))));
            }
            var amount=Map.of("currency_code","USD","value","9999999999999999.99");
            var capture=Map.of("id","CAP123","status","COMPLETED","amount",amount);
            var unit=Map.of("custom_id","reference-123","amount",amount,"payee",Map.of("merchant_id","MERCHANT1"),"payments",Map.of("captures",java.util.List.of(capture)));
            return json.valueToTree(Map.of("id","ORDER123","status","COMPLETED","purchase_units",java.util.List.of(unit)));
        });
        large.create("reference-123","Credits",new BigDecimal(max),"USD",address,address);
        assertThrows(PayPalCheckoutGateway.AmountLimit.class,()->large.create("reference-123","Credits",new BigDecimal(max).add(new BigDecimal("0.01")),"USD",address,address));
        assertEquals(java.util.List.of(max),sent);
        assertEquals(new BigDecimal("9999999999999999.99"),large.retrieve("ORDER123").amount());
    }
    @Test void onlyExplicitProviderAmountIssuesAreClassifiedAsLimits() {
        for(String issue:java.util.List.of("MAX_VALUE_EXCEEDED","TRANSACTION_LIMIT_EXCEEDED","TRANSACTION_RECEIVING_LIMIT_EXCEEDED")) {
            assertTrue(PayPalCheckoutGateway.HttpTransport.amountLimit(json.writeValueAsString(Map.of("details",java.util.List.of(Map.of("issue",issue))))));
        }
        assertFalse(PayPalCheckoutGateway.HttpTransport.amountLimit(json.writeValueAsString(Map.of("details",java.util.List.of(Map.of("issue","ORDER_ALREADY_CAPTURED"))))));
        assertFalse(PayPalCheckoutGateway.HttpTransport.amountLimit("bad response"));
    }
    @Test void orderLookupPreservesOnlyTheExactInvalidResourceClassification() {
        var failure = PayPalCheckoutGateway.ProviderHttpException.fromResponse("GET", ORDER_PATH, 404, MISSING_ORDER);
        assertTrue(failure.invalidOrderResource());
        assertEquals(404, failure.status);
        assertEquals("PayPal HTTP failure", failure.getMessage());
        assertNull(failure.getCause());
        var generic = new PayPalCheckoutGateway.ProviderHttpException(404);
        assertFalse(generic.invalidOrderResource());
        for (int status : List.of(400,401,403,422,429,500,503)) {
            var other = PayPalCheckoutGateway.ProviderHttpException.fromResponse("GET", ORDER_PATH, status, MISSING_ORDER);
            assertEquals(status, other.status);
            assertFalse(other.invalidOrderResource());
        }
    }
    @Test void invalidOrUnrelatedErrorEnvelopesRetainOnlyTheHttpStatus() {
        for (String body : List.of("", "<html>private</html>", "null", "[]", "{}",
                MISSING_ORDER.replace("RESOURCE_NOT_FOUND", "INVALID_REQUEST"),
                MISSING_ORDER.replace("INVALID_RESOURCE_ID", "OTHER_ISSUE"),
                "{\"name\":\"RESOURCE_NOT_FOUND\",\"details\":{\"issue\":\"INVALID_RESOURCE_ID\"}}",
                "{\"name\":\"RESOURCE_NOT_FOUND\",\"details\":[{\"description\":\"INVALID_RESOURCE_ID\"}]}",
                "{\"name\":\"OTHER\",\n" + MISSING_ORDER.strip().substring(1),
                MISSING_ORDER + "{}", MISSING_ORDER + " ".repeat(16384))) {
            var failure = PayPalCheckoutGateway.ProviderHttpException.fromResponse("GET", ORDER_PATH, 404, body);
            assertEquals(404, failure.status);
            assertFalse(failure.invalidOrderResource());
            assertEquals("PayPal HTTP failure", failure.getMessage());
            assertNull(failure.getCause());
        }
    }
    @Test void oauthFailureDuringOrderLookupCannotBeAttributedToTheOrder() {
        var paths = new ArrayList<String>();
        var transport = new PayPalCheckoutGateway.HttpTransport(PayPalCheckoutGateway.Environment.SANDBOX,
                "client", "secret", java.time.Clock.systemUTC(), (method,path,headers,body) -> {
                    paths.add(path);
                    throw PayPalCheckoutGateway.ProviderHttpException.fromResponse(method, path, 404, MISSING_ORDER);
                });
        var failure = assertThrows(PayPalCheckoutGateway.ProviderHttpException.class,
                () -> transport.send("GET", ORDER_PATH, Map.of(), null));
        assertEquals(List.of("/v1/oauth2/token"), paths);
        assertEquals(404, failure.status);
        assertFalse(failure.invalidOrderResource());
    }
    @Test void matchingBodyOnAnotherOperationCannotIdentifyAMissingOrder() {
        for (String path : List.of("/v2/checkout/orders", ORDER_PATH + "/capture", ORDER_PATH + "?lookup=true",
                "/v2/payments/captures/CAP123", "/v1/reporting/transactions", "/v1/notifications/webhooks/HOOK123")) {
            assertFalse(PayPalCheckoutGateway.ProviderHttpException.fromResponse("GET", path, 404, MISSING_ORDER)
                    .invalidOrderResource());
        }
        assertFalse(PayPalCheckoutGateway.ProviderHttpException.fromResponse("POST", ORDER_PATH, 404, MISSING_ORDER)
                .invalidOrderResource());
    }
    @Test void createUsesStableRequestIdAndRejectsOtherHosts() {
        response="{\"id\":\"ORDER123\",\"links\":[{\"rel\":\"payer-action\",\"href\":\"https://www.sandbox.paypal.com/checkoutnow?token=ORDER123\"}]}";
        var created=gateway.create("reference-123","Credits",new BigDecimal("5.00"),"USD","https://cheerfulmusic.com/account","https://cheerfulmusic.com/account");
        assertEquals("ORDER123",created.orderId());assertEquals("reference-123",headers.get(0).get("PayPal-Request-Id"));
        assertThrows(IllegalArgumentException.class,()->gateway.create("reference-123","Credits",new BigDecimal("5.00"),"GBP","https://cheerfulmusic.com/account","https://cheerfulmusic.com/account"));
        response=response.replace("www.sandbox.paypal.com","evil.example");
        assertThrows(IllegalStateException.class,()->gateway.create("reference-123","Credits",new BigDecimal("5.00"),"USD","https://cheerfulmusic.com/account","https://cheerfulmusic.com/account"));
    }
    @Test void captureSnapshotUsesCaptureAmountAndChecksMerchantAndIdentity() {
        response="{\"id\":\"ORDER123\",\"status\":\"COMPLETED\",\"purchase_units\":[{\"custom_id\":\"our-order\",\"payee\":{\"merchant_id\":\"MERCHANT1\"},\"amount\":{\"value\":\"10.00\",\"currency_code\":\"GBP\"},\"payments\":{\"captures\":[{\"id\":\"CAP123\",\"status\":\"COMPLETED\",\"amount\":{\"value\":\"9.00\",\"currency_code\":\"USD\"}}]}}]}";
        var snapshot=gateway.capture("ORDER123","capture-123");
        assertEquals("our-order",snapshot.reference());assertEquals("MERCHANT1",snapshot.payeeId());assertEquals("COMPLETED",snapshot.captureStatus());assertEquals(new BigDecimal("9.00"),snapshot.amount());assertEquals("USD",snapshot.currency());assertEquals("capture-123",headers.get(0).get("PayPal-Request-Id"));
        response=response.replace("MERCHANT1","OTHER");assertThrows(IllegalStateException.class,()->gateway.retrieve("ORDER123"));
        response=response.replace("OTHER","MERCHANT1");assertThrows(IllegalStateException.class,()->gateway.retrieve("ORDER999"));
    }
    @Test void webhookMustBeVerifiedByPaypal() {
        var h=new PayPalCheckoutGateway.WebhookHeaders("SHA256withRSA","https://example.test/cert","id","signature","2026-11-05T00:00:00Z");
        response="{\"verification_status\":\"SUCCESS\"}";assertTrue(gateway.verifyWebhook(h,"{\"id\":\"WH-1\"}".getBytes(StandardCharsets.UTF_8)));
        response="{\"verification_status\":\"FAILURE\"}";assertFalse(gateway.verifyWebhook(h,"{}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(gateway.verifyWebhook(null,"{}".getBytes(StandardCharsets.UTF_8)));
    }
    @Test void resumeAcceptsOnlyPaypalSandboxApprovalUrl() {
        response="{\"id\":\"ORDER123\",\"status\":\"CREATED\",\"purchase_units\":[{\"custom_id\":\"our-order\",\"payee\":{\"merchant_id\":\"MERCHANT1\"},\"amount\":{\"value\":\"4.99\",\"currency_code\":\"GBP\"}}],\"links\":[{\"rel\":\"payer-action\",\"href\":\"https://www.sandbox.paypal.com/checkoutnow?token=ORDER123\"}]}";
        assertTrue(gateway.retrieveCheckout("ORDER123").approvalUrl().startsWith("https://www.sandbox.paypal.com/"));
        response=response.replace("www.sandbox.paypal.com","evil.example");
        assertThrows(IllegalStateException.class,()->gateway.retrieveCheckout("ORDER123"));
    }
}
