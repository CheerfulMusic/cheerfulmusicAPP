package com.qingfeng.music.server.operations;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import tools.jackson.databind.ObjectMapper;

/** A loopback identity provider for browser previews and end-to-end tests. Only test classes contain it. */
@TestConfiguration(proxyBeanMethods = false)
public class OperationsPreviewFixture {
    static final String STAFF_ID = "7ab10530-0b8c-4d7a-b2db-351505153934";

    public static void grantChannelManagement(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO distribution_channel_staff (staff_id) VALUES (?)", STAFF_ID);
    }

    @Bean(destroyMethod = "close")
    PreviewIdentity operationsPreviewIdentity(DataSource source) throws SQLException, IOException, JOSEException {
        try (var connection = source.getConnection()) {
            if (!connection.getMetaData().getURL().startsWith("jdbc:h2:mem:"))
                throw new IllegalStateException("The operations preview requires an isolated H2 memory database.");
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V2__carousel_banner_images.sql"),
                new ClassPathResource("db/operations/V3__uploaded_tracks.sql"),
                new ClassPathResource("db/operations/V4__summit_playlist.sql"),
                new ClassPathResource("db/operations/V5__song_metric_adjustments.sql"),
                new ClassPathResource("db/operations/V6__uploaded_track_library.sql"),
                new ClassPathResource("db/operations/V7__employee_rbac.sql")).execute(source);
        var identity = new PreviewIdentity();
        try {
            new JdbcTemplate(source).update("""
                    INSERT INTO ops_staff (id, identity_key, display_name, can_edit, can_publish,
                        can_view_payments, can_review_distribution)
                    VALUES (?,?,?,TRUE,TRUE,TRUE,TRUE)
                    """, STAFF_ID, OpsStaff.identityKey(identity.issuer(), PreviewIdentity.SUBJECT), "演示运营员工");
            return identity;
        } catch (RuntimeException error) {
            identity.close();
            throw error;
        }
    }

    @Bean
    ClientRegistrationRepository previewEmployees(PreviewIdentity provider) {
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("operations")
                .clientId(PreviewIdentity.CLIENT).clientSecret(provider.secret)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/api/admin/auth/callback/{registrationId}").scope("openid")
                .authorizationUri(provider.issuer() + "/authorize").tokenUri(provider.issuer() + "/token")
                .jwkSetUri(provider.issuer() + "/jwks").issuerUri(provider.issuer())
                .userNameAttributeName("sub").clientName("Loopback Preview Staff").build());
    }

    static final class PreviewIdentity implements AutoCloseable {
        static final String CLIENT = "operations-preview";
        static final String SUBJECT = "preview-employee";
        static final String RESTRICTED = "preview-restricted-employee";
        private final String secret = UUID.randomUUID().toString();
        private final RSAKey key = new RSAKeyGenerator(2048).keyID("operations-preview").generate();
        private final ObjectMapper json = new ObjectMapper();
        private final Map<String, Grant> grants = new ConcurrentHashMap<>();
        private final HttpServer server;
        private record Grant(String redirect, String nonce, Instant expiresAt, String subject) {}

        PreviewIdentity() throws IOException, JOSEException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/authorize", this::authorize);
            server.createContext("/token", this::token);
            server.createContext("/jwks", request -> reply(request, 200, new JWKSet(key.toPublicJWK()).toJSONObject()));
            server.start();
        }

        String issuer() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        private void authorize(HttpExchange request) throws IOException {
            try (request) {
                var query = parameters(request.getRequestURI().getRawQuery());
                var redirect = URI.create(query.getOrDefault("redirect_uri", ""));
                var state = query.getOrDefault("state", "");
                var nonce = query.getOrDefault("nonce", "");
                if (!"GET".equals(request.getRequestMethod()) || !CLIENT.equals(query.get("client_id"))
                        || !"code".equals(query.get("response_type")) || state.isBlank() || nonce.isBlank()
                        || !"http".equals(redirect.getScheme()) || !"127.0.0.1".equals(redirect.getHost())
                        || redirect.getPort() < 1 || redirect.getUserInfo() != null || redirect.getQuery() != null
                        || redirect.getFragment() != null
                        || !"/api/admin/auth/callback/operations".equals(redirect.getPath())) {
                    request.sendResponseHeaders(400, -1);
                    return;
                }
                var now = Instant.now();
                grants.values().removeIf(grant -> !grant.expiresAt().isAfter(now));
                String code = UUID.randomUUID().toString();
                String subject = "restricted".equals(request.getRequestHeaders().getFirst("X-QF-Preview-Identity"))
                        ? RESTRICTED : SUBJECT;
                grants.put(code, new Grant(redirect.toString(), nonce, now.plusSeconds(60), subject));
                request.getResponseHeaders().set("Location", redirect + "?code=" + code + "&state="
                        + URLEncoder.encode(state, StandardCharsets.UTF_8));
                request.sendResponseHeaders(302, -1);
            }
        }

        private void token(HttpExchange request) throws IOException {
            try (request) {
                String auth = "Basic " + Base64.getEncoder().encodeToString((CLIENT + ":" + secret).getBytes(StandardCharsets.UTF_8));
                if (!"POST".equals(request.getRequestMethod()) || !auth.equals(request.getRequestHeaders().getFirst("Authorization"))) {
                    reply(request, 401, Map.of("error", "invalid_client"));
                    return;
                }
                var form = parameters(new String(request.getRequestBody().readNBytes(16_384), StandardCharsets.UTF_8));
                var grant = grants.remove(form.getOrDefault("code", ""));
                var now = Instant.now();
                if (!"authorization_code".equals(form.get("grant_type")) || grant == null
                        || !grant.expiresAt().isAfter(now) || !grant.redirect().equals(form.get("redirect_uri"))) {
                    reply(request, 400, Map.of("error", "invalid_grant"));
                    return;
                }
                try {
                    var claims = new JWTClaimsSet.Builder().issuer(issuer()).subject(grant.subject()).audience(CLIENT)
                            .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                            .claim("nonce", grant.nonce()).build();
                    var id = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
                    id.sign(new RSASSASigner(key));
                    reply(request, 200, Map.of("access_token", UUID.randomUUID().toString(), "token_type", "Bearer",
                            "scope", "openid", "expires_in", 300, "id_token", id.serialize()));
                } catch (JOSEException error) {
                    reply(request, 500, Map.of("error", "server_error"));
                }
            }
        }

        private void reply(HttpExchange request, int status, Map<String, Object> fields) throws IOException {
            try (request) {
                byte[] body = json.writeValueAsBytes(fields);
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(status, body.length);
                request.getResponseBody().write(body);
            }
        }

        private static Map<String, String> parameters(String query) {
            var result = new HashMap<String, String>();
            if (query != null) for (var pair : query.split("&")) {
                var parts = pair.split("=", 2);
                if (parts.length == 2) result.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
            return result;
        }

        @Override public void close() { server.stop(0); }
    }
}
