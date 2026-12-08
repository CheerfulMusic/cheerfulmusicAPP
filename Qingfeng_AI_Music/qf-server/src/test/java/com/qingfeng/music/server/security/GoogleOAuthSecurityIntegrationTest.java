package com.qingfeng.music.server.security;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.mock.web.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP, state cookies, RSA-signed ID tokens, JWKS verification, PKCE and database ownership. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(GoogleOAuthSecurityIntegrationTest.ProviderConfiguration.class)
class GoogleOAuthSecurityIntegrationTest {
    private static final RSAKey KEY;
    private static final RSAKey OTHER_KEY;
    private static final HttpServer PROVIDER;
    private static final Map<String,Grant> GRANTS=new ConcurrentHashMap<>();
    private static final String REDIRECT="http://127.0.0.1:8081/api/public/auth/google/callback";
    private static final LogtoAccountRouter LOCAL_ROUTER=org.mockito.Mockito.mock(LogtoAccountRouter.class);
    private record Grant(String subject,String nonce,String challenge,String invalidClaim){
        String email(){
            return switch(invalidClaim){
                case "outside-canary" -> "outside-canary@example.test";
                case "personal-gmail", "gmail-info-mismatch", "gmail-info-unverified" -> "consumer.user@gmail.com";
                default -> "user@example.test";
            };
        }
        String userInfoEmail(){return "gmail-info-mismatch".equals(invalidClaim)?"another.user@gmail.com":email();}
    }
    static{
        try{
            KEY=new RSAKeyGenerator(2048).keyID("google-test-key").generate();
            OTHER_KEY=new RSAKeyGenerator(2048).keyID("another-test-key").generate();
            PROVIDER=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            PROVIDER.createContext("/jwks",exchange->{byte[] body=new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});
            PROVIDER.createContext("/token",exchange->{
                try{
                    var form=query(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));String code=form.get("code");Grant grant=GRANTS.get(code);
                    if(grant==null||!Objects.equals(grant.challenge(),challenge(form.get("code_verifier")))||!REDIRECT.equals(form.get("redirect_uri")))throw new IllegalArgumentException("invalid grant");
                    var builder=new JWTClaimsSet.Builder().issuer("issuer".equals(grant.invalidClaim())?"https://invalid.example":"https://accounts.google.com")
                        .audience("audience".equals(grant.invalidClaim())?"another-client":"google-test-client").subject(grant.subject())
                        .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds("expiry".equals(grant.invalidClaim())?-600:300)))
                        .claim("nonce","nonce".equals(grant.invalidClaim())?"incorrect-nonce":grant.nonce()).claim("email_verified",true).claim("name","Google测试用户");
                    if(!"userinfo-only".equals(grant.invalidClaim()))builder.claim("email",grant.email());
                    if("workspace".equals(grant.invalidClaim()))builder.claim("hd","example.test");
                    var claims=builder.build();
                    var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(),claims);jwt.sign(new RSASSASigner("signature".equals(grant.invalidClaim())?OTHER_KEY:KEY));
                    String body="{\"access_token\":\""+code+"\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\"openid email profile\",\"id_token\":\""+jwt.serialize()+"\"}";
                    byte[] bytes=body.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
                }catch(Exception error){exchange.sendResponseHeaders(400,-1);}finally{exchange.close();}
            });
            PROVIDER.createContext("/userinfo",exchange->{
                String authorization=exchange.getRequestHeaders().getFirst("Authorization");Grant grant=authorization==null?null:GRANTS.get(authorization.replace("Bearer ",""));
                if(grant==null){exchange.sendResponseHeaders(401,-1);}else{byte[] body=("{\"sub\":\""+grant.subject()+"\",\"email\":\""+grant.userInfoEmail()+"\",\"email_verified\":"+!"gmail-info-unverified".equals(grant.invalidClaim())+",\"name\":\"Google测试用户\"}").getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);}exchange.close();
            });
            PROVIDER.start();
        }catch(Exception error){throw new ExceptionInInitializerError(error);}
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class ProviderConfiguration{
        @Bean GoogleOAuthFlow googleTestFlow(IdentityApi identity){
            String base="http://127.0.0.1:"+PROVIDER.getAddress().getPort();
            var client=ClientRegistration.withRegistrationId("google").clientId("google-test-client").clientSecret("not-a-real-secret")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT).scope("openid","email","profile").authorizationUri(base+"/authorize").tokenUri(base+"/token")
                .jwkSetUri(base+"/jwks").issuerUri("https://accounts.google.com").userInfoUri(base+"/userinfo").userNameAttributeName("sub").clientName("Google").build();
            return Boolean.getBoolean("qf.google.fixture.routed")
                ?new GoogleOAuthFlow(identity,client,!Boolean.getBoolean("qf.google.fixture.canary"),"fixture-google",()->LOCAL_ROUTER)
                :new GoogleOAuthFlow(identity,client);
        }
        @Bean
        @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="qf.google.fixture.canary",havingValue="true")
        LogtoCanary googleCanary() {
            var state=org.mockito.Mockito.mock(SharedLoginState.class);
            var lease=org.mockito.Mockito.mock(LogtoCanaryLease.class);
            org.mockito.Mockito.when(lease.active()).thenReturn(true);
            return new LogtoCanary("user@example.test,consumer.user@gmail.com",state,lease);
        }
    }
    @Value("${local.server.port}")int port;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired GoogleOAuthFlow flow;
    @Autowired(required=false) LogtoCanary canary;
    record Browser(HttpClient http,CookieManager cookies,String csrf,String creator){}
    private HttpResponse<String> send(HttpClient client,String method,String path,String body,String csrf)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));if(csrf!=null)request.header("X-XSRF-TOKEN",csrf);if(body!=null)request.header("Content-Type","application/json");
        return client.send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String field(String json,String name){var match=java.util.regex.Pattern.compile("\""+name+"\"\\s*:\\s*\"([^\"]+)\"").matcher(json);assertTrue(match.find(),json);return match.group(1);}
    private Browser browser()throws Exception{
        var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);var http=HttpClient.newBuilder().cookieHandler(cookies).build();String csrf=field(send(http,"GET","/api/public/csrf",null,null).body(),"token");
        var created=send(http,"POST","/api/public/session","{}",csrf);assertEquals(200,created.statusCode());return new Browser(http,cookies,csrf,field(created.body(),"creatorId"));
    }
    private String cookie(Browser browser){return browser.cookies().getCookieStore().getCookies().stream().filter(cookie->cookie.getName().equals("QF_SESSION")).map(HttpCookie::getValue).findFirst().orElseThrow();}
    private Map<String,String> start(Browser browser)throws Exception{
        var response=send(browser.http(),"POST","/api/public/auth/google/start","{}",browser.csrf());assertEquals(200,response.statusCode(),response.body());
        String url=field(response.body(),"authorizationUrl");return query(URI.create(url).getRawQuery());
    }
    private String code(Map<String,String> authorization,String invalidClaim){String code=UUID.randomUUID().toString();GRANTS.put(code,new Grant(UUID.randomUUID().toString(),authorization.get("nonce"),authorization.get("code_challenge"),invalidClaim));return code;}
    private HttpResponse<String> callback(Browser browser,String state,String code)throws Exception{return send(browser.http(),"GET",GoogleOAuthFlow.CALLBACK+"?state="+URLEncoder.encode(state,StandardCharsets.UTF_8)+"&code="+code,null,null);}
    private static Map<String,String> query(String value){Map<String,String> values=new HashMap<>();if(value==null)return values;for(String pair:value.split("&")){String[] parts=pair.split("=",2);values.put(URLDecoder.decode(parts[0],StandardCharsets.UTF_8),parts.length==2?URLDecoder.decode(parts[1],StandardCharsets.UTF_8):"");}return values;}
    private static String challenge(String verifier)throws Exception{return verifier==null?"":Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));}

    @Test void authorizationRequiresPostCsrfAndAnonymousSessionAndUsesPkce()throws Exception{
        var browser=browser();assertEquals(403,send(browser.http(),"GET","/api/public/auth/google/start",null,null).statusCode());assertEquals(403,send(browser.http(),"POST","/api/public/auth/google/start","{}",null).statusCode());
        var authorization=start(browser);assertEquals("code",authorization.get("response_type"));assertEquals(REDIRECT,authorization.get("redirect_uri"));assertEquals(Set.of("openid","email","profile"),new HashSet<>(Arrays.asList(authorization.get("scope").split(" "))));
        assertEquals("S256",authorization.get("code_challenge_method"));assertFalse(authorization.get("state").isBlank());assertFalse(authorization.get("nonce").isBlank());assertFalse(authorization.containsKey("code_verifier"));assertFalse(authorization.containsKey("access_type"));
        assertEquals("select_account",authorization.get("prompt"));
        assertEquals(401,send(HttpClient.newHttpClient(),"GET","/api/app/works",null,null).statusCode());
        var html=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/app/works")).header("Accept","text/html").build();assertEquals(401,HttpClient.newHttpClient().send(html,HttpResponse.BodyHandlers.ofString()).statusCode());
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.routed",matches="true")
    void fullRoutingAllowsAnyExistingAccountToLinkWhileThePolicyIsOpen() {
        var configured=new ProviderConfiguration().googleTestFlow(identity);
        var shared=org.mockito.Mockito.mock(SharedLoginState.class);
        var enrollment=org.mockito.Mockito.mock(NewRegistrationRollout.class);
        configured.useSharedState(shared);
        configured.useRegistrationRollout(enrollment);
        org.mockito.Mockito.when(enrollment.googleLinksOpen()).thenReturn(true);
        assertSame(shared,configured.googleLinkState("user@example.test"));
        assertSame(shared,configured.googleLinkState("consumer.user@gmail.com"));
        assertNull(configured.googleLinkState(""));
        org.mockito.Mockito.when(enrollment.googleLinksOpen()).thenReturn(false);
        assertNull(configured.googleLinkState("consumer.user@gmail.com"));
    }

    @BeforeEach void emptyCanaryState() {
        if(canary==null)return;
        var state=canary.state();
        org.mockito.Mockito.reset(state);
        org.mockito.Mockito.when(state.take(org.mockito.ArgumentMatchers.anyString()))
            .thenAnswer(call->org.mockito.Mockito.mock(SharedLoginState.Claim.class));
    }

    @Test void googleLinkNeedsCsrfAndBothProofsInTheCurrentBrowser()throws Exception {
        var browser=browser();
        String sendPath="/api/public/auth/native/code", finishPath="/api/public/auth/native/google/link";
        String requestCode="""
            {"channel":"email","identifier":"user@example.test","purpose":"google-link"}
            """;
        String verifyCode="""
            {"email":"user@example.test","code":"000000"}
            """;
        assertEquals(403,send(browser.http(),"POST",finishPath,verifyCode,null).statusCode());
        var pendingEmail=send(browser.http(),"GET",finishPath,null,null);
        assertEquals(409,pendingEmail.statusCode());
        assertFalse(pendingEmail.body().contains("user@example.test"));
        assertEquals(409,send(browser.http(),"POST",sendPath,requestCode,browser.csrf()).statusCode());
        assertEquals(409,send(browser.http(),"POST",finishPath,verifyCode,browser.csrf()).statusCode());
        assertEquals(browser.creator(),identity.resolve(cookie(browser)).orElseThrow());
    }

    @Test void signedOidcSuccessKeepsWorksRotatesCookieAndDoesNotAuthorizeWithOAuthSession()throws Exception{
        var browser=browser();String old=cookie(browser);var work=works.create(browser.creator(),new WorkApi.Draft("妈妈","生日祝福","回忆","谢谢","民谣","家"));var authorization=start(browser);String code=code(authorization,canary==null?"":"outside-canary");
        var response=callback(browser,authorization.get("state"),code);assertEquals(302,response.statusCode(),response.body());assertEquals("/account?google=success",response.headers().firstValue("location").orElseThrow());
        assertTrue(identity.resolve(old).isEmpty());assertEquals(browser.creator(),identity.resolve(cookie(browser)).orElseThrow());assertEquals(work.id(),works.get(browser.creator(),work.id()).id());
        String setCookie=response.headers().allValues("set-cookie").stream().filter(value->value.startsWith("QF_SESSION=")).findFirst().orElseThrow();assertTrue(setCookie.contains("HttpOnly"));assertTrue(setCookie.contains("SameSite=Lax"));assertTrue(setCookie.contains("Path=/api"));
        var status=send(browser.http(),"GET","/api/public/auth/google/status",null,null);assertTrue(status.body().contains("\"authenticated\":true"));assertTrue(status.headers().firstValue("cache-control").orElse("").contains("no-store"));
        var stolenSessionOnly=HttpClient.newBuilder().build();String jsession=browser.cookies().getCookieStore().getCookies().stream().filter(c->c.getName().equals("JSESSIONID")).map(HttpCookie::getValue).findFirst().orElse("");
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/app/works")).header("Cookie","JSESSIONID="+jsession).build();assertEquals(401,stolenSessionOnly.send(request,HttpResponse.BodyHandlers.ofString()).statusCode());
        String current=cookie(browser);assertEquals("/account?google=failed",callback(browser,authorization.get("state"),code).headers().firstValue("location").orElseThrow());assertEquals(current,cookie(browser));
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.routed",matches="true")
    void routedCallbackUsesLocalLoginAfterGoogleVerifiesAnAuthoritativeIdentity()throws Exception{
        org.mockito.Mockito.reset(LOCAL_ROUTER);
        var browser=browser();
        var unverified=start(browser);
        var response=callback(browser,unverified.get("state"),code(unverified,""));
        assertEquals("/account?google=verification_required",response.headers().firstValue("location").orElseThrow());
        org.mockito.Mockito.verifyNoInteractions(LOCAL_ROUTER);
        browser=browser();
        var localSession=identity.create();
        var browserToken=cookie(browser);
        if(canary==null)org.mockito.Mockito.when(LOCAL_ROUTER.signInWithGoogle(org.mockito.ArgumentMatchers.eq(browserToken),
            org.mockito.ArgumentMatchers.eq(browser.creator()),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("user@example.test"),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("fixture-google"))).thenReturn(localSession);
        else org.mockito.Mockito.when(LOCAL_ROUTER.signInWithGoogle(org.mockito.ArgumentMatchers.eq(browserToken),
            org.mockito.ArgumentMatchers.eq(browser.creator()),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("user@example.test"),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("fixture-google"),
            org.mockito.ArgumentMatchers.eq(LogtoAccountRouter.GoogleLinkMethod.OWNER_SESSION),
            org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class))).thenReturn(localSession);
        var auth=start(browser);
        String issued=code(auth,"workspace");
        var ok=callback(browser,auth.get("state"),issued);
        assertEquals("/account?logto=success",ok.headers().firstValue("location").orElseThrow());
        assertEquals(localSession.creatorId(),identity.resolve(cookie(browser)).orElseThrow());
        assertTrue(identity.googleIdentity(localSession.creatorId()).isEmpty());
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.canary",matches="true")
    void legacyCallbackProofStaysWithItsBrowserAndIsConsumedOnce() throws Exception {
        org.mockito.Mockito.reset(LOCAL_ROUTER,canary.state());
        Map<String,byte[]> pending=new ConcurrentHashMap<>();
        org.mockito.Mockito.when(canary.state().take(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call->{
            String key=call.getArgument(0);
            var claim=org.mockito.Mockito.mock(SharedLoginState.Claim.class);
            org.mockito.Mockito.when(claim.original()).thenReturn(pending.remove(key));
            org.mockito.Mockito.doAnswer(finish->{
                byte[] data=finish.getArgument(0);
                if(data!=null)pending.put(key,data);
                return null;
            }).when(claim).finish(org.mockito.ArgumentMatchers.nullable(byte[].class),org.mockito.ArgumentMatchers.anyLong());
            return claim;
        });
        var browser=browser();
        var proof=new LogtoAccountRouter.GoogleLinkProof(LogtoAccountRouter.Locator.of("email","user@example.test"),
            new LogtoAccountRouter.Choice(LogtoAccountRouter.Kind.LOCAL,"https://local.example.test/oidc","h","owner","h"),
            "google-subject","social-proof",new LogtoNativeClient.Interaction.Snapshot("https://local.example.test/",
            "native-state","native-nonce","native-verifier",List.of()),System.currentTimeMillis());
        String key=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(("self-host-google-link|"+cookie(browser)).getBytes(StandardCharsets.UTF_8)));
        pending.put(key,new tools.jackson.databind.ObjectMapper().writeValueAsBytes(proof));
        var own=new org.springframework.mock.web.MockHttpServletRequest();
        own.setCookies(new jakarta.servlet.http.Cookie("QF_SESSION",cookie(browser)));
        var other=new org.springframework.mock.web.MockHttpServletRequest();
        other.setCookies(new jakarta.servlet.http.Cookie("QF_SESSION",cookie(browser())));
        assertNull(flow.googleLink(other,null,null));
        assertNull(flow.googleLink(own,"another@example.test",null));
        assertEquals("user@example.test",flow.googleLink(own,null,null).locator().value());
        assertNull(flow.googleLink(own,"user@example.test","wrong-state"));
        assertEquals(proof,flow.googleLink(own,"user@example.test",null));
        assertEquals(proof,flow.googleLink(own,"user@example.test","native-state"));
        assertNull(flow.googleLink(own,"user@example.test",null));
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.canary",matches="true")
    void verifiedPersonalGmailCanRestoreExistingOwnerWithoutAnEmailChallenge() throws Exception {
        org.mockito.Mockito.reset(LOCAL_ROUTER,canary.state());
        var browser=browser();
        var owner=identity.create();
        org.mockito.Mockito.when(LOCAL_ROUTER.signInWithGoogle(org.mockito.ArgumentMatchers.eq(cookie(browser)),
            org.mockito.ArgumentMatchers.eq(browser.creator()),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("consumer.user@gmail.com"),org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("fixture-google"),
            org.mockito.ArgumentMatchers.eq(LogtoAccountRouter.GoogleLinkMethod.VERIFIED_GMAIL),
            org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class))).thenReturn(owner);
        var auth=start(browser);
        var response=callback(browser,auth.get("state"),code(auth,"personal-gmail"));
        assertEquals("/account?logto=success",response.headers().firstValue("location").orElseThrow());
        assertEquals(owner.creatorId(),identity.resolve(cookie(browser)).orElseThrow());
        org.mockito.Mockito.verifyNoInteractions(canary.state());
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.canary",matches="true")
    void googleCannotOpenAnEmailChallengeWhenOwnershipNeedsReview() throws Exception {
        org.mockito.Mockito.reset(LOCAL_ROUTER,canary.state());
        for(String issue:List.of("workspace","gmail-info-mismatch","gmail-info-unverified")){
            var browser=browser();
            String token=cookie(browser);
            org.mockito.Mockito.when(LOCAL_ROUTER.signInWithGoogle(org.mockito.ArgumentMatchers.eq(token),
                org.mockito.ArgumentMatchers.eq(browser.creator()),org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("fixture-google"),
                org.mockito.ArgumentMatchers.eq(LogtoAccountRouter.GoogleLinkMethod.OWNER_SESSION),
            org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class)))
                .thenThrow(new com.qingfeng.music.common.exception.DomainException("LOGIN_ACCOUNT_REVIEW","Review required"));
            var auth=start(browser);
            var response=callback(browser,auth.get("state"),code(auth,issue));
            assertEquals("/account?google=verification_required",response.headers().firstValue("location").orElseThrow(),issue);
            assertEquals(token,cookie(browser));
            org.mockito.Mockito.verifyNoInteractions(canary.state());
        }
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.canary",matches="true")
    void unlistedGoogleProofUsesTheExistingGoogleFlow() throws Exception {
        org.mockito.Mockito.reset(LOCAL_ROUTER);
        var browser=browser();
        var authorization=start(browser);
        var response=callback(browser,authorization.get("state"),code(authorization,"outside-canary"));
        assertEquals("/account?google=success",response.headers().firstValue("location").orElseThrow());
        assertTrue(identity.googleIdentity(browser.creator()).isPresent());
        org.mockito.Mockito.verifyNoInteractions(LOCAL_ROUTER);
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.google.fixture.canary",matches="true")
    void reservedUserInfoEmailWithoutTokenProofCannotCreateALegacyAccount() throws Exception {
        org.mockito.Mockito.reset(LOCAL_ROUTER);
        var browser=browser();
        var authorization=start(browser);
        var response=callback(browser,authorization.get("state"),code(authorization,"userinfo-only"));
        assertEquals("/account?google=verification_required",response.headers().firstValue("location").orElseThrow());
        assertTrue(identity.googleIdentity(browser.creator()).isEmpty());
        org.mockito.Mockito.verifyNoInteractions(LOCAL_ROUTER);
    }
    @Test void wrongStateAndChangedSessionDoNotBindOrOverwriteCurrentIdentity()throws Exception{
        var browser=browser();String old=cookie(browser);var authorization=start(browser);String code=code(authorization,"");
        assertEquals("/account?google=failed",callback(browser,"wrong-state",code).headers().firstValue("location").orElseThrow());assertEquals(old,cookie(browser));assertTrue(identity.googleIdentity(browser.creator()).isEmpty());
        var another=browser();var auth=start(another);var replacement=identity.create();another.cookies().getCookieStore().getCookies().stream().filter(c->c.getName().equals("QF_SESSION")).forEach(c->c.setValue(replacement.token()));
        assertEquals("/account?google=failed",callback(another,auth.get("state"),code(auth,"")).headers().firstValue("location").orElseThrow());assertEquals(replacement.token(),cookie(another));assertTrue(identity.googleIdentity(replacement.creatorId()).isEmpty());
    }
    @Test void invalidIdTokenClaimsNeverCreateBindingOrReplaceAnonymousCookie()throws Exception{
        for(String invalid:List.of("issuer","audience","expiry","nonce","signature")){
            var browser=browser();String old=cookie(browser);var authorization=start(browser);var response=callback(browser,authorization.get("state"),code(authorization,invalid));
            assertEquals("/account?google=failed",response.headers().firstValue("location").orElseThrow(),invalid);assertEquals(old,cookie(browser));assertTrue(identity.googleIdentity(browser.creator()).isEmpty());
        }
    }
    @Test void cancelledAuthorizationKeepsCurrentIdentity()throws Exception{
        var browser=browser();String old=cookie(browser);var authorization=start(browser);var response=send(browser.http(),"GET",GoogleOAuthFlow.CALLBACK+"?state="+URLEncoder.encode(authorization.get("state"),StandardCharsets.UTF_8)+"&error=access_denied",null,null);
        assertEquals("/account?google=cancelled",response.headers().firstValue("location").orElseThrow());assertEquals(old,cookie(browser));assertTrue(identity.googleIdentity(browser.creator()).isEmpty());
    }
    @Test @SuppressWarnings("unchecked") void expiredStateIsConsumedAndRejectedBeforeTokenExchange(){
        var creator=identity.create();var request=new MockHttpServletRequest("POST","/api/public/auth/google/start");request.setCookies(new Cookie("QF_SESSION",creator.token()));var response=new MockHttpServletResponse();String url=flow.start(request,response);String state=query(URI.create(url).getRawQuery()).get("state");
        var repository=(AuthorizationRequestRepository<OAuth2AuthorizationRequest>)ReflectionTestUtils.getField(flow,"requests");var callback=new MockHttpServletRequest("GET",GoogleOAuthFlow.CALLBACK);callback.setSession(request.getSession());callback.setCookies(new Cookie("QF_SESSION",creator.token()));callback.setParameter("state",state);
        var saved=repository.loadAuthorizationRequest(callback);repository.saveAuthorizationRequest(OAuth2AuthorizationRequest.from(saved).attributes(a->a.put("qingfeng_started",Instant.now().minusSeconds(601).getEpochSecond())).build(),request,response);
        assertNull(repository.removeAuthorizationRequest(callback,response));assertNull(repository.removeAuthorizationRequest(callback,response));assertEquals(creator.creatorId(),identity.resolve(creator.token()).orElseThrow());
    }
    @Test void logoutRequiresPostAndCsrfClearsCookieAndInvalidatesPendingOAuth()throws Exception{
        var browser=browser();String original=cookie(browser);var pending=start(browser);
        assertEquals(403,send(browser.http(),"GET","/api/public/session/logout",null,null).statusCode());
        assertEquals(403,send(browser.http(),"POST","/api/public/session/logout","{}",null).statusCode());assertEquals(browser.creator(),identity.resolve(original).orElseThrow());
        var loggedOut=send(browser.http(),"POST","/api/public/session/logout","{}",browser.csrf());assertEquals(200,loggedOut.statusCode());assertEquals("{\"loggedOut\":true}",loggedOut.body());assertTrue(identity.resolve(original).isEmpty());
        String deletion=loggedOut.headers().allValues("set-cookie").stream().filter(value->value.startsWith("QF_SESSION=")).findFirst().orElseThrow();assertTrue(deletion.contains("Max-Age=0"));assertTrue(deletion.contains("Path=/api"));assertTrue(deletion.contains("HttpOnly"));assertTrue(deletion.contains("SameSite=Lax"));assertEquals("no-store",loggedOut.headers().firstValue("cache-control").orElseThrow());
        assertEquals(401,send(browser.http(),"GET","/api/app/works",null,null).statusCode());
        assertEquals("/account?google=failed",callback(browser,pending.get("state"),code(pending,"")).headers().firstValue("location").orElseThrow());assertTrue(identity.googleIdentity(browser.creator()).isEmpty());
        assertEquals(200,send(browser.http(),"POST","/api/public/session/logout","{}",browser.csrf()).statusCode());
    }
}
