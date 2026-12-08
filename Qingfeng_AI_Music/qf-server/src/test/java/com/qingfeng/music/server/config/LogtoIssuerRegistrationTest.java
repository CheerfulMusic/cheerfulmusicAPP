package com.qingfeng.music.server.config;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.LogtoOAuthFlow;
import com.qingfeng.music.server.security.LogtoSubjectBridge;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LogtoIssuerRegistrationTest {
    private static final String CALLBACK="https://cheerfulmusic.com/api/public/auth/logto/callback";
    private final LogtoConfiguration configuration=new LogtoConfiguration();

    @ParameterizedTest
    @ValueSource(strings={"https://id.cheerfulmusic.com/oidc","https://auth.cheerfulmusic.com/oidc",
                          "http://127.0.0.1:3001/oidc","http://localhost:3001/oidc"})
    void constructsProjectClientsWithTheSubjectBridgeDisabled(String issuer) throws Exception {
        var bridge=new LogtoSubjectBridge(new MockEnvironment());
        assertFalse(bridge.explicitlyTrusts(issuer));
        var identity=mock(IdentityApi.class);
        when(identity.resolve("test-session")).thenReturn(Optional.of("test-creator"));
        var metadata=ClientRegistration.withRegistrationId("discovery")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC).issuerUri(issuer)
            .authorizationUri(issuer+"/auth").tokenUri(issuer+"/token").jwkSetUri(issuer+"/jwks")
            .userInfoUri(issuer+"/me").userNameAttributeName("sub");
        try (var discovery=mockStatic(ClientRegistrations.class)) {
            discovery.when(()->ClientRegistrations.fromIssuerLocation(issuer)).thenReturn(metadata);
            var flow=configuration.logtoOAuthFlow(identity,null,bridge,issuer,"project-client","test-only",CALLBACK,"",new MockEnvironment(),null);
            assertNotNull(configuration.logtoNativeClient(flow,configuration.idTokenDecoderFactory()));
            var request=new MockHttpServletRequest("POST","/api/public/auth/logto/start");
            request.setCookies(new Cookie("QF_SESSION","test-session"));
            URI redirect=URI.create(flow.start(request,new MockHttpServletResponse()));
            var location=org.springframework.web.util.UriComponentsBuilder.fromUri(redirect);
            assertEquals("project-client",location.build().getQueryParams().getFirst("client_id"));
            assertEquals(URI.create(issuer+"/auth"),location.replaceQuery(null).build().toUri());
            discovery.verify(()->ClientRegistrations.fromIssuerLocation(issuer));
        }
    }

    @Test void similarIssuersAreRejectedBeforeOidcDiscovery() {
        try (var discovery=mockStatic(ClientRegistrations.class)) {
            for (String issuer : new String[]{"https://unknown.example/oidc","https://id.cheerfulmusic.com.example/oidc",
                    "https://id-cheerfulmusic.com/oidc","http://id.cheerfulmusic.com/oidc",
                    "https://id.cheerfulmusic.com:443/oidc","https://name@id.cheerfulmusic.com/oidc",
                    "https://id.cheerfulmusic.com/oidc/","https://id.cheerfulmusic.com/other",
                    "https://id.cheerfulmusic.com/oidc?app=web","https://id.cheerfulmusic.com/oidc#fragment"}) {
                assertThrows(IllegalStateException.class,
                    ()->new LogtoOAuthFlow(null,null,issuer,"project-client","test-only",CALLBACK,""),issuer);
            }
            discovery.verifyNoInteractions();
        }
    }
}
