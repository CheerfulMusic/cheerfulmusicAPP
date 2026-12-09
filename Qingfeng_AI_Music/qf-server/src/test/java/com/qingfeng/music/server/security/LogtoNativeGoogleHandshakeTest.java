package com.qingfeng.music.server.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

import static org.junit.jupiter.api.Assertions.*;

class LogtoNativeGoogleHandshakeTest {
    private static final String CREDENTIAL="fixture.google.proof";
    private static final String BINDING="_logto_google_one_tap_credential";
    private final ConcurrentLinkedQueue<Call> calls=new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private LogtoNativeClient client;
    private String cookieValue=CREDENTIAL;
    private String location="/direct/social/google?fallback=sign-in";
    private String interaction="{\"interactionEvent\":\"SignIn\",\"userId\":\"existing-logto-user\"}";
    private int profileStatus=204;

    private record Call(String method,String path,String query,String cookie,String contentType,String body) {}

    @BeforeEach
    void start() throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",this::handle);
        server.start();
        String origin="http://127.0.0.1:"+server.getAddress().getPort();
        var registration=ClientRegistration.withRegistrationId("test")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .clientId("fixture-id").clientSecret("fixture-secret")
            .authorizationUri(origin+"/oidc/auth").tokenUri(origin+"/oidc/token")
            .issuerUri(origin+"/oidc").redirectUri("http://127.0.0.1:1234/callback").build();
        client=new LogtoNativeClient(registration, credential -> fail("No final OIDC token in this fixture"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void bindsVerifiedCredentialInTheProviderSessionWithoutAQueryOrUiRequest() {
        var flow=client.beginGoogle(CREDENTIAL);
        assertEquals("verification-fixture",client.verifyGoogle(flow,"google-connector",CREDENTIAL));

        var requests=new ArrayList<>(calls);
        assertEquals(List.of("/oidc/auth","/api/experience","/api/experience/verification/social/google-connector/verify"),
            requests.stream().map(Call::path).toList());
        var authorization=requests.get(0);
        assertEquals("POST",authorization.method());
        assertNull(authorization.query());
        assertEquals("application/x-www-form-urlencoded",authorization.contentType());
        var parameters=form(authorization.body());
        assertEquals(CREDENTIAL,parameters.get("google_one_tap_credential"));
        assertEquals("en", parameters.get("ui_locales"));
        assertEquals("S256",parameters.get("code_challenge_method"));
        assertNotEquals(parameters.get("state"),parameters.get("nonce"));
        assertTrue(requests.get(2).cookie().contains(BINDING+"="+CREDENTIAL));
        assertTrue(requests.get(2).body().contains(CREDENTIAL));
    }

    @Test
    void refusesUnexpectedProviderBindingBeforeAnyInteractionWrite() {
        cookieValue="unrelated.google.proof";
        var failure=assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.beginGoogle(CREDENTIAL));
        assertEquals(503,failure.status());
        assertEquals(List.of("/oidc/auth"),calls.stream().map(Call::path).toList());
    }

    @Test
    void refusesRedirectToAnyOtherProviderOrigin() {
        location="https://elsewhere.invalid/direct/social/google";
        assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.beginGoogle(CREDENTIAL));
        assertEquals(List.of("/oidc/auth"),calls.stream().map(Call::path).toList());
    }

    @Test void inspectsTheIdentifiedSignInAndStagesOnlyTheVerifiedSocialRecord() {
        var flow=client.beginGoogle(CREDENTIAL);
        assertEquals("existing-logto-user",client.identifiedSignInSubject(flow));
        client.stageGoogleLink(flow,"verified-google-record");
        var requests=new ArrayList<>(calls);
        assertEquals("GET",requests.get(2).method());
        assertEquals("/api/experience/interaction",requests.get(2).path());
        assertNull(requests.get(2).query());
        assertEquals("POST",requests.get(3).method());
        assertEquals("/api/experience/profile",requests.get(3).path());
        var profile=new tools.jackson.databind.ObjectMapper().readTree(requests.get(3).body());
        assertEquals("social",profile.path("type").asText());
        assertEquals("verified-google-record",profile.path("verificationId").asText());
        assertEquals(2,profile.size());
        interaction="{\"interactionEvent\":\"Register\",\"userId\":\"existing-logto-user\"}";
        assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.identifiedSignInSubject(flow));
        interaction="{\"interactionEvent\":\"SignIn\"}";
        assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.identifiedSignInSubject(flow));
        profileStatus=200;
        assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.stageGoogleLink(flow,"verified-google-record"));
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path=exchange.getRequestURI().getPath();
            var requestHeaders=exchange.getRequestHeaders();
            calls.add(new Call(exchange.getRequestMethod(),path,exchange.getRequestURI().getRawQuery(),
                requestHeaders.getFirst("Cookie"),requestHeaders.getFirst("Content-Type"),
                new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8)));
            switch (path) {
                case "/oidc/auth" -> {
                    exchange.getResponseHeaders().add("Location",location);
                    String expires=DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(10));
                    exchange.getResponseHeaders().add("Set-Cookie",BINDING+"="+cookieValue+"; Path=/; Expires="+expires);
                    exchange.sendResponseHeaders(302,-1);
                }
                case "/api/experience" -> exchange.sendResponseHeaders(204,-1);
                case "/api/experience/interaction" -> {
                    byte[] json=interaction.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,json.length);
                    exchange.getResponseBody().write(json);
                }
                case "/api/experience/profile" -> exchange.sendResponseHeaders(profileStatus,-1);
                case "/api/experience/verification/social/google-connector/verify" -> {
                    byte[] json="{\"verificationId\":\"verification-fixture\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,json.length);
                    exchange.getResponseBody().write(json);
                }
                default -> exchange.sendResponseHeaders(404,-1);
            }
        }
    }

    private static Map<String,String> form(String body) {
        return Arrays.stream(body.split("&")).map(parameter->parameter.split("=",2))
            .collect(Collectors.toMap(pair->decode(pair[0]),pair->decode(pair[1])));
    }

    private static String decode(String value) {
        return URLDecoder.decode(value,StandardCharsets.UTF_8);
    }
}
