package com.qingfeng.music.server.security;

import com.qingfeng.music.server.MusicApplication;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.*;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.identity.api.IdentityApi;
import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.test.context.*;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real HTTP Experience/OIDC/ES384 protocol fixture; no real messages, passwords or provider credentials. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:native_auth;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.auth.rate-limit.http-write-ip-per-minute=300",
    "qingfeng.auth.logto.email-enabled=true","qingfeng.auth.logto.phone-enabled=true","qingfeng.auth.logto.phone-international-enabled=true",
    "qingfeng.auth.sms-bridge.enabled=true","qingfeng.auth.sms-bridge.bearer-secret=fixture_bridge_secret_with_at_least_43_safe_characters",
    "qingfeng.auth.sms-bridge.international.enabled=true","qingfeng.auth.sms-bridge.international.allowed-regions=GB",
    "qingfeng.auth.sms-bridge.international.access-key-id=fixture-access-id","qingfeng.auth.sms-bridge.international.access-key-secret=fixture-secret",
    "qingfeng.auth.sms-bridge.international.sender-id=CheerMusic"})
@ActiveProfiles("test") @Import(NativeAuthenticationIntegrationTest.Fixture.class)
class NativeAuthenticationIntegrationTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String H2_URL="jdbc:h2:mem:native_auth;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private static final Map<String,Flow> FLOWS=new ConcurrentHashMap<>();
    private static final Set<String> USERS=ConcurrentHashMap.newKeySet();
    private static final Set<String> VENUE_LOCAL_USERS=ConcurrentHashMap.newKeySet();
    private static final Queue<Long> VENUE_CLOUD_LOOKUPS=new ConcurrentLinkedQueue<>();
    private static final Queue<Long> VENUE_CLOUD_AUTH=new ConcurrentLinkedQueue<>();
    private static final Queue<Long> VENUE_LOCAL_AUTH=new ConcurrentLinkedQueue<>();
    private static volatile long venueZero;
    private static volatile String unavailableVenueContact="";
    private static volatile String busyVenueContact;
    private static volatile boolean venueRegistrationOpen=true;
    private static final String TEST_REGISTRATION_REVISION="a".repeat(32);
    private static final AtomicInteger VENUE_ADMISSIONS_BEFORE_PAUSE=new AtomicInteger(-1);
    private record VenueMigration(String cloudHash,String localHash,String owner) {}
    private static volatile VenueMigration venueMigration;
    private static final AtomicInteger SENT=new AtomicInteger();
    private static final Map<String,EmailCodeDelivery> EMAIL_CODE_DELIVERIES = new ConcurrentHashMap<>();
    private record EmailCodeDelivery(String event, String locale) {}
    private static final String CANARY_LEASE_ID="0123456789abcdef0123456789abcdef";
    private static final String CANARY_LEASE_KEY="qingfeng:login:canary:lease:"+CANARY_LEASE_ID;
    private static final String RECOVERY_EMAIL="canary-orphan@example.test";
    private static volatile boolean wrongRecoverySubject;
    private static final AtomicInteger PROVIDER_REQUESTS=new AtomicInteger(), SMS_DELIVERIES=new AtomicInteger();
    private static volatile boolean EXPERIENCE_UNAVAILABLE;
    private static volatile int BRIDGE_PORT;
    private static final ECKey KEY,WRONG;
    private static final HttpServer PROVIDER, VENUE_LOCAL;
    private static final String REDIRECT="http://127.0.0.1:8081/api/public/auth/logto/callback";
    private static final class Flow {
        volatile String id,state,nonce,challenge,event,channel,value,verification,googleCredential,locale;
        volatile boolean verified,identified,redeemed;
    }
    static {
        try{
            KEY=new ECKeyGenerator(Curve.P_384).keyID("native").generate();WRONG=new ECKeyGenerator(Curve.P_384).keyID("wrong").generate();
            PROVIDER=fixtureServer("native-provider-fixture");
            VENUE_LOCAL=Boolean.getBoolean("qf.auth.venue.enabled")?fixtureServer("native-local-provider-fixture"):null;
        }catch(Exception error){throw new ExceptionInInitializerError(error);}
    }
    private static HttpServer fixtureServer(String name)throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),128);
        server.setExecutor(Executors.newFixedThreadPool(32,task->{var thread=new Thread(task,name);thread.setDaemon(true);return thread;}));
        server.createContext("/",exchange->{try{handle(exchange);}catch(Throwable error){error.printStackTrace();reply(exchange,500,Map.of("code","fixture_failure"));}});
        server.start();
        return server;
    }
    private static String issuerAt(int port){return "http://127.0.0.1:"+port+"/oidc";}
    static String issuer(){return issuerAt(PROVIDER.getAddress().getPort());}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry){
        registry.add("qingfeng.auth.logto.issuer",NativeAuthenticationIntegrationTest::issuer);
        if(Boolean.getBoolean("qf.auth.capacity.load")) {
            var settings=venueSettings();
            settings.forEach((key,value)->registry.add(key.toString(),value::toString));
            // This legacy mixed-channel test also exercises 1,000 SMS callbacks in both modes.
            // The venue's email-only deployment configuration leaves SMS at its ordinary limits.
            registry.add("qingfeng.auth.rate-limit.sms-callback-ip-per-minute",()->"3000");
            registry.add("qingfeng.auth.sms-bridge.hourly-limit",()->"3000");
            registry.add("qingfeng.auth.sms-bridge.ip-hourly-limit",()->"3000");
            registry.add("qingfeng.auth.sms-bridge.international.allowed-regions",()->"GB,US");
            registry.add("qingfeng.auth.sms-bridge.international.sender-id-us",()->"12025550199");
            if(Boolean.getBoolean("qf.auth.venue.cn-gb")){
                registry.add("qingfeng.auth.logto.routing.enabled",()->"true");
                registry.add("qingfeng.auth.sms-bridge.cn.enabled",()->"true");
                registry.add("qingfeng.auth.sms-bridge.cn.access-key-id",()->"fixture-cn-id");
                registry.add("qingfeng.auth.sms-bridge.cn.access-key-secret",()->"fixture-cn-secret");
                registry.add("qingfeng.auth.sms-bridge.cn.sign-name",()->"Fixture");
                registry.add("qingfeng.auth.sms-bridge.cn.template-code",()->"fixture-template");
            }
        }
    }
    private static Properties venueSettings() {
        var settings=new Properties();
        try(var reader=Files.newBufferedReader(Path.of("../deploy/summit-login.properties.example"))){settings.load(reader);}
        catch(java.io.IOException error){throw new IllegalStateException(error);}
        settings.setProperty("qingfeng.invite-gate.enabled","true");
        settings.setProperty("qingfeng.invite-gate.codes","QF-SUMMIT-FIXTURE-2026");
        settings.setProperty("qingfeng.invite-gate.signing-key","summit-fixture-private-key-more-than-32-characters");
        String redisPort=System.getProperty("qf.summit.redis-port","");
        if(redisPort.matches("57[0-9]{3}")&&Boolean.getBoolean("qf.auth.venue.enabled")){
            settings.setProperty("spring.data.redis.host","127.0.0.1");
            settings.setProperty("spring.data.redis.port",redisPort);
            settings.setProperty("spring.data.redis.database","13");
            settings.setProperty("qingfeng.redis.enabled",Boolean.toString(!Boolean.getBoolean("qf.auth.venue.canary")));
            settings.setProperty("qingfeng.redis.api-rate-limit-enabled","false");
            settings.setProperty("qingfeng.auth.shared-state-enabled",Boolean.toString(!Boolean.getBoolean("qf.auth.venue.canary")));
            settings.setProperty("qingfeng.auth.state-encryption-key",Base64.getEncoder().encodeToString(new byte[32]));
        }
        return settings;
    }

    private static ConfigurableApplicationContext venuePeer() {
        var settings=venueSettings();
        if(!settings.containsKey("spring.data.redis.port"))return null;
        settings.setProperty("server.address","127.0.0.1");
        settings.setProperty("server.port","0");
        settings.setProperty("spring.datasource.url",H2_URL);
        settings.setProperty("spring.flyway.enabled","false");
        settings.setProperty("spring.sql.init.mode","never");
        settings.setProperty("qingfeng.auth.logto.issuer",issuer());
        settings.setProperty("qingfeng.auth.logto.email-enabled","true");
        var args=settings.stringPropertyNames().stream().map(name->"--"+name+"="+settings.getProperty(name)).toArray(String[]::new);
        return new SpringApplicationBuilder(MusicApplication.class,Fixture.class).profiles("test").run(args);
    }
    @TestConfiguration(proxyBeanMethods=false) static class Fixture {
        @Bean @Primary SmsOtpSender fixtureSmsSender(){return (phone,code)->SMS_DELIVERIES.incrementAndGet();}
        @Bean LogtoNativeClient nativeClient(){return clientFor(issuer());}
        @Bean @ConditionalOnProperty(prefix="qf.auth.venue",name="canary",havingValue="true")
        LogtoCanary venueCanary(org.springframework.data.redis.core.StringRedisTemplate redis) {
            SharedLoginState state=Boolean.getBoolean("qf.auth.venue.canary.paused")?null
                :new SharedLoginState(redis,Base64.getEncoder().encodeToString(new byte[32]));
            return new LogtoCanary(" CANARY-NEW@example.test , canary-old@example.test "+(Boolean.getBoolean("qf.auth.venue.orphan-recovery")?","+RECOVERY_EMAIL:""),state,
                state==null?null:new LogtoCanaryLease(redis,CANARY_LEASE_ID));
        }
        @Bean @Primary @ConditionalOnProperty(prefix="qf.auth.venue",name="migration-fixture",havingValue="true")
        LogtoSubjectBridge venueMigrationBridge(){
            var bridge=mock(LogtoSubjectBridge.class);
            when(bridge.compatibleWithRouting(anyString(),anyString())).thenReturn(true);
            when(bridge.migration(anyString(),anyString(),anyString())).thenAnswer(invocation->{
                var alias=venueMigration;
                return alias!=null&&alias.localHash().equals(invocation.getArgument(2))
                    ?new LogtoSubjectBridge.Migration(alias.cloudHash(),alias.owner()):null;
            });
            when(bridge.resolve(any(),anyString(),anyString(),anyString(),anyBoolean())).thenAnswer(invocation->{
                String hash=invocation.getArgument(2);
                var alias=venueMigration;
                return alias!=null&&alias.localHash().equals(hash)
                    ?new LogtoSubjectBridge.Keys(alias.cloudHash(),alias.cloudHash(),alias.owner())
                    :new LogtoSubjectBridge.Keys(hash,hash,null);
            });
            return bridge;
        }
        @Bean @ConditionalOnProperty(prefix="qf.auth.venue",name="enabled",havingValue="true")
        LogtoAccountRouter venueRouter(JdbcTemplate db,TransactionTemplate tx,LogtoIdentityService identities,LogtoSubjectBridge bridge,
                                       org.springframework.beans.factory.ObjectProvider<LogtoCanary> canary)throws Exception{
            String local=issuerAt(VENUE_LOCAL.getAddress().getPort());
            db.execute("""
                CREATE TABLE IF NOT EXISTS logto_login_route (
                    locator_hash CHAR(64) PRIMARY KEY, issuer VARCHAR(128) NOT NULL,
                    subject_hash CHAR(64) NOT NULL, canonical_hash CHAR(64) NOT NULL,
                    creator_id VARCHAR(36) NOT NULL REFERENCES creator(id),
                    migrated_from_hash CHAR(64), verified_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
            var cloud=new LogtoAccountRouter.Directory(){
                public LogtoAccountRouter.Lookup lookup(LogtoAccountRouter.Locator contact){
                    if(contact.value().equals(busyVenueContact))return LogtoAccountRouter.Lookup.busy();
                    trackVenueRequest(VENUE_CLOUD_LOOKUPS);
                    return directoryLookup(contact,USERS);
                }
                public LogtoAccountRouter.Lookup google(String subject){
                    return switch(subject){
                        case "cloud-google" -> LogtoAccountRouter.Lookup.complete(Set.of("old-cloud-id"));
                        case "unknown-google" -> LogtoAccountRouter.Lookup.unknown();
                        default -> LogtoAccountRouter.Lookup.complete(Set.of());
                    };
                }
            };
            String recoveryPin="";
            if(Boolean.getBoolean("qf.auth.venue.orphan-recovery")){
                var mac=javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(new byte[32],"HmacSHA256"));
                String locator=HexFormat.of().formatHex(mac.doFinal(("logto-route\0email\0"+RECOVERY_EMAIL).getBytes(StandardCharsets.UTF_8)));
                recoveryPin=local+" "+locator+" "+LogtoAccountRouter.subjectHash(local,subject(RECOVERY_EMAIL));
            }
            return new LogtoAccountRouter(issuer(),local,cloud,contact->directoryLookup(contact,VENUE_LOCAL_USERS),db,tx,identities,bridge,clientFor(local),
                Base64.getEncoder().encodeToString(new byte[32]),true,true,recoveryPin,canary.getIfAvailable(),
                hash->venueRegistrationOpen && VENUE_ADMISSIONS_BEFORE_PAUSE.getAndUpdate(left->left<0?left:Math.max(0,left-1))!=0
                    ?TEST_REGISTRATION_REVISION:null);
        }
        private static LogtoAccountRouter.Lookup directoryLookup(LogtoAccountRouter.Locator contact,Set<String> users){
            try{Thread.sleep(50);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return LogtoAccountRouter.Lookup.unknown();}
            if(users==USERS && (contact.value().startsWith("unknown-venue-") || unavailableVenueContact.equals(contact.value())))
                return LogtoAccountRouter.Lookup.unknown();
            String value="phone".equals(contact.channel())?contact.value().substring(1):contact.value();
            return LogtoAccountRouter.Lookup.complete(users.contains(value)?Set.of(subject(value)):Set.of());
        }
        private LogtoNativeClient clientFor(String issuer){
            var registration=ClientRegistration.withRegistrationId("logto").clientId("native-client").clientSecret("fixture-secret")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT).scope("openid","profile","email","phone").issuerUri(issuer).authorizationUri(issuer+"/auth")
                .tokenUri(issuer+"/token").jwkSetUri(issuer+"/jwks").userInfoUri(issuer+"/me").userNameAttributeName("sub").build();
            var factory=new OidcIdTokenDecoderFactory();factory.setJwsAlgorithmResolver(client->SignatureAlgorithm.ES384);
            return new LogtoNativeClient(registration,factory.createDecoder(registration));
        }
    }
    @Value("${local.server.port}") int port;
    @Autowired IdentityApi identity;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate fixtureRedis;
    @Autowired org.springframework.beans.factory.ObjectProvider<LogtoAccountRouter> routers;
    @Autowired JdbcTemplate db;
    @Autowired CreditsLedger credits;
    @Autowired com.qingfeng.music.work.api.WorkApi works;
    private record Browser(HttpClient client,CookieManager cookies,String csrf,String creator){}
    private Browser browser()throws Exception{
        var jar=new CookieManager(null,CookiePolicy.ACCEPT_ALL);var client=HttpClient.newBuilder().cookieHandler(jar).followRedirects(HttpClient.Redirect.NEVER).build();
        String csrf=JSON.readTree(send(client,"GET","/api/public/csrf",null,null).body()).path("token").asText();
        var response=send(client,"POST","/api/public/session",Map.of(),csrf);assertEquals(200,response.statusCode(),response.body());
        return new Browser(client,jar,csrf,JSON.readTree(response.body()).path("creatorId").asText());
    }
    private HttpResponse<String> send(HttpClient client,String method,String path,Object data,String csrf)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if(csrf!=null)request.header("X-XSRF-TOKEN",csrf);
        if(data!=null)request.header("Content-Type","application/json");
        return client.send(request.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(data))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(Browser browser,String path,Object data)throws Exception{return send(browser.client,"POST","/api/public/auth/native"+path,data,browser.csrf);}
    private HttpResponse<String> code(Browser browser,String channel,String value,String purpose)throws Exception{return post(browser,"/code",Map.of("channel",channel,"identifier",value,"purpose",purpose));}

    @Test void sendsRegistrationSignInAndPasswordResetEmailInEnglish() throws Exception {
        var registration = browser();
        String newEmail = "locale-" + email();
        assertEquals(200, post(registration, "/code", Map.of("channel", "email", "identifier", newEmail,
            "purpose", "register", "locale", "zh-CN")).statusCode());
        assertEquals(new EmailCodeDelivery("Register", "en"), EMAIL_CODE_DELIVERIES.remove(newEmail));

        var login = browser();
        String existingEmail = "locale-" + email();
        USERS.add(existingEmail);
        assertEquals(200, code(login, "email", existingEmail, "sign-in").statusCode());
        assertEquals(new EmailCodeDelivery("SignIn", "en"), EMAIL_CODE_DELIVERIES.remove(existingEmail));
        var signedIn = post(login, "/email/sign-in", Map.of("email", existingEmail, "code", "123456"));
        assertEquals(200, signedIn.statusCode(), signedIn.body());

        var reset = browser();
        String recoveryEmail = "locale-" + email();
        USERS.add(recoveryEmail);
        assertEquals(200, code(reset, "email", recoveryEmail, "reset").statusCode());
        assertEquals(new EmailCodeDelivery("ForgotPassword", "en"), EMAIL_CODE_DELIVERIES.remove(recoveryEmail));
    }
    private static String email(){return "user-"+UUID.randomUUID()+"@example.test";}
    private String cookie(Browser browser){return browser.cookies.getCookieStore().getCookies().stream().filter(c->c.getName().equals("QF_SESSION")).map(HttpCookie::getValue).findFirst().orElseThrow();}

    @org.springframework.test.annotation.DirtiesContext(methodMode=org.springframework.test.annotation.DirtiesContext.MethodMode.BEFORE_METHOD)
    @Test void existingEmailRegistrationDoesNotBlameCorrectCode()throws Exception{
        var browser=browser();String email=email();USERS.add(email);
        assertEquals(200,code(browser,"email",email,"register").statusCode());
        var response=post(browser,"/register",Map.of("email",email,"password","Password123","code","123456"));
        assertEquals(409,response.statusCode(),response.body());
        assertEquals("LOGIN_ACCOUNT_EXISTS",JSON.readTree(response.body()).path("code").asText());
        assertEquals(0,credits.balance(browser.creator));
    }

    @org.springframework.test.annotation.DirtiesContext(methodMode=org.springframework.test.annotation.DirtiesContext.MethodMode.BEFORE_METHOD)
    @Test void rejectedPasswordCanRetryWithVerifiedCode()throws Exception{
        var browser=browser();String email=email();
        assertEquals(200,code(browser,"email",email,"register").statusCode());
        var rejected=post(browser,"/register",Map.of("email",email,"password","Rejected123","code","123456"));
        assertEquals("LOGIN_PASSWORD_REJECTED",JSON.readTree(rejected.body()).path("code").asText());
        var retried=post(browser,"/register",Map.of("email",email,"password","BetterPassword892","code","123456"));
        assertEquals(200,retried.statusCode(),retried.body());
    }

    @Test void passwordResetRevokesOldBusinessSession()throws Exception{
        var loggedIn=browser();String email=email();USERS.add(email);
        assertEquals(200,post(loggedIn,"/password/sign-in",Map.of("email",email,"password","correct-password")).statusCode());
        String oldToken=cookie(loggedIn);
        var recoveryBrowser=browser();
        assertEquals(200,code(recoveryBrowser,"email",email,"reset").statusCode());
        assertEquals(200,post(recoveryBrowser,"/password/reset",Map.of("email",email,"password","NewPassword123","code","123456")).statusCode());
        assertTrue(identity.resolve(oldToken).isEmpty(),"Password reset must revoke existing business sessions");
    }
    @org.springframework.test.annotation.DirtiesContext(methodMode=org.springframework.test.annotation.DirtiesContext.MethodMode.BEFORE_METHOD)
    @Test void failedSendPreservesPreviouslyValidCode()throws Exception{
        var b=browser();String email=email();
        assertEquals(200,code(b,"email",email,"register").statusCode());
        assertEquals(503,code(b,"email","unavailable-"+email,"register").statusCode());
        var result=post(b,"/register",Map.of("email",email,"password","Password123","code","123456"));
        assertEquals(200,result.statusCode(),result.body());
    }

    @org.springframework.test.annotation.DirtiesContext(methodMode=org.springframework.test.annotation.DirtiesContext.MethodMode.BEFORE_METHOD)
    @Test void sessionEndpointConfirmsGuestSourceAfterNativeLogin()throws Exception {
        String email=email();USERS.add(email);var first=browser();
        assertEquals(200,post(first,"/password/sign-in",Map.of("email",email,"password","correct-password")).statusCode());
        var guest=browser();assertEquals(200,code(guest,"email",email,"sign-in").statusCode());
        assertEquals(200,post(guest,"/email/sign-in",Map.of("email",email,"code","123456")).statusCode());
        var response=send(guest.client,"POST","/api/public/session",Map.of(),guest.csrf);
        assertEquals(200,response.statusCode(),response.body());
        assertEquals(first.creator,JSON.readTree(response.body()).path("creatorId").asText());
        assertEquals(guest.creator,JSON.readTree(response.body()).path("associatedGuestCreatorId").asText());
    }

    @Test void passwordLoginCompletesOidcRotatesSessionAndGrants19Once()throws Exception{
        var browser=browser();String email=email(),old=cookie(browser);USERS.add(email);
        var response=post(browser,"/password/sign-in",Map.of("email",email,"password","correct-password"));
        assertEquals(200,response.statusCode(),response.body());assertEquals("{\"authenticated\":true}",response.body());
        assertTrue(response.headers().firstValue("cache-control").orElse("").contains("no-store"));
        assertTrue(response.headers().allValues("set-cookie").stream().anyMatch(c->c.startsWith("QF_SESSION=")&&c.contains("HttpOnly")&&c.contains("SameSite=Lax")));
        assertTrue(identity.resolve(old).isEmpty());assertEquals(browser.creator,identity.resolve(cookie(browser)).orElseThrow());assertEquals(19,credits.balance(browser.creator));
        var second=browser();assertEquals(200,post(second,"/password/sign-in",Map.of("email",email,"password","correct-password")).statusCode());
        assertEquals(browser.creator,identity.resolve(cookie(second)).orElseThrow());assertEquals(19,credits.balance(browser.creator));
    }
    @Test void emailRegistrationRequiresVerifiedCodeAndSetsPasswordBeforeIdentification()throws Exception{
        var browser=browser();String email=email();assertEquals(200,code(browser,"email",email,"register").statusCode());
        var wrong=post(browser,"/register",Map.of("email",email,"password","correct-password","code","000000"));
        assertEquals(400,wrong.statusCode());assertEquals(0,credits.balance(browser.creator));
        var response=post(browser,"/register",Map.of("email",email,"password","correct-password","code","123456"));
        assertEquals(200,response.statusCode(),response.body());assertTrue(USERS.contains(email));assertEquals(19,credits.balance(browser.creator));
    }
    @Test void aPendingInteractionCannotReachAnotherIssuer() {
        String otherIssuer="http://localhost:"+PROVIDER.getAddress().getPort()+"/oidc";
        var snapshot=new LogtoNativeClient.Interaction.Snapshot(
                URI.create(otherIssuer).resolve("/").toString(),"state","nonce","verifier",List.of());
        var other=LogtoNativeClient.Interaction.restore(snapshot,otherIssuer);
        var client=new Fixture().nativeClient();
        int before=PROVIDER_REQUESTS.get();
        assertThrows(LogtoNativeClient.ProviderFailure.class,()->client.identify(other,"synthetic-verification"));
        assertEquals(before,PROVIDER_REQUESTS.get(),"A mismatched issuer must be rejected before the network call");
    }

    @Test void phoneOtpAndEmailOtpRegisterWithoutPasswordAndStayOnSameOrigin()throws Exception{
        var status=JSON.readTree(send(HttpClient.newHttpClient(),"GET","/api/public/auth/native/status",null,null).body());
        assertTrue(status.path("phoneEnabled").asBoolean());
        assertTrue(status.path("phoneInternationalEnabled").asBoolean());
        assertEquals("GB",status.path("phoneAllowedRegions").get(0).asText());
        assertEquals(1,status.path("phoneAllowedRegions").size());
        for(String channel:List.of("phone","email")){
            var browser=browser();String value="phone".equals(channel)?"+447400"+String.format("%06d",new Random().nextInt(1000000)):email();
            var sent=code(browser,channel,value,"sign-in");assertEquals(200,sent.statusCode(),sent.body());assertFalse(sent.body().contains("verificationId"));
            var response=post(browser,"/"+channel+"/sign-in",Map.of(channel,value,"code","123456"));
            assertEquals(200,response.statusCode(),response.body());assertTrue(response.headers().firstValue("location").isEmpty());assertEquals(19,credits.balance(browser.creator));
        }
    }
    @Test void resetRequiresBoundVerifiedCodeAndDoesNotLogInOrGrantCredits()throws Exception{
        var browser=browser();String email=email();USERS.add(email);String token=cookie(browser);
        assertEquals(200,code(browser,"email",email,"reset").statusCode());
        var response=post(browser,"/password/reset",Map.of("email",email,"password","new-password","code","123456"));
        assertEquals(200,response.statusCode(),response.body());assertTrue(response.body().contains("\"reset\":true"));assertEquals(token,cookie(browser));assertEquals(0,credits.balance(browser.creator));
        assertEquals(409,post(browser,"/password/reset",Map.of("email",email,"password","new-password","code","123456")).statusCode());
    }
    @Test void csrfIdentifierPurposeAndBrowserSessionAreEnforced()throws Exception{
        var first=browser();String email=email();int sent=SENT.get();
        assertEquals(403,send(first.client,"POST","/api/public/auth/native/code",Map.of("channel","email","identifier",email,"purpose","register"),null).statusCode());
        assertEquals(sent,SENT.get());assertEquals(200,code(first,"email",email,"register").statusCode());
        var second=browser();assertEquals(409,post(second,"/register",Map.of("email",email,"password","correct-password","code","123456")).statusCode());
        assertEquals(409,post(first,"/password/reset",Map.of("email",email,"password","correct-password","code","123456")).statusCode());
        assertEquals(0,credits.balance(first.creator));
        var other=browser();String original=email();assertEquals(200,code(other,"email",original,"register").statusCode());
        assertEquals(409,post(other,"/register",Map.of("email",email(),"password","correct-password","code","123456")).statusCode());
    }
    @Test void resendRateLimitCannotBeBypassedWithNewBrowserSession()throws Exception{
        String email=email();assertEquals(200,code(browser(),"email",email,"register").statusCode());
        var second=code(browser(),"email",email,"register");assertEquals(429,second.statusCode());assertEquals("60",second.headers().firstValue("retry-after").orElseThrow());
    }
    @Test void fiveWrongCodesInvalidateTheBrowserVerificationFlow()throws Exception{
        var browser=browser();String email=email();assertEquals(200,code(browser,"email",email,"sign-in").statusCode());
        for(int i=0;i<5;i++)assertEquals(400,post(browser,"/email/sign-in",Map.of("email",email,"code","000000")).statusCode());
        assertEquals(409,post(browser,"/email/sign-in",Map.of("email",email,"code","123456")).statusCode());
        assertEquals(0,credits.balance(browser.creator));
    }
    @Test void rejectedCodeSessionRequestsFreshVerificationWithoutReportingAnOutage()throws Exception{
        for(String stage:List.of("verify","identify")){
            var browser=browser();String email="rejected-session-"+stage+"-"+email();
            USERS.add(email);String token=cookie(browser);
            assertEquals(200,code(browser,"email",email,"sign-in").statusCode());
            var response=post(browser,"/email/sign-in",Map.of("email",email,"code","123456"));
            assertEquals(409,response.statusCode(),response.body());
            assertEquals("LOGIN_FLOW_EXPIRED",JSON.readTree(response.body()).path("code").asText());
            assertEquals(token,cookie(browser));assertEquals(0,credits.balance(browser.creator));
            assertFalse(response.body().contains(email));assertFalse(response.body().contains("123456"));
        }
    }
    @Test void passwordErrorsAreGenericAndSubmittedSecretsNeverAppearInResponses()throws Exception{
        var browser=browser();String email=email();String password="private-password-value";
        var response=post(browser,"/password/sign-in",Map.of("email",email,"password",password));
        assertEquals(401,response.statusCode());assertFalse(response.body().contains(email));assertFalse(response.body().contains(password));assertFalse(response.body().contains("Logto"));assertEquals(0,credits.balance(browser.creator));
    }
    @Test void invalidSignatureIssuerAudienceExpiryNonceStateAndProfileCannotAuthenticate()throws Exception{
        for(String invalid:List.of("signature","issuer","audience","expiry","nonce","state","unverified","different-email","different-sub","redirect")){
            var browser=browser();String email=invalid+"-"+UUID.randomUUID()+"@example.test";USERS.add(email);String token=cookie(browser);
            var response=post(browser,"/password/sign-in",Map.of("email",email,"password","correct-password"));
            assertTrue(response.statusCode()>=400,invalid+": "+response.body());assertEquals(token,cookie(browser));assertEquals(0,credits.balance(browser.creator),invalid);
        }
    }
    @Test void providerOutageIsCoalescedWithoutReportingDisabledLoginMethods() {
        var client=new Fixture().nativeClient();int before=PROVIDER_REQUESTS.get();
        EXPERIENCE_UNAVAILABLE=true;
        try {
            for(int i=0;i<100;i++)assertThrows(LogtoNativeClient.ProviderFailure.class,client::capabilities);
            assertEquals(1,PROVIDER_REQUESTS.get()-before,"An outage must not trigger a discovery request from every visitor");
        } finally {EXPERIENCE_UNAVAILABLE=false;}
        assertTrue(new Fixture().nativeClient().capabilities().emailCode());
    }

    /** Explicit isolated capacity run; never connects to production DB or any real identity/message provider. */
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.capacity.load",matches="true")
    @org.junit.jupiter.api.Timeout(value=5,unit=TimeUnit.MINUTES)
    @Test void summitThousandFirstTimeRegistrationsKeepCookiesAccountsAndCreditsIsolated()throws Exception {
        int count=1000;
        boolean american="phone".equals(System.getProperty("qf.auth.capacity.channel","email"));
        BRIDGE_PORT=port;
        var client=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
        var pool=Executors.newFixedThreadPool(24);
        var browsers=new ArrayList<CapacityBrowser>();
        var latencies=new java.util.concurrent.ConcurrentLinkedQueue<Long>();
        long started=System.nanoTime();int requestsBefore=PROVIDER_REQUESTS.get(),smsBefore=SMS_DELIVERIES.get();
        long selectorsBefore=selectorCount();
        try {
            var starts=new ArrayList<Future<CapacityBrowser>>();
            for(int i=0;i<count;i++) {
                final String address=american?"+1202555"+String.format("%04d",1000+i):"summit-"+UUID.randomUUID()+"@example.test";
                starts.add(pool.submit(()->{
                    var b=new CapacityBrowser(new CookieManager(null,CookiePolicy.ACCEPT_ALL),address);
                    b.csrf=JSON.readTree(capacitySend(client,b,"GET","/api/public/invite/status",null,null).body()).path("csrfToken").asText();
                    var admitted=capacitySend(client,b,"POST","/api/public/invite/enter",Map.of("code","QF-SUMMIT-FIXTURE-2026"),null);
                    assertEquals(200,admitted.statusCode(),admitted.body());
                    var guest=capacitySend(client,b,"POST","/api/public/session",Map.of(),null);assertEquals(200,guest.statusCode(),guest.body());
                    b.creator=JSON.readTree(guest.body()).path("creatorId").asText();
                    assertEquals(200,capacitySend(client,b,"GET","/api/public/auth/native/status",null,null).statusCode());
                    long before=System.nanoTime();
                    var sent=capacitySend(client,b,"POST","/api/public/auth/native/code",Map.of("channel",american?"phone":"email","identifier",address,"purpose",american?"sign-in":"register"),null);
                    latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before));assertEquals(200,sent.statusCode(),sent.body()+"; fixture interactions="+FLOWS.size()+", requests="+PROVIDER_REQUESTS.get());
                    return b;
                }));
            }
            for(var job:starts)browsers.add(job.get(120,TimeUnit.SECONDS));
            // All 1,000 provider interactions are retained simultaneously awaiting a code.
            assertTrue(selectorCount()-selectorsBefore<8,"Pending interactions must share HTTP clients, not create 1,000 selector threads");
            var finishes=new ArrayList<Future<?>>();
            for(int i=0;i<count;i++) {
                var b=browsers.get(i);final String phone=american?b.identifier.substring(1):"447400"+String.format("%06d",100000+i);
                finishes.add(pool.submit(()->{
                    try {
                        long before=System.nanoTime();
                        var result=capacitySend(client,b,"POST",american?"/api/public/auth/native/phone/sign-in":"/api/public/auth/native/register",
                            american?Map.of("phone",b.identifier,"code","123456"):Map.of("email",b.identifier,"password","SummitFixture892!","code","123456"),null);
                        latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before));assertEquals(200,result.statusCode(),result.body());
                        var state=capacitySend(client,b,"GET","/api/public/auth/native/status",null,null);assertEquals(200,state.statusCode(),state.body());
                        var profile=JSON.readTree(state.body());assertTrue(profile.path("authenticated").asBoolean());
                        if(american)assertTrue(profile.path("phoneMasked").asText().endsWith(b.identifier.substring(b.identifier.length()-4)),"Cookie/identity mix-up");
                        else assertEquals(b.identifier,profile.path("email").asText(),"Cookie/identity mix-up");
                        String session=b.cookies.getCookieStore().getCookies().stream().filter(c->c.getName().equals("QF_SESSION")).map(HttpCookie::getValue).findFirst().orElseThrow();
                        assertEquals(b.creator,identity.resolve(session).orElseThrow());
                        assertEquals(19,credits.balance(b.creator),"Each first-time attendee receives the grant exactly once");
                        var delivered=capacitySend(client,b,"POST","/api/public/auth/sms/deliver",Map.of("to",phone,"type","SignIn","payload",Map.of("code","123456"),"ip","203.0.113.1"),"Bearer fixture_bridge_secret_with_at_least_43_safe_characters");
                        assertEquals(200,delivered.statusCode(),delivered.body());
                    } catch(Exception error){throw new CompletionException(error);}
                }));
            }
            for(var job:finishes)job.get(120,TimeUnit.SECONDS);
            assertEquals(count,SMS_DELIVERIES.get()-smsBefore);
            var sorted=latencies.stream().sorted().toList();
            var report=Map.of("users",count,"channel",american?"US phone":"email","concurrency",24,"elapsedMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),
                "providerHttpRequests",PROVIDER_REQUESTS.get()-requestsBefore,"simulatedSmsDeliveries",SMS_DELIVERIES.get()-smsBefore,
                "nativeRequestP95Ms",sorted.get((int)(sorted.size()*0.95)),"simulatedProviderDelayMs",50,"environment","local H2 + simulated identity/SMS; not production capacity acceptance");
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/auth-summit-load.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        } finally {pool.shutdownNow();BRIDGE_PORT=0;}
    }
    private static final class CapacityBrowser {
        final CookieManager cookies;final String identifier;String csrf,creator;
        CapacityBrowser(CookieManager cookies,String identifier){this.cookies=cookies;this.identifier=identifier;}
    }
    private HttpResponse<String> capacitySend(HttpClient client,CapacityBrowser b,String method,String path,Object data,String authorization)throws Exception {
        return capacitySend(port,client,b,method,path,data,authorization);
    }
    private HttpResponse<String> capacitySend(int target,HttpClient client,CapacityBrowser b,String method,String path,Object data,String authorization)throws Exception {
        var uri=URI.create("http://127.0.0.1:"+target+path);var builder=HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(30));
        if(b.csrf!=null)builder.header("X-XSRF-TOKEN",b.csrf);
        if(authorization!=null)builder.header("Authorization",authorization);
        if(data!=null)builder.header("Content-Type","application/json");
        b.cookies.get(uri,Map.of()).forEach((name,values)->values.forEach(value->builder.header(name,value)));
        var response=client.send(builder.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(data))).build(),HttpResponse.BodyHandlers.ofString());
        b.cookies.put(uri,response.headers().map());return response;
    }
    private static long selectorCount(){return Thread.getAllStackTraces().keySet().stream().filter(t->t.getName().startsWith("HttpClient-")&&t.getName().endsWith("SelectorManager")).count();}

    private static final long SECOND=1_000_000_000L;
    private static final class VenueArrival {
        long scheduled,started=-1,sent=-1,signed=-1,checked=-1;
        String error="";
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    void googleRegistrationUsesLocalOidcAndPreservesTheSameOwnerOnReturn()throws Exception{
        var router=routers.getObject();
        var guest=identity.create();
        String address="new-google@gmail.com";
        String credential="fixture.google.proof";
        assertEquals("LOGIN_ACCOUNT_REVIEW",assertThrows(com.qingfeng.music.common.exception.DomainException.class,
            ()->router.signInWithGoogle(guest.token(),guest.creatorId(),"cloud-google",address,credential,"fixture-google")).code());
        assertEquals("LOGIN_UNAVAILABLE",assertThrows(com.qingfeng.music.common.exception.DomainException.class,
            ()->router.signInWithGoogle(guest.token(),guest.creatorId(),"unknown-google",address,credential,"fixture-google")).code());
        assertFalse(VENUE_LOCAL_USERS.contains(address));
        var signed=router.signInWithGoogle(guest.token(),guest.creatorId(),"new-google",address,credential,"fixture-google");
        assertEquals(guest.creatorId(),signed.creatorId());
        assertTrue(VENUE_LOCAL_USERS.contains(address));
        assertFalse(USERS.contains(address));
        var returning=identity.create();
        venueRegistrationOpen=false;
        try {
            assertEquals(signed.creatorId(),router.signInWithGoogle(returning.token(),returning.creatorId(),
                "new-google",address,credential,"fixture-google").creatorId());

            var emailBrowser=browser();
            assertNotEquals(signed.creatorId(),emailBrowser.creator());
            venueHttp("send email OTP after Google registration",code(emailBrowser,"email",address,"sign-in"),200);
            venueHttp("verify email OTP after Google registration",post(emailBrowser,"/email/sign-in",
                Map.of("email",address,"code","123456")),200);
            assertEquals(signed.creatorId(),identity.resolve(cookie(emailBrowser)).orElseThrow());
            assertEquals(0,credits.balance(emailBrowser.creator()),"OTP must not reward the separate browser's guest");
        } finally {
            venueRegistrationOpen=true;
        }
        String localIssuer=issuerAt(VENUE_LOCAL.getAddress().getPort());
        String localSubject=LogtoAccountRouter.subjectHash(localIssuer,subject(address));
        String owner=signed.creatorId();
        assertEquals(List.of(List.of(localIssuer,localSubject,localSubject)),db.query(
            "SELECT issuer,subject_hash,canonical_hash FROM logto_login_route WHERE creator_id=?",
            (row,n)->List.of(row.getString(1),row.getString(2),row.getString(3)),owner));
        assertEquals(List.of(List.of(localSubject,owner)),db.query(
            "SELECT subject_hash,creator_id FROM creator_oidc_identity WHERE LOWER(email)=LOWER(?)",
            (row,n)->List.of(row.getString(1),row.getString(2)),address));
        assertFalse(USERS.contains(address));
        assertEquals(List.of(19L),db.queryForList(
            "SELECT amount FROM credit_ledger WHERE owner_id=? AND reference_id=?",Long.class,owner,"first-login:"+owner));
        assertEquals(19,credits.balance(owner));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.cn-gb",matches="true")
    void chinaAndGreatBritainCanRegisterOnLocalWhileUsIsRejectedBeforeSending()throws Exception{
        BRIDGE_PORT=port;
        try{
            var client=HttpClient.newHttpClient();
            for(String number:List.of("+8613800138000","+447400123456")){
                var browser=venueBrowser(client,number);
                venueHttp("send regional SMS",capacitySend(client,browser,"POST","/api/public/auth/native/code",
                    Map.of("channel","phone","identifier",number,"purpose","sign-in"),null),200);
                venueHttp("verify regional SMS",capacitySend(client,browser,"POST","/api/public/auth/native/phone/sign-in",
                    Map.of("phone",number,"code","123456"),null),200);
                assertTrue(VENUE_LOCAL_USERS.contains(number.substring(1)));
                assertFalse(USERS.contains(number.substring(1)));
                assertEquals(19,credits.balance(browser.creator));
            }
            var visitor=venueBrowser(client,"+12025550123");
            int sent=SENT.get();
            var blocked=capacitySend(client,visitor,"POST","/api/public/auth/native/code",
                Map.of("channel","phone","identifier","+12025550123","purpose","sign-in"),null);
            venueHttp("unsupported region",blocked,400);
            assertEquals("LOGIN_REGION_UNAVAILABLE",JSON.readTree(blocked.body()).path("code").asText());
            assertEquals(sent,SENT.get());
        }finally{BRIDGE_PORT=0;}
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    void busyDirectoryDoesNotStartTheRecipientSendCooldown() throws Exception {
        var client=HttpClient.newHttpClient();
        String address="busy-before-code@example.test";
        var browser=venueBrowser(client,address);
        int sent=SENT.get();
        busyVenueContact=address;
        try {
            var response=capacitySend(client,browser,"POST","/api/public/auth/native/code",
                Map.of("channel","email","identifier",address,"purpose","sign-in"),null);
            venueHttp("defer sending while the directory is busy",response,429);
            assertEquals("LOGIN_DIRECTORY_BUSY",JSON.readTree(response.body()).path("code").asText());
            assertEquals("2",response.headers().firstValue("Retry-After").orElseThrow());
            assertEquals(sent,SENT.get());
        } finally {
            busyVenueContact=null;
        }
        venueCode(client,browser,200);
        venueCode(client,browser,429);
        assertEquals(sent+1,SENT.get());
        venueCheck(client,browser,address,browser.creator,19);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    void busyDirectoryKeepsVerifiedCodeAndDoesNotCreateAUser() throws Exception {
        var client=HttpClient.newHttpClient();
        String address="busy-directory@example.test";
        var browser=venueBrowser(client,address);
        venueCode(client,browser,200);
        int sent=SENT.get();
        busyVenueContact=address;
        try {
            for(int i=0;i<15;i++){
                var response=capacitySend(client,browser,"POST","/api/public/auth/native/email/sign-in",
                    Map.of("email",address,"code","123456"),null);
                venueHttp("defer verified registration while the directory is busy",response,429);
                assertEquals("LOGIN_DIRECTORY_BUSY",JSON.readTree(response.body()).path("code").asText());
                assertEquals("2",response.headers().firstValue("Retry-After").orElseThrow());
            }
            assertFalse(VENUE_LOCAL_USERS.contains(address));
            assertEquals(0,credits.balance(browser.creator));
        } finally {
            busyVenueContact=null;
        }
        venueCheck(client,browser,address,browser.creator,19);
        assertEquals(sent,SENT.get());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    void venueRegistrationCanResumeAfterCloudLookupRecovers()throws Exception {
        var client=HttpClient.newHttpClient();
        String address="pending-new-venue@example.test";
        var browser=venueBrowser(client,address);
        venueCode(client,browser,200);
        unavailableVenueContact=address;
        try {
            var response=capacitySend(client,browser,"POST","/api/public/auth/native/email/sign-in",
                Map.of("email",address,"code","123456"),null);
            assertFalse(VENUE_LOCAL_USERS.contains(address),"Unknown ownership must block new accounts");
            assertEquals(0,credits.balance(browser.creator));
            assertEquals(503,response.statusCode());
            assertEquals("LOGIN_UNAVAILABLE",JSON.readTree(response.body()).path("code").asText());
        } finally {
            unavailableVenueContact="";
        }
        venueCheck(client,browser,address,browser.creator,19);
        assertTrue(VENUE_LOCAL_USERS.contains(address));
        assertFalse(USERS.contains(address));
        var replay=capacitySend(client,browser,"POST","/api/public/auth/native/email/sign-in",
            Map.of("email",address,"code","123456"),null);
        assertEquals(409,replay.statusCode());
        assertEquals(19,credits.balance(browser.creator),"A repeated verification cannot grant credits again");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    void pausingNewRegistrationPreservesBothExistingProvidersAndAllowsSafeResume()throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(venueSettings().containsKey("spring.data.redis.port"));
        var client=HttpClient.newHttpClient();
        String local="rollout-local-returning@example.test";
        String cloud="rollout-cloud-returning@example.test";
        String waiting="rollout-in-flight@example.test";
        USERS.add(cloud);

        var localSignUp=venueBrowser(client,local);
        venueCode(client,localSignUp,200);
        venueCheck(client,localSignUp,local,localSignUp.creator,19);
        var pending=venueBrowser(client,waiting);
        venueCode(client,pending,200);

        String localHash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(local.getBytes(StandardCharsets.UTF_8)));
        fixtureRedis.delete("qingfeng:{native-login-budget}:cooldown:"+localHash);
        venueRegistrationOpen=false;
        try {
            var returning=venueBrowser(client,local);
            venueCode(client,returning,200);
            venueCheck(client,returning,local,localSignUp.creator,19);
            var cloudBrowser=venueBrowser(client,cloud);
            venueCode(client,cloudBrowser,200);
            venueCheck(client,cloudBrowser,cloud,cloudBrowser.creator,0);
            assertTrue(USERS.contains(cloud));
            assertFalse(VENUE_LOCAL_USERS.contains(cloud));

            String startedDuringPause="rollout-started-during-pause@example.test";
            var newBrowser=venueBrowser(client,startedDuringPause);
            venueCode(client,newBrowser,200);
            var blocked=capacitySend(client,newBrowser,"POST","/api/public/auth/native/email/sign-in",
                Map.of("email",startedDuringPause,"code","123456"),null);
            venueHttp("paused after verifying contact",blocked,503);
            assertEquals("LOGIN_REGISTRATION_CLOSED",JSON.readTree(blocked.body()).path("code").asText());
            assertFalse(VENUE_LOCAL_USERS.contains(startedDuringPause));

            for(int i=0;i<6;i++) {
                var denied=capacitySend(client,pending,"POST","/api/public/auth/native/email/sign-in",
                    Map.of("email",waiting,"code","123456"),null);
                venueHttp("pause after sending",denied,503);
                assertEquals("LOGIN_REGISTRATION_CLOSED",JSON.readTree(denied.body()).path("code").asText());
            }
            assertFalse(VENUE_LOCAL_USERS.contains(waiting));
            assertEquals(0,credits.balance(pending.creator));
        } finally {
            venueRegistrationOpen=true;
        }
        VENUE_ADMISSIONS_BEFORE_PAUSE.set(1);
        try {
            var blocked=capacitySend(client,pending,"POST","/api/public/auth/native/email/sign-in",
                Map.of("email",waiting,"code","123456"),null);
            venueHttp("pause on final gate before provider writes the account",blocked,503);
            assertEquals("LOGIN_REGISTRATION_CLOSED",JSON.readTree(blocked.body()).path("code").asText());
            assertFalse(VENUE_LOCAL_USERS.contains(waiting));
        } finally {
            VENUE_ADMISSIONS_BEFORE_PAUSE.set(-1);
        }
        venueCheck(client,pending,waiting,pending.creator,19);
        var replay=capacitySend(client,pending,"POST","/api/public/auth/native/email/sign-in",
            Map.of("email",waiting,"code","123456"),null);
        assertEquals(409,replay.statusCode());
        assertEquals(19,credits.balance(pending.creator));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.migration-fixture",matches="true")
    void verifiedMigrationKeepsTheCloudBusinessOwnerWorkAndCredits()throws Exception {
        var client=HttpClient.newHttpClient();
        String address="migration-venue@example.test";
        USERS.add(address);
        var oldBrowser=venueBrowser(client,address);
        venueHttp("old Cloud password",capacitySend(client,oldBrowser,"POST","/api/public/auth/native/password/sign-in",
            Map.of("email",address,"password","correct-password"),null),200);
        String owner=oldBrowser.creator;
        credits.credit(owner,7,"route-migration-fixture");
        var work=works.create(owner,new com.qingfeng.music.work.api.WorkApi.Draft("歌手","峰会","欢迎","验证","民谣","账户作品"));
        VENUE_LOCAL_USERS.add(address);
        String local=issuerAt(VENUE_LOCAL.getAddress().getPort());
        venueMigration=new VenueMigration(LogtoAccountRouter.subjectHash(issuer(),subject(address)),
            LogtoAccountRouter.subjectHash(local,subject(address)),owner);
        try{
            venueHttp("migration code",capacitySend(client,oldBrowser,"POST","/api/public/auth/native/code",
                Map.of("channel","email","identifier",address,"purpose","migration"),null),200);
            venueHttp("confirm migration",capacitySend(client,oldBrowser,"POST","/api/public/auth/native/migration",
                Map.of("email",address,"code","123456"),null),200);
            venueProfile(client,oldBrowser,address,owner,7);
            var returning=venueBrowser(client,address);
            venueHttp("return to local",capacitySend(client,returning,"POST","/api/public/auth/native/password/sign-in",
                Map.of("email",address,"password","correct-password"),null),200);
            venueProfile(client,returning,address,owner,7);
            assertEquals(work.id(),works.get(owner,work.id()).id());
        }finally{venueMigration=null;}
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.canary",matches="true")
    void canaryUsesSharedStateOnlyForApprovedEmailsAndRetainsTheLegacyPath() throws Exception {
        var client=HttpClient.newHttpClient();
        String outside="legacy-outside-canary@example.test";
        var ordinary=venueBrowser(client,outside);
        venueCode(client,ordinary,200);
        venueCheck(client,ordinary,outside,ordinary.creator,19);
        assertTrue(USERS.contains(outside));
        assertFalse(VENUE_LOCAL_USERS.contains(outside));

        String approved="canary-new@example.test";
        var browser=venueBrowser(client,approved);
        if(Boolean.getBoolean("qf.auth.venue.canary.paused")){
            int sends=SENT.get();
            venueCode(client,browser,503);
            assertEquals(sends,SENT.get());
            assertFalse(USERS.contains(approved));
            assertFalse(VENUE_LOCAL_USERS.contains(approved));
            return;
        }

        fixtureRedis.opsForValue().set(CANARY_LEASE_KEY,"open");
        venueCode(client,browser,503);
        fixtureRedis.opsForValue().set(CANARY_LEASE_KEY,"open",java.time.Duration.ofMinutes(2));
        String old="canary-old@example.test";
        USERS.add(old);
        var former=venueBrowser(client,old);
        venueCode(client,former,200);
        venueCheck(client,former,old,former.creator,0);
        assertFalse(VENUE_LOCAL_USERS.contains(old));

        venueCode(client,browser,200);
        try(var peer=venuePeer()){
            assertNotNull(peer,"The canary fixture requires an isolated shared Redis");
            int peerPort=((WebServerApplicationContext)peer).getWebServer().getPort();
            venueSignIn(peerPort,client,browser,approved);
            venueProfile(client,browser,approved,browser.creator,19);
            venueHttp("reject a used canary code",capacitySend(client,browser,"POST",
                "/api/public/auth/native/email/sign-in",Map.of("email",approved,"code","123456"),null),409);

            int sends=SENT.get();
            assertTrue(fixtureRedis.delete(CANARY_LEASE_KEY));
            var retry=venueBrowser(client,approved);
            venueCode(client,retry,503);
            venueHttp("pause observed by the second node",capacitySend(peerPort,client,retry,"POST",
                "/api/public/auth/native/code",Map.of("channel","email","identifier",approved,"purpose","sign-in"),null),503);
            var unaffected=venueBrowser(client,"legacy-after-pause@example.test");
            venueCode(client,unaffected,200);
            venueCheck(client,unaffected,unaffected.identifier,unaffected.creator,19);
            assertEquals(sends+1,SENT.get());
        }
        assertFalse(USERS.contains(approved));
        assertTrue(VENUE_LOCAL_USERS.contains(approved));
        assertEquals(19,credits.balance(browser.creator));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.orphan-recovery",matches="true")
    void quarantinedLocalIdentityRecoversOnlyWithPinnedSignedOtpAndGrantsOnce() throws Exception {
        var router=routers.getObject();
        var locator=LogtoAccountRouter.Locator.of("email",RECOVERY_EMAIL);
        var client=HttpClient.newHttpClient();
        int countBefore=SENT.get();
        assertEquals(LogtoAccountRouter.Kind.REVIEW,router.resolveEmailOtp(locator).kind(),"Missing provider identity cannot be replaced");
        VENUE_LOCAL_USERS.add(RECOVERY_EMAIL);
        try {
            assertEquals(LogtoAccountRouter.Kind.REVIEW,router.resolveEmailOtp(locator).kind(),"Closed lease cannot recover");
            fixtureRedis.opsForValue().set(CANARY_LEASE_KEY,"open",java.time.Duration.ofMinutes(4));
            assertEquals(LogtoAccountRouter.Kind.REVIEW,router.resolve(locator).kind(),"Other entry points cannot recover");
            USERS.add(RECOVERY_EMAIL);
            assertEquals(LogtoAccountRouter.Kind.REVIEW,router.resolveEmailOtp(locator).kind(),"Cloud collision blocks recovery");
            USERS.remove(RECOVERY_EMAIL);
            unavailableVenueContact=RECOVERY_EMAIL;
            assertEquals(LogtoAccountRouter.Kind.UNKNOWN,router.resolveEmailOtp(locator).kind(),"Incomplete Cloud directory blocks recovery");
            unavailableVenueContact="";
            var pending=router.resolveEmailOtp(locator);
            assertEquals(LogtoAccountRouter.Kind.RECOVERY,pending.kind());
            var boundBrowser=venueBrowser(client,RECOVERY_EMAIL);
            db.update("INSERT INTO creator_phone_binding(subject_hash,creator_id,phone_masked) VALUES(?,?,'****1234')",
                LogtoAccountRouter.subjectHash(issuer(),"fixture-phone"),boundBrowser.creator);
            String boundSession=boundBrowser.cookies.getCookieStore().getCookies().stream().filter(c->c.getName().equals("QF_SESSION"))
                .findFirst().orElseThrow().getValue();
            var conflict=assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->router.complete(
                locator,pending,boundSession,boundBrowser.creator,subject(RECOVERY_EMAIL),RECOVERY_EMAIL,null,"fixture"));
            assertEquals("LOGIN_ACCOUNT_REVIEW",conflict.code());
            assertEquals(0,credits.balance(boundBrowser.creator));
            assertEquals(countBefore,SENT.get());

            var wrong=venueBrowser(client,RECOVERY_EMAIL);
            venueCode(client,wrong,200);
            wrongRecoverySubject=true;
            try {
                var rejected=capacitySend(client,wrong,"POST","/api/public/auth/native/email/sign-in",
                    Map.of("email",RECOVERY_EMAIL,"code","123456"),null);
                venueHttp("different signed subject",rejected,409);
                assertEquals("LOGIN_ACCOUNT_REVIEW",JSON.readTree(rejected.body()).path("code").asText());
                assertEquals(0,credits.balance(wrong.creator));
                assertEquals(LogtoAccountRouter.Kind.RECOVERY,router.resolveEmailOtp(locator).kind());
            }finally{wrongRecoverySubject=false;}

            try(var peer=venuePeer()){
                assertNotNull(peer,"Recovery requires a separate Redis-backed API node");
                int peerPort=((WebServerApplicationContext)peer).getWebServer().getPort();
                var guest=venueBrowser(client,RECOVERY_EMAIL);
                venueHttp("fresh recovery code",capacitySend(peerPort,client,guest,"POST","/api/public/auth/native/code",
                    Map.of("channel","email","identifier",RECOVERY_EMAIL,"purpose","sign-in"),null),200);
                venueSignIn(client,guest,RECOVERY_EMAIL);
                venueProfile(client,guest,RECOVERY_EMAIL,guest.creator,19);
                var replay=capacitySend(peerPort,client,guest,"POST","/api/public/auth/native/email/sign-in",
                    Map.of("email",RECOVERY_EMAIL,"code","123456"),null);
                venueHttp("recovery replay",replay,409);
                assertEquals(19,credits.balance(guest.creator));
                var bound=router.resolveEmailOtp(locator);
                assertEquals(LogtoAccountRouter.Kind.LOCAL,bound.kind());
                assertEquals(guest.creator,bound.owner());
            }
            assertFalse(USERS.contains(RECOVERY_EMAIL));
            assertTrue(VENUE_LOCAL_USERS.contains(RECOVERY_EMAIL));
            assertEquals(countBefore+2,SENT.get());
            assertEquals(2,FLOWS.values().stream().filter(flow->RECOVERY_EMAIL.equals(flow.value)&&"SignIn".equals(flow.event)).count());
        }finally{
            fixtureRedis.delete(CANARY_LEASE_KEY);
            USERS.remove(RECOVERY_EMAIL);
            VENUE_LOCAL_USERS.remove(RECOVERY_EMAIL);
            unavailableVenueContact="";
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.failover",matches="true")
    void emailVerificationSurvivesSendingNodeShutdown() throws Exception {
        var client=HttpClient.newHttpClient();
        String address="node-loss-venue@example.test";
        var browser=venueBrowser(client,address);
        int codesBefore=SENT.get();
        int sendingPort;
        try(var sender=venuePeer()){
            assertNotNull(sender,"The failover fixture requires an isolated shared Redis");
            sendingPort=((WebServerApplicationContext)sender).getWebServer().getPort();
            venueHttp("send on the departing node",capacitySend(sendingPort,client,browser,"POST",
                "/api/public/auth/native/code",Map.of("channel","email","identifier",address,"purpose","sign-in"),null),200);
        }

        var departedNode=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+sendingPort+"/api/public/auth/native/status"))
            .timeout(java.time.Duration.ofSeconds(2)).GET().build();
        assertThrows(java.net.ConnectException.class,()->HttpClient.newHttpClient()
            .send(departedNode,HttpResponse.BodyHandlers.discarding()));
        venueCheck(client,browser,address,browser.creator,19);
        venueHttp("reject replay on the surviving node",capacitySend(client,browser,"POST",
            "/api/public/auth/native/email/sign-in",Map.of("email",address,"code","123456"),null),409);
        assertEquals(codesBefore+1,SENT.get());
        assertEquals(19,credits.balance(browser.creator));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="qf.auth.venue.enabled",matches="true")
    @org.junit.jupiter.api.Timeout(value=8,unit=TimeUnit.MINUTES)
    void summitVenueEmailArrivalSchedule()throws Exception {
        boolean singleNode=Boolean.getBoolean("qf.auth.venue.single-node");
        if(singleNode)assertTrue(venueSettings().containsKey("spring.data.redis.port"),
            "Single-node capacity requires an isolated Redis");
        try(var peer=singleNode?null:venuePeer()){
            int verificationPort=peer==null?port:((WebServerApplicationContext)peer).getWebServer().getPort();
            runVenueSchedule(verificationPort);
        }
    }
    private void runVenueSchedule(int verificationPort)throws Exception {
        var client=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
        String old="old-venue-user@example.test";
        String conflict="conflict-venue-user@example.test";
        USERS.addAll(Set.of(old,conflict));
        VENUE_LOCAL_USERS.add(conflict);
        var first=venueBrowser(client,old);
        venueCode(client,first,200);
        venueCheck(client,first,old,first.creator,0);
        var returning=venueBrowser(client,old);
        venueHttp("returning Cloud login",capacitySend(client,returning,"POST","/api/public/auth/native/password/sign-in",
            Map.of("email",old,"password","correct-password"),null),200);
        venueProfile(client,returning,old,first.creator,0);
        int otpBeforeChecks=SENT.get();
        venueCode(client,venueBrowser(client,conflict),409);
        venueCode(client,venueBrowser(client,"unknown-venue-user@example.test"),503);
        assertEquals(otpBeforeChecks,SENT.get(),"Unknown or conflicting accounts must not receive codes");
        assertEquals(Set.of(conflict),VENUE_LOCAL_USERS,"The existing Cloud account must stay on Cloud");

        var pool=new ScheduledThreadPoolExecutor(24);
        pool.prestartAllCoreThreads();
        var arrivals=new VenueArrival[1000];
        var done=new CompletableFuture<?>[arrivals.length];
        Set<String> owners=ConcurrentHashMap.newKeySet();
        int codesBefore=SENT.get();
        venueZero=System.nanoTime()+2*SECOND;
        try {
            for(int i=0;i<arrivals.length;i++) {
                final int ordinal=i;
                var arrival=new VenueArrival();
                arrivals[i]=arrival;
                var result=new CompletableFuture<Void>();
                done[i]=result;
                arrival.scheduled=i<200?i*SECOND/20:10*SECOND+(i-200)*290*SECOND/800;
                pool.schedule(()->{
                    arrival.started=System.nanoTime()-venueZero;
                    try {
                        String address="new-venue-"+ordinal+"@example.test";
                        var browser=venueBrowser(client,address);
                        venueCode(client,browser,200);
                        arrival.sent=System.nanoTime()-venueZero;
                        pool.schedule(()->{
                            try{
                                venueSignIn(verificationPort,client,browser,address);
                                arrival.signed=System.nanoTime()-venueZero;
                                venueProfile(client,browser,address,browser.creator,19);
                                assertTrue(owners.add(browser.creator),"Duplicate business owner");
                                arrival.checked=System.nanoTime()-venueZero;
                            }catch(Throwable error){arrival.error=error.toString();}
                            finally{result.complete(null);}
                        },7+ordinal%5,TimeUnit.SECONDS);
                    }catch(Throwable error){arrival.error=error.toString();result.complete(null);}
                },Math.max(0,venueZero+arrival.scheduled-System.nanoTime()),TimeUnit.NANOSECONDS);
            }
            CompletableFuture.allOf(done).get(340,TimeUnit.SECONDS);
            venueReport(arrivals,owners.size(),SENT.get()-codesBefore,verificationPort!=port);
        } finally {pool.shutdownNow();venueZero=0;}
    }

    private CapacityBrowser venueBrowser(HttpClient client,String address)throws Exception {
        var browser=new CapacityBrowser(new CookieManager(null,CookiePolicy.ACCEPT_ALL),address);
        var status=capacitySend(client,browser,"GET","/api/public/invite/status",null,null);
        venueHttp("gate status",status,200);
        browser.csrf=JSON.readTree(status.body()).path("csrfToken").asText();
        venueHttp("invite",capacitySend(client,browser,"POST","/api/public/invite/enter",Map.of("code","QF-SUMMIT-FIXTURE-2026"),null),200);
        var session=capacitySend(client,browser,"POST","/api/public/session",Map.of(),null);
        venueHttp("guest session",session,200);
        browser.creator=JSON.readTree(session.body()).path("creatorId").asText();
        assertFalse(browser.creator.isEmpty());
        venueHttp("native status",capacitySend(client,browser,"GET","/api/public/auth/native/status",null,null),200);
        return browser;
    }

    private void venueCode(HttpClient client,CapacityBrowser browser,int expected)throws Exception {
        venueHttp("send code",capacitySend(client,browser,"POST","/api/public/auth/native/code",
            Map.of("channel","email","identifier",browser.identifier,"purpose","sign-in"),null),expected);
    }

    private void venueSignIn(HttpClient client,CapacityBrowser browser,String email)throws Exception {
        venueSignIn(port,client,browser,email);
    }
    private void venueSignIn(int target,HttpClient client,CapacityBrowser browser,String email)throws Exception {
        venueHttp("verify code",capacitySend(target,client,browser,"POST","/api/public/auth/native/email/sign-in",
            Map.of("email",email,"code","123456"),null),200);
    }

    private void venueProfile(HttpClient client,CapacityBrowser browser,String email,String owner,int welcome)throws Exception {
        var state=capacitySend(client,browser,"GET","/api/public/auth/native/status",null,null);
        venueHttp("signed-in status",state,200);
        var profile=JSON.readTree(state.body());
        assertTrue(profile.path("authenticated").asBoolean(),"Missing authenticated status");
        assertTrue(email.equals(profile.path("email").asText()),"Wrong authenticated identity");
        String session=browser.cookies.getCookieStore().getCookies().stream().filter(c->c.getName().equals("QF_SESSION"))
            .map(HttpCookie::getValue).findFirst().orElseThrow();
        assertTrue(owner.equals(identity.resolve(session).orElseThrow()),"Wrong business owner");
        assertEquals(welcome,credits.balance(owner),"Unexpected welcome balance");
    }

    private void venueCheck(HttpClient client,CapacityBrowser browser,String email,String owner,int welcome)throws Exception {
        venueSignIn(client,browser,email);
        venueProfile(client,browser,email,owner,welcome);
    }

    private static void venueHttp(String step,HttpResponse<String> response,int expected){
        assertEquals(expected,response.statusCode(),step);
    }

    private static void trackVenueRequest(Queue<Long> timeline){
        long anchor=venueZero;
        if(anchor!=0) {
            long time=System.nanoTime()-anchor;
            if(time>=0)timeline.add(time);
        }
    }

    private static long maxVenueRequestsInTenSeconds(Queue<Long> timeline){
        var ordered=timeline.stream().sorted().toList();
        int start=0,max=0;
        for(int end=0;end<ordered.size();end++){
            while(ordered.get(end)-ordered.get(start)>=10*SECOND)start++;
            max=Math.max(max,end-start+1);
        }
        return max;
    }

    private static void venueReport(VenueArrival[] arrivals,int owners,int codes,boolean crossNode)throws Exception {
        int[] startsBySecond=new int[300];
        int[] codesBySecond=new int[320];
        var counters=new LinkedHashMap<String,Object>();
        var sendLatency=new ArrayList<Long>();
        var verificationLatency=new ArrayList<Long>();
        var errors=new LinkedHashMap<String,Integer>();
        try(var out=Files.newBufferedWriter(Path.of("target/ny-venue-arrivals.csv"))){
            out.write("ordinal,scheduled_ns,started_ns,code_accepted_ns,authenticated_ns,owner_checked_ns\n");
            for(int i=0;i<arrivals.length;i++){
                var a=arrivals[i];
                if(a.started>=0&&a.started<300*SECOND)startsBySecond[(int)(a.started/SECOND)]++;
                if(a.sent>=0){
                    if(a.sent<320*SECOND)codesBySecond[(int)(a.sent/SECOND)]++;
                    sendLatency.add(a.sent-a.started);
                }
                if(a.signed>=0)verificationLatency.add(a.signed-a.sent-(7+i%5)*SECOND);
                if(!a.error.isEmpty())errors.merge(a.error,1,Integer::sum);
                out.write(i+","+a.scheduled+","+a.started+","+a.sent+","+a.signed+","+a.checked+"\n");
            }
        }
        int starts=Arrays.stream(startsBySecond).sum();
        int firstTen=Arrays.stream(startsBySecond,0,10).sum();
        int cloudNew=USERS.size()-2,localNew=VENUE_LOCAL_USERS.size()-1;
        counters.put("environment",crossNode?"Two API nodes on one host, one H2 and one loopback Redis; code sent on A and verified on B"
            :Boolean.getBoolean("qf.auth.venue.single-node")?"Single API node with H2 and loopback Redis":"Single API node with H2");
        counters.put("providers","Two loopback OIDC protocol fixtures with 50ms processing delays; synthetic directories; no external email");
        counters.put("arrivalsIn300Seconds",starts);
        counters.put("firstTenSecondArrivals",firstTen);
        counters.put("firstTenArrivalsEachSecond",Arrays.copyOf(startsBySecond,10));
        counters.put("startsEachSecond",startsBySecond);
        counters.put("codesAcceptedEachSecond",codesBySecond);
        counters.put("codesSentInFixture",codes);
        counters.put("distinctOwnersWithExpectedIdentityAndWelcomeCredits",owners);
        counters.put("newCloudUsers",cloudNew);
        counters.put("newSelfHostedFixtureUsers",localNew);
        counters.put("cloudDirectoryLookups",VENUE_CLOUD_LOOKUPS.size());
        counters.put("cloudDirectoryMaxRolling10Seconds",maxVenueRequestsInTenSeconds(VENUE_CLOUD_LOOKUPS));
        counters.put("cloudOidcRequests",VENUE_CLOUD_AUTH.size());
        counters.put("selfHostedOidcRequests",VENUE_LOCAL_AUTH.size());
        counters.put("selfHostedOidcMaxRolling10Seconds",maxVenueRequestsInTenSeconds(VENUE_LOCAL_AUTH));
        counters.put("codeAcceptanceFromArrivalP95Ms",venueP95(sendLatency));
        counters.put("verifyToAuthenticatedP95MsExcludingSimulatedCodeEntryDelay",venueP95(verificationLatency));
        counters.put("checkedWithin300Seconds",Arrays.stream(arrivals).filter(a->a.checked>=0&&a.checked<300*SECOND).count());
        counters.put("lastOwnerCheckMs",Arrays.stream(arrivals).mapToLong(a->a.checked).max().orElse(-1)/1_000_000);
        counters.put("preflight","Cloud-only identity binds on first visit and reuses its business owner; conflict and UNKNOWN stop before sending");
        counters.put("errors",errors);
        Files.writeString(Path.of("target/ny-venue-login.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(counters));
        assertTrue(errors.isEmpty(),errors.toString());
        assertEquals(1000,starts);
        assertEquals(200,firstTen);
        assertEquals(1000,codes);
        assertEquals(1000,owners);
        assertEquals(1000,localNew);
        assertEquals(0,cloudNew);
        assertEquals(2000,VENUE_CLOUD_LOOKUPS.size());
    }

    private static double venueP95(List<Long> latency){
        if(latency.isEmpty())return -1;
        latency.sort(Long::compare);
        return latency.get((int)Math.ceil(latency.size()*0.95)-1)/1_000_000.0;
    }

    private static void handle(HttpExchange x)throws Exception{
        PROVIDER_REQUESTS.incrementAndGet();
        int requestPort=x.getLocalAddress().getPort();
        boolean venueLocal=VENUE_LOCAL!=null&&VENUE_LOCAL.getAddress().getPort()==requestPort;
        var users=venueLocal?VENUE_LOCAL_USERS:USERS;
        trackVenueRequest(venueLocal?VENUE_LOCAL_AUTH:VENUE_CLOUD_AUTH);
        if(Boolean.getBoolean("qf.auth.capacity.load"))Thread.sleep(50);
        String path=x.getRequestURI().getPath();
        if(path.equals("/api/.well-known/experience")&&EXPERIENCE_UNAVAILABLE){reply(x,503,Map.of("code","fixture.unavailable"));return;}
        if(path.equals("/oidc/jwks")){reply(x,200,new JWKSet(KEY.toPublicJWK()).toJSONObject());return;}
        if(path.equals("/api/.well-known/experience")){reply(x,200,Map.of(
            "signInMode","SignInAndRegister","signUp",Map.of("identifiers",List.of("email","phone")),
            "signIn",Map.of("methods",List.of(Map.of("identifier","email","password",true,"verificationCode",true),Map.of("identifier","phone","verificationCode",true))),
            "forgotPassword",Map.of("email",true)));return;}
        if(path.equals("/oidc/auth")){
            boolean googleStart="POST".equals(x.getRequestMethod());
            var parameters=googleStart?new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8):x.getRequestURI().getRawQuery();
            var query=query(parameters);var f=new Flow();f.id=UUID.randomUUID().toString();f.state=query.get("state");f.nonce=query.get("nonce");f.challenge=query.get("code_challenge");FLOWS.put(f.id,f);
            f.locale = query.get("ui_locales");
            assertEquals("S256",query.get("code_challenge_method"));assertFalse(query.containsKey("code_verifier"));
            x.getResponseHeaders().add("Set-Cookie","interaction="+f.id+"; Path=/; HttpOnly");
            if(googleStart){
                f.googleCredential=query.get("google_one_tap_credential");
                assertNotNull(f.googleCredential);
                String expires=java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                    java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(10));
                x.getResponseHeaders().add("Set-Cookie","_logto_google_one_tap_credential="+f.googleCredential+"; Path=/; Expires="+expires+"; HttpOnly");
            }
            redirect(x,googleStart?"/direct/social/google":"/sign-in");return;
        }
        if(path.equals("/sign-in")){reply(x,200,Map.of("page","provider-ui-not-shown-to-user"));return;}
        if(path.equals("/oidc/token")){
            var form=query(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));var f=FLOWS.get(form.get("code"));
            if(f==null||f.redeemed||!challenge(form.get("code_verifier")).equals(f.challenge)||!REDIRECT.equals(form.get("redirect_uri"))) {reply(x,400,Map.of("code","invalid_grant"));return;}
            f.redeemed=true;String invalid=f.value.split("-")[0];
            var claims=new JWTClaimsSet.Builder().issuer(invalid.equals("issuer")?"https://other.invalid":issuerAt(requestPort)).audience(invalid.equals("audience")?"other":"native-client")
                .subject(subject(f)).issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(invalid.equals("expiry")?-600:300)))
                .claim("nonce",invalid.equals("nonce")?"wrong":f.nonce).build();
            var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES384).keyID(KEY.getKeyID()).build(),claims);jwt.sign(new ECDSASigner(invalid.equals("signature")?WRONG:KEY));
            reply(x,200,Map.of("id_token",jwt.serialize(),"access_token",f.id,"token_type","Bearer"));return;
        }
        if(path.equals("/oidc/me")){
            var f=FLOWS.get(x.getRequestHeaders().getFirst("Authorization").replace("Bearer ",""));Map<String,Object> profile=new HashMap<>();
            profile.put("sub",f.value.startsWith("different-sub")?"someone-else":subject(f));profile.put("name","测试歌手");
            if(f.channel.equals("email")){profile.put("email",f.value.startsWith("different-email")?"someone@example.test":f.value);profile.put("email_verified",!f.value.startsWith("unverified"));}
            else{profile.put("phone_number","+"+f.value);profile.put("phone_number_verified",true);}
            reply(x,200,profile);return;
        }
        var f=flow(x);if(f==null){reply(x,400,Map.of("code","session.missing"));return;}
        if(path.equals("/oidc/resume")) {redirect(x,REDIRECT+"?state="+(f.value.startsWith("state-")?"wrong":f.state)+"&code="+f.id);return;}
        JsonNode body=x.getRequestMethod().equals("GET")?JSON.createObjectNode():JSON.readTree(x.getRequestBody().readAllBytes());
        if(path.equals("/api/experience")){f.event=body.path("interactionEvent").asText();reply(x,204,null);return;}
        if(path.equals("/api/experience/verification/social/fixture-google/verify")){
            f.channel="email";
            f.value="new-google@gmail.com";
            String credential=body.path("connectorData").path("credential").asText();
            if(!"fixture.google.proof".equals(credential)||!credential.equals(f.googleCredential)
                ||!x.getRequestHeaders().getOrDefault("Cookie",List.of()).stream()
                    .anyMatch(cookie->cookie.contains("_logto_google_one_tap_credential="+credential))){
                reply(x,400,Map.of("code","fixture.invalid_credential"));return;
            }
            f.verified=true;
            f.verification="v-"+f.id;
            reply(x,200,Map.of("verificationId",f.verification));return;
        }
        if(path.equals("/api/experience/verification/password")){
            f.channel="email";f.value=body.path("identifier").path("value").asText();
            if(!users.contains(f.value)||!body.path("password").asText().equals("correct-password")){reply(x,422,Map.of("code","session.invalid_credentials"));return;}
            f.verified=true;f.verification="v-"+f.id;reply(x,200,Map.of("verificationId",f.verification));return;
        }
        if(path.equals("/api/experience/verification/verification-code")){
            if(body.path("identifier").path("value").asText().startsWith("unavailable-")){reply(x,503,Map.of("code","connector.unavailable"));return;}
            SENT.incrementAndGet();f.channel=body.path("identifier").path("type").asText();f.value=body.path("identifier").path("value").asText();f.verification="v-"+f.id;
            if (f.value.startsWith("locale-")) {
                EMAIL_CODE_DELIVERIES.put(f.value, new EmailCodeDelivery(body.path("interactionEvent").asText(), f.locale));
            }
            if(f.channel.equals("phone")&&Boolean.getBoolean("qf.auth.capacity.load")) {
                assertTrue(BRIDGE_PORT>0);
                var callback=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+BRIDGE_PORT+"/api/public/auth/sms/deliver"))
                    .timeout(java.time.Duration.ofSeconds(15)).header("Content-Type","application/json")
                    .header("Authorization","Bearer fixture_bridge_secret_with_at_least_43_safe_characters")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("to",f.value,"type","SignIn","payload",Map.of("code","123456"),"ip","203.0.113.1")))).build();
                assertEquals(200,SmsRelay.HTTP.send(callback,HttpResponse.BodyHandlers.ofString()).statusCode());
            }
            if(f.channel.equals("phone"))assertTrue(f.value.matches("[0-9]+"));reply(x,200,Map.of("verificationId",f.verification));return;
        }
        if(path.equals("/api/experience/verification/verification-code/verify")){
            if(f.value.startsWith("rejected-session-verify-")){reply(x,422,Map.of("code","session.invalid_credentials"));return;}
            if(f.verified){reply(x,400,Map.of("code","verification_code.expired"));return;}
            if(!"123456".equals(body.path("code").asText())||!Objects.equals(f.verification,body.path("verificationId").asText())||!Objects.equals(f.value,body.path("identifier").path("value").asText())){reply(x,400,Map.of("code","verification_code.code_mismatch"));return;}
            f.verified=true;reply(x,200,Map.of("verificationId",f.verification));return;
        }
        if(path.equals("/api/experience/interaction-event")){assertTrue(f.verified);f.event="Register";reply(x,204,null);return;}
        if(path.equals("/api/experience/profile")){if("Rejected123".equals(body.path("value").asText())){reply(x,422,Map.of("code","password.rejected"));return;}assertTrue(f.verified);assertEquals("Register",f.event);assertEquals("password",body.path("type").asText());reply(x,204,null);return;}
        if(path.equals("/api/experience/identification")){
            if(f.value.startsWith("rejected-session-identify-")){reply(x,422,Map.of("code","session.invalid_credentials"));return;}
            if(!f.verified||!Objects.equals(f.verification,body.path("verificationId").asText())){reply(x,400,Map.of("code","session.verification_failed"));return;}
            if(f.event.equals("Register")){
                if(!users.add(f.value)){reply(x,422,Map.of("code","user.email_already_in_use"));return;}f.identified=true;
                // Real Logto/Koa responds 201 text/plain Created, rather than a JSON object.
                byte[] created="Created".getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/plain; charset=utf-8");
                x.sendResponseHeaders(201,created.length);x.getResponseBody().write(created);x.close();return;
            }
            if(!users.contains(f.value)){reply(x,404,Map.of("code",f.googleCredential==null?"user.user_not_exist":"user.identity_not_exist"));return;}
            f.identified=true;reply(x,204,null);return;
        }
        if(path.equals("/api/experience/profile/password")){assertTrue(f.identified);assertEquals("ForgotPassword",f.event);reply(x,204,null);return;}
        if(path.equals("/api/experience/submit")){assertTrue(f.identified);reply(x,200,Map.of("redirectTo",f.value.startsWith("redirect-")?"https://attacker.invalid/":f.event.equals("ForgotPassword")?"/sign-in":"/oidc/resume"));return;}
        reply(x,404,Map.of("code","not_found"));
    }
    private static final class SmsRelay {private static final HttpClient HTTP=HttpClient.newHttpClient();}
    private static Flow flow(HttpExchange x){
        for(String header:x.getRequestHeaders().getOrDefault("Cookie",List.of()))for(String part:header.split(";")){
            String[] pair=part.trim().split("=",2);if(pair.length==2&&pair[0].equals("interaction"))return FLOWS.get(pair[1].replace("\"",""));
        }
        return null;
    }
    private static String subject(Flow f){return wrongRecoverySubject&&RECOVERY_EMAIL.equals(f.value)?"wrong-recovery-subject":subject(f.value);}
    private static String subject(String value){return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();}
    private static String challenge(String verifier)throws Exception{return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));}
    private static Map<String,String> query(String raw){Map<String,String> result=new HashMap<>();for(String pair:raw.split("&")){String[] p=pair.split("=",2);result.put(URLDecoder.decode(p[0],StandardCharsets.UTF_8),URLDecoder.decode(p.length==2?p[1]:"",StandardCharsets.UTF_8));}return result;}
    private static void redirect(HttpExchange x,String location)throws Exception{x.getResponseHeaders().set("Location",location);x.sendResponseHeaders(303,-1);x.close();}
    private static void reply(HttpExchange x,int status,Object data)throws java.io.IOException{
        byte[] bytes=data==null?new byte[0]:JSON.writeValueAsBytes(data);x.getResponseHeaders().set("Content-Type","application/json");x.sendResponseHeaders(status,status==204?-1:bytes.length);
        if(status!=204)x.getResponseBody().write(bytes);x.close();
    }
}
