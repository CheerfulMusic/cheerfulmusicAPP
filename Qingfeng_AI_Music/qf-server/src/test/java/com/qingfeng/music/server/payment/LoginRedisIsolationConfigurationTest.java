package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.config.LoginTrafficConfiguration;
import com.qingfeng.music.server.security.*;
import com.qingfeng.music.server.web.publicapi.NativeAuthController;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Real production security assembly and Stripe HMAC boundary; no external services or database. */
class LoginRedisIsolationConfigurationTest {
    private static final String SECRET = "whsec_ha_synthetic_only";
    private static final Cookie SESSION = new Cookie("QF_SESSION", "fixture-session");
    private static final String APP = "/api/app/ha-fixture";
    private static final String CODE = "/api/public/auth/native/code";
    private static final String WEBHOOK = "/api/public/stripe/webhook";

    @TestConfiguration(proxyBeanMethods = false) @EnableWebMvc @EnableWebSecurity
    @Import({WebSecurityConfiguration.class, LoginTrafficConfiguration.class, NativeAuthController.class,
            StripePaymentController.class, Probe.class})
    static class Fixture {
        @Bean StringRedisTemplate redis() {
            return mock(StringRedisTemplate.class, invocation -> {
                if (invocation.getMethod().getName().equals("execute"))
                    throw new RedisConnectionFailureException("synthetic Redis offline");
                return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
            });
        }
        @Bean IdentityApi identity() {
            var identity = mock(IdentityApi.class);
            when(identity.resolve(nullable(String.class))).thenAnswer(call ->
                    "fixture-session".equals(call.getArgument(0)) ? Optional.of("fixture-owner") : Optional.empty());
            return identity;
        }
        @Bean CreatorSessionFilter sessions(IdentityApi identity) { return new CreatorSessionFilter(identity); }
        @Bean LogtoIdentityService logtoIdentities() { return mock(LogtoIdentityService.class); }
        @Bean LogtoNativeClient nativeClient() { return mock(LogtoNativeClient.class); }
        @Bean SmsDestinationPolicy destinations() { return mock(SmsDestinationPolicy.class); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean StripeCheckoutGateway gateway(ObjectMapper json) { return spy(new StripeCheckoutGateway(json)); }
        @Bean StripeMemberships memberships() { return mock(StripeMemberships.class); }
        @Bean CreditsLedger credits() { return mock(CreditsLedger.class); }
        @Bean StripePaymentService payments(StripeCheckoutGateway gateway, ObjectMapper json, CreditsLedger credits,
                                          org.springframework.core.env.Environment environment) {
            return new StripePaymentService(mock(JdbcTemplate.class), mock(TransactionTemplate.class), credits,
                    new PaymentCatalog(environment), gateway, json, mock(PaymentInbox.class), environment);
        }
    }

    @RestController static class Probe {
        @GetMapping("/api/public/csrf") String csrf(CsrfToken token) { return token.getToken(); }
        @GetMapping(APP) String read(@AuthenticationPrincipal CreatorPrincipal creator) { return creator.id(); }
        @PostMapping(APP) String write(@AuthenticationPrincipal CreatorPrincipal creator) { return creator.id(); }
        @GetMapping({"/actuator/health/traffic", "/actuator/health/loginState"})
        Map<String,String> healthRoute() { return Map.of("status", "UP"); }
    }

    private static AnnotationConfigWebApplicationContext start(Boolean sharedHttpGate) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles("test");
        TestPropertyValues.of("qingfeng.redis.enabled=true", "qingfeng.auth.shared-state-enabled=true",
                "qingfeng.auth.state-encryption-key=" + Base64.getEncoder().encodeToString(new byte[32]),
                "qingfeng.auth.logto.issuer=https://auth.cheerfulmusic.com/oidc", "qingfeng.auth.logto.email-enabled=true",
                "qingfeng.stripe.enabled=true", "qingfeng.stripe.environment=sandbox", "qingfeng.stripe.api-key=sk_test_ha_fixture",
                "qingfeng.stripe.account-id=acct_HAFixture123", "qingfeng.stripe.webhook-secret=" + SECRET).applyTo(context);
        if (sharedHttpGate != null)
            TestPropertyValues.of("qingfeng.redis.api-rate-limit-enabled=" + sharedHttpGate).applyTo(context);
        context.register(Fixture.class);
        context.refresh();
        clearInvocations(context.getBean(StringRedisTemplate.class));
        return context;
    }

