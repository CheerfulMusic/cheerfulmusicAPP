package com.qingfeng.music.server.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withCreatedEntity;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AirwallexWeChatH5GatewayTest {
    private static final String ORDER = "1b258880-9bc6-4d94-8c83-f5e2198a5066";
    private static final String ACCOUNT = "account-test";
    private static final String INTENT = "int_expected";
    private static final String ATTEMPT = "att_expected";
    private static final String REDIRECT = "https://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123";
    private static final long AMOUNT = 1234;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void createsConfirmsAndCancelsWithDistinctStableRequestIdentifiers() {
        List<Call> calls = new ArrayList<>();
        AirwallexWeChatH5Gateway gateway = new AirwallexWeChatH5Gateway(false, ACCOUNT, (method, path, body) -> {
            calls.add(new Call(method, path, body));
            if (path.endsWith("/confirm")) {
                return intent("REQUIRES_CUSTOMER_ACTION", redirectAction("GET", REDIRECT));
            }
            return intent(path.endsWith("/cancel") ? "CANCELLED" : "REQUIRES_PAYMENT_METHOD", "");
        });
        String returnUrl = "https://cheerfulmusic.com/payments/return?orderId=" + ORDER;

        assertEquals("sandbox", gateway.environment());
        assertEquals(ACCOUNT, gateway.accountId());
        assertEquals(INTENT, gateway.create(ORDER, AMOUNT, returnUrl).id());
        gateway.create(ORDER, AMOUNT, returnUrl);
        assertEquals(REDIRECT, gateway.confirm(INTENT, ORDER, AMOUNT).redirectUrl());
        gateway.confirm(INTENT, ORDER, AMOUNT);
        assertEquals(AirwallexWeChatH5Gateway.State.CANCELLED, gateway.cancel(INTENT, ORDER, AMOUNT).state());
        gateway.cancel(INTENT, ORDER, AMOUNT);

        assertEquals(List.of(calls.get(0), calls.get(2), calls.get(4)), List.of(calls.get(1), calls.get(3), calls.get(5)));
        assertEquals(new Call(HttpMethod.POST, "/api/v1/pa/payment_intents/create", Map.of(
                "request_id", ORDER, "amount", new BigDecimal("12.34"), "currency", "CNY",
                "merchant_order_id", ORDER, "return_url", returnUrl)), calls.get(0));
        Call confirmation = calls.get(2);
        assertEquals(HttpMethod.POST, confirmation.method());
        assertEquals("/api/v1/pa/payment_intents/" + INTENT + "/confirm", confirmation.path());
        assertEquals(Map.of("type", "wechatpay", "wechatpay", Map.of("flow", "mobile_web")), confirmation.body().get("payment_method"));
        String confirmRequestId = (String) confirmation.body().get("request_id");
        String cancelRequestId = (String) calls.get(4).body().get("request_id");
        assertEquals(4, UUID.fromString(confirmRequestId).version());
        assertEquals(4, UUID.fromString(cancelRequestId).version());
        assertNotEquals(ORDER, confirmRequestId);
        assertNotEquals(ORDER, cancelRequestId);
        assertNotEquals(confirmRequestId, cancelRequestId);
    }

    @Test
    void acceptsOnlyDocumentedWechatRedirect() {
        assertTrue(AirwallexWeChatH5Gateway.trustedRedirect(REDIRECT));
        for (String unsafe : List.of(
                "http://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123",
                "https://wx.tenpay.com.malicious.test/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123",
                "https://wx.tenpay.com@malicious.test/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123",
                "https://user@wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123",
                "https://wx.tenpay.com:8443/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=wx123",
                "https://wx.tenpay.com/cgi-bin/mmpayweb-bin/%63heckmweb?prepay_id=wx123",
                "https://wx.tenpay.com/other?prepay_id=wx123",
                "https://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb",
                REDIRECT + "#fragment",
                "weixin://wxpay/bizpayurl?pr=wx123")) {
            assertFalse(AirwallexWeChatH5Gateway.trustedRedirect(unsafe), unsafe);
            assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                    () -> gateway(intent("REQUIRES_CUSTOMER_ACTION", redirectAction("GET", unsafe))).confirm(INTENT, ORDER, AMOUNT));
        }
        assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                () -> gateway(intent("REQUIRES_CUSTOMER_ACTION", redirectAction("POST", REDIRECT))).confirm(INTENT, ORDER, AMOUNT));
        assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                () -> gateway(intent("REQUIRES_CUSTOMER_ACTION", "")).confirm(INTENT, ORDER, AMOUNT));
        assertNull(gateway(intent("REQUIRES_CUSTOMER_ACTION", "")).retrieve(INTENT, ORDER, AMOUNT).redirectUrl());
    }

    @Test
    void checksMerchantIntentAndExactCny() {
        for (String extra : List.of(
                ",\"connected_account_id\":\"other\"",
                ",\"account_id\":\"other\"",
                ",\"connected_account_id\":123")) {
            assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                    () -> gateway(intent("REQUIRES_PAYMENT_METHOD", extra)).retrieve(INTENT, ORDER, AMOUNT));
        }
        String remote = intent("REQUIRES_PAYMENT_METHOD", ",\"connected_account_id\":\"" + ACCOUNT + "\"").toString();
        for (String changed : List.of(
                remote.replace(INTENT, "int_other"),
                remote.replace(ORDER, UUID.randomUUID().toString()),
                remote.replace("\"CNY\"", "\"USD\""),
                remote.replace("12.34", "12.34001"),
                remote.replace("12.34", "\"12.34\""),
                remote.replace("REQUIRES_PAYMENT_METHOD", "UNKNOWN"))) {
            assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                    () -> gateway(JSON.readTree(changed)).retrieve(INTENT, ORDER, AMOUNT));
        }
        assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                () -> gateway(JSON.readTree(remote)).retrieve("../other", ORDER, AMOUNT));
        assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                () -> gateway(JSON.readTree(remote)).create(ORDER, AMOUNT, "https://user@cheerfulmusic.com/"));
        assertEquals(AirwallexWeChatH5Gateway.State.REQUIRES_PAYMENT_METHOD,
                gateway(JSON.readTree(remote)).retrieve(INTENT, ORDER, AMOUNT).state());
        assertFalse(new AirwallexWeChatH5Gateway(true, "client", "", ACCOUNT).configured());
    }

    @Test
    void provesWechatH5CaptureFromLinkedAttemptAlongsideIntent() {
        JsonNode remote = intent("SUCCEEDED", capture("wechatpay", "mobile_web", "CAPTURE_REQUESTED", 12.34));
        AirwallexWeChatH5Gateway.Snapshot snapshot = gateway(remote).retrieve(INTENT, ORDER, AMOUNT);
        assertEquals(AirwallexWeChatH5Gateway.State.SUCCEEDED, snapshot.state());
        assertEquals(ATTEMPT, snapshot.attemptId());
        assertEquals(AMOUNT, snapshot.amountMinor());
        String capture = remote.toString();

        for (JsonNode invalid : List.of(
                intent("SUCCEEDED", ""),
                intent("SUCCEEDED", capture("wechatpay", "qrcode", "PAID", 12.34)),
                intent("SUCCEEDED", capture("card", "mobile_web", "PAID", 12.34)),
                intent("SUCCEEDED", capture("wechatpay", "mobile_web", "AUTHORIZED", 12.34)),
                intent("SUCCEEDED", capture("wechatpay", "mobile_web", "SETTLED", 12.33)),
                JSON.readTree(capture.replace("\"payment_intent_id\":\"" + INTENT, "\"payment_intent_id\":\"int_other")),
                JSON.readTree(capture.replace("\"captured_amount\":12.34", "\"captured_amount\":0")))) {
            assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                    () -> gateway(invalid).retrieve(INTENT, ORDER, AMOUNT));
        }
    }

    @Test
    void provesOnlySettledRefundsAcrossPagesAndValidatesTheirLinkage() {
        List<String> paths = new ArrayList<>();
        AirwallexWeChatH5Gateway gateway = new AirwallexWeChatH5Gateway(true, ACCOUNT, (method, path, body) -> {
            assertEquals(HttpMethod.GET, method);
            paths.add(path);
            if (path.endsWith(INTENT)) {
                return intent("SUCCEEDED", capture("wechatpay", "mobile_web", "SETTLED", 12.34));
            }
            return path.contains("page_num=0")
                    ? refundPage(true, refund("rfd_pending", "ACCEPTED", 12.34), refund("rfd_first", "SETTLED", 0.34))
                    : refundPage(false, refund("rfd_second", "SETTLED", 12));
        });

        AirwallexWeChatH5Gateway.Snapshot paid = gateway.retrieve(INTENT, ORDER, AMOUNT);
        assertEquals("live", gateway.environment());
        assertEquals(List.of(new AirwallexWeChatH5Gateway.Refund("rfd_first", 34),
                new AirwallexWeChatH5Gateway.Refund("rfd_second", 1200)), gateway.refunds(paid));
        assertEquals(List.of(
                "/api/v1/pa/payment_intents/" + INTENT,
                "/api/v1/pa/refunds?payment_intent_id=" + INTENT + "&payment_attempt_id=" + ATTEMPT + "&page_num=0&page_size=100",
                "/api/v1/pa/refunds?payment_intent_id=" + INTENT + "&payment_attempt_id=" + ATTEMPT + "&page_num=1&page_size=100"), paths);

        String matching = refund("rfd_matching", "SETTLED", 12.34);
        for (JsonNode invalid : List.of(
                refundPage(false, matching.replace(ATTEMPT, "att_other")),
                refundPage(false, matching.replace(INTENT, "int_other")),
                refundPage(false, matching.replace("\"CNY\"", "\"USD\"")),
                refundPage(false, matching, matching),
                refundPage(false, matching, refund("rfd_excess", "SETTLED", 0.01)),
                refundPage(false, refund("rfd_fractional", "SETTLED", 0.001)),
                refundPage(true),
                JSON.readTree("{\"items\":[]}"))) {
            assertThrows(AirwallexWeChatH5Gateway.ProviderException.class, () -> gateway(invalid).refunds(paid));
        }
    }

    @Test
    void scopesAndRefreshesAuthenticationAndReadsAmountsExactly() {
        String base = "https://airwallex.test";
        RestClient.Builder builder = RestClient.builder().baseUrl(base);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        var transport = new AirwallexWeChatH5Gateway.ScopedTransport(builder, "client-test", "key-test", ACCOUNT);
        var gateway = new AirwallexWeChatH5Gateway(false, ACCOUNT, transport);
        String expiry = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC)
                .format(Instant.now().plusSeconds(300));
        String valid = intent("REQUIRES_PAYMENT_METHOD", "").toString();

        expectLogin(server, base, expiry, "first-access");
        server.expect(requestTo(base + "/api/v1/pa/payment_intents/" + INTENT))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer first-access"))
                .andRespond(withSuccess(valid, MediaType.APPLICATION_JSON));
        server.expect(requestTo(base + "/api/v1/pa/payment_intents/" + INTENT))
                .andExpect(header("Authorization", "Bearer first-access"))
                .andRespond(withUnauthorizedRequest().body("first-access secret upstream body"));
        expectLogin(server, base, expiry, "second-access");
        server.expect(requestTo(base + "/api/v1/pa/payment_intents/" + INTENT))
                .andExpect(header("Authorization", "Bearer second-access"))
                .andRespond(withSuccess(valid.replace("12.34", "12.34000000000000001"), MediaType.APPLICATION_JSON));

        assertEquals(INTENT, gateway.retrieve(INTENT, ORDER, AMOUNT).id());
        var forbidden = assertThrows(AirwallexWeChatH5Gateway.ProviderException.class,
                () -> gateway.retrieve(INTENT, ORDER, AMOUNT));
        assertEquals("Airwallex request failed (HTTP 401)", forbidden.getMessage());
        assertNull(forbidden.getCause());
        assertThrows(AirwallexWeChatH5Gateway.ProviderException.class, () -> gateway.retrieve(INTENT, ORDER, AMOUNT));
        server.verify();
    }

    private static void expectLogin(MockRestServiceServer server, String base, String expiry, String token) {
        server.expect(requestTo(base + "/api/v1/authentication/login"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-client-id", "client-test"))
                .andExpect(header("x-api-key", "key-test"))
                .andExpect(header("x-login-as", ACCOUNT))
                .andRespond(withCreatedEntity(URI.create(base + "/access-token")).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"token\":\"" + token + "\",\"expires_at\":\"" + expiry + "\"}"));
    }

    private static JsonNode intent(String status, String extraFields) {
        return JSON.readTree("""
                {"id":"%s","merchant_order_id":"%s","amount":12.34,"currency":"CNY","status":"%s"%s}
                """.formatted(INTENT, ORDER, status, extraFields));
    }

    private static String redirectAction(String method, String url) {
        return ",\"next_action\":{\"type\":\"redirect\",\"method\":\"" + method + "\",\"url\":\"" + url + "\"}";
    }

    private static String capture(String method, String flow, String state, double amount) {
        return """
                ,"captured_amount":12.34,"latest_payment_attempt":{"id":"%s","payment_intent_id":"%s","currency":"CNY",
                "captured_amount":%s,"status":"%s","payment_method":{"type":"%s","wechatpay":{"flow":"%s"}}}
                """.formatted(ATTEMPT, INTENT, amount, state, method, flow);
    }

    private static JsonNode refundPage(boolean hasMore, String... items) {
        return JSON.readTree("{\"has_more\":" + hasMore + ",\"items\":[" + String.join(",", items) + "]}");
    }

    private static String refund(String id, String status, double amount) {
        return """
                {"id":"%s","payment_intent_id":"%s","payment_attempt_id":"%s","currency":"CNY","status":"%s","amount":%s}
                """.formatted(id, INTENT, ATTEMPT, status, amount);
    }

    private static AirwallexWeChatH5Gateway gateway(JsonNode response) {
        return new AirwallexWeChatH5Gateway(false, ACCOUNT, (method, path, body) -> response);
    }

    private record Call(HttpMethod method, String path, Map<String, ?> body) {}
}