    private static MockMvc mvc(AnnotationConfigWebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static String signature(byte[] body) throws Exception {
        long now = Instant.now().getEpochSecond();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "t=" + now + ",v1=" + HexFormat.of().formatHex(mac.doFinal((now + "." + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));
    }

    @Test void explicitlyLocalHttpGatePreservesExistingSessionsAndCsrfWhileRedisIsOffline() throws Exception {
        try (var context = start(false)) {
            var mvc = mvc(context);
            var existing = mvc.perform(get(APP).servletPath(APP).cookie(SESSION)).andReturn().getResponse();
            assertEquals(200, existing.getStatus());
            assertEquals("fixture-owner", existing.getContentAsString());
            assertEquals(401, mvc.perform(get(APP).servletPath(APP)).andReturn().getResponse().getStatus());
            assertEquals(403, mvc.perform(post(APP).servletPath(APP).cookie(SESSION)).andReturn().getResponse().getStatus());
            verifyNoInteractions(context.getBean(StringRedisTemplate.class));
        }
    }

    @Test void localHttpGateDoesNotTurnASharedLoginFailureIntoLocalStateOrSendAnotherCode() throws Exception {
        try (var context = start(false)) {
            var mvc = mvc(context);
            var csrf = mvc.perform(get("/api/public/csrf").servletPath("/api/public/csrf")).andReturn().getResponse();
            var failed = mvc.perform(post(CODE).servletPath(CODE).cookie(SESSION, csrf.getCookie("XSRF-TOKEN"))
                    .header("X-XSRF-TOKEN", csrf.getContentAsString()).contentType("application/json")
                    .content("{\"channel\":\"email\",\"identifier\":\"fixture@example.test\",\"purpose\":\"sign-in\"}"))
                    .andReturn().getResponse();
            assertEquals(503, failed.getStatus());
            assertTrue(failed.getContentAsString().contains("LOGIN_UNAVAILABLE"));
            verifyNoInteractions(context.getBean(LogtoNativeClient.class));
            assertEquals(200, mvc.perform(get(APP).servletPath(APP).cookie(SESSION)).andReturn().getResponse().getStatus());
        }
    }

    @Test void localHttpGateStillReachesTheActualStripeSignatureAndSettlementReadinessBoundaries() throws Exception {
        try (var context = start(false)) {
            var mvc = mvc(context);
            byte[] body = "{\"id\":\"evt_HAFixture123\",\"object\":\"event\",\"type\":\"charge.refunded\",\"livemode\":false,\"data\":{\"object\":{\"id\":\"ch_HAFixture123\"}}}".getBytes(StandardCharsets.UTF_8);
            String signed = signature(body);
            var invalid = mvc.perform(post(WEBHOOK).servletPath(WEBHOOK).header("Stripe-Signature", "invalid")
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertEquals(401, invalid.getStatus(), "Redis outage must not bypass webhook verification");
            var verified = mvc.perform(post(WEBHOOK).servletPath(WEBHOOK).header("Stripe-Signature", signed)
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertEquals(503, verified.getStatus());
            assertEquals("Stripe webhook settlement is not ready", verified.getErrorMessage());
            verify(context.getBean(StripeCheckoutGateway.class)).verifyWebhook(body, signed);
            verifyNoInteractions(context.getBean(StringRedisTemplate.class));
        }
    }

    @Test void explicitlySharedHttpGateRetainsTheFailClosedContract() throws Exception {
        assertSharedGateBlocks(true);
    }

    @Test void omittingTheHttpGateFlagDoesNotSilentlyChangeItsExistingDefault() throws Exception {
        assertSharedGateBlocks(null);
    }

    @Test void securityOpensOnlyTheTwoExactReadOnlyGroupPaths() throws Exception {
        try (var context = start(false)) {
            var mvc = mvc(context);
            for (String path : List.of("/actuator/health/traffic", "/actuator/health/loginState")) {
                assertEquals(200, mvc.perform(get(path).servletPath(path)).andReturn().getResponse().getStatus());
                assertEquals(200, mvc.perform(head(path).servletPath(path)).andReturn().getResponse().getStatus());
            }
            for (String path : List.of("/actuator/env", "/actuator/beans", "/actuator/health/traffic/db",
                    "/actuator/health/loginState/redis", "/actuator/health/traffic-required-db")) {
                assertEquals(403, mvc.perform(get(path).servletPath(path)).andReturn().getResponse().getStatus());
            }
            var csrf = mvc.perform(get("/api/public/csrf").servletPath("/api/public/csrf")).andReturn().getResponse();
            for (String path : List.of("/actuator/health/traffic", "/actuator/health/loginState")) {
                assertEquals(403, mvc.perform(post(path).servletPath(path).cookie(csrf.getCookie("XSRF-TOKEN"))
                        .header("X-XSRF-TOKEN", csrf.getContentAsString())).andReturn().getResponse().getStatus());
            }
        }
    }

    private static void assertSharedGateBlocks(Boolean flag) throws Exception {
        try (var context = start(flag)) {
            var mvc = mvc(context);
            var existing = mvc.perform(get(APP).servletPath(APP).cookie(SESSION)).andReturn().getResponse();
            assertEquals(503, existing.getStatus());
            assertEquals("no-store", existing.getHeader("Cache-Control"));
            assertTrue(existing.getContentAsString().contains("RATE_LIMIT_UNAVAILABLE"));
            byte[] body = "{\"id\":\"evt_HAFixture123\",\"object\":\"event\",\"type\":\"charge.refunded\",\"livemode\":false,\"data\":{\"object\":{\"id\":\"ch_HAFixture123\"}}}".getBytes(StandardCharsets.UTF_8);
            var invalid = mvc.perform(post(WEBHOOK).servletPath(WEBHOOK).header("Stripe-Signature", "fixture")
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertEquals(401, invalid.getStatus(), "Invalid callbacks are rejected before Redis admission");
            String signed = signature(body);
            var verified = mvc.perform(post(WEBHOOK).servletPath(WEBHOOK).header("Stripe-Signature", signed)
                    .contentType("application/json").content(body)).andReturn().getResponse();
            assertEquals(503, verified.getStatus());
            assertEquals("30", verified.getHeader("Retry-After"));
            assertEquals("no-store", verified.getHeader("Cache-Control"));
            assertEquals("Payment callback admission unavailable", verified.getErrorMessage());
            verify(context.getBean(StripeCheckoutGateway.class)).verifyWebhook(body, signed);
        }
    }
}
