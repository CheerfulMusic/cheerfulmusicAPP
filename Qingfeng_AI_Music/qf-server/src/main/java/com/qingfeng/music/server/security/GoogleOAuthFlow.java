package com.qingfeng.music.server.security;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.common.exception.DomainException;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.*;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.web.context.NullSecurityContextRepository;

/** Google credentials and authorization tokens never reach the browser application. */
public final class GoogleOAuthFlow {
    public static final String CALLBACK="/api/public/auth/google/callback";
    private static final String CONTEXT=GoogleOAuthFlow.class.getName()+".request";
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();
    private static final long LINK_TTL_MS = Duration.ofMinutes(5).toMillis();
    private static final String CREATOR="qingfeng_creator",TOKEN="qingfeng_token_hash",CREATED="qingfeng_started";
    private final IdentityApi identity;
    private final boolean existingAccountsOnly;
    private final String localConnectorId;
    private final java.util.function.Supplier<LogtoAccountRouter> logtoRouting;
    private final ClientRegistrationRepository clients;
    private AuthorizationRequestRepository<OAuth2AuthorizationRequest> delegate=new HttpSessionOAuth2AuthorizationRequestRepository();
    private SharedLoginState shared;
    private LogtoCanary canary;
    private NewRegistrationRollout enrollment;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useRegistrationRollout(NewRegistrationRollout enrollment){this.enrollment=enrollment;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useCanary(LogtoCanary canary) { this.canary=canary; }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useSharedState(SharedLoginState store) {
        var registration=clients.findByRegistrationId("google");
        delegate=new RedisOAuthAuthorizationRequests(store,registration.getProviderDetails().getIssuerUri(),registration.getClientId(),CREATED);
        shared=store;
    }
    private final DefaultOAuth2AuthorizationRequestResolver resolver;
    private final AuthorizationRequestRepository<OAuth2AuthorizationRequest> requests;

    public GoogleOAuthFlow(IdentityApi identity,String clientId,String clientSecret,String redirectUri){
        this(identity,clientId,clientSecret,redirectUri,false);
    }
    public GoogleOAuthFlow(IdentityApi identity,String clientId,String clientSecret,String redirectUri,boolean existingAccountsOnly){
        this(identity,registration(clientId,clientSecret,redirectUri),existingAccountsOnly);
    }
    public GoogleOAuthFlow(IdentityApi identity,String clientId,String clientSecret,String redirectUri,
                           boolean existingAccountsOnly,String localConnectorId,java.util.function.Supplier<LogtoAccountRouter> logtoRouting){
        this(identity,registration(clientId,clientSecret,redirectUri),existingAccountsOnly,localConnectorId,logtoRouting);
    }
    private static ClientRegistration registration(String clientId,String clientSecret,String redirectUri){
        if(clientId.isBlank()||clientSecret.isBlank())throw new IllegalStateException("Google login requires private server credentials");
        URI redirect=URI.create(redirectUri);
        boolean production="https".equals(redirect.getScheme())&&"cheerfulmusic.com".equals(redirect.getHost())&&redirect.getPort()==-1;
        boolean local="http".equals(redirect.getScheme())&&Set.of("localhost","127.0.0.1").contains(redirect.getHost());
        if(!(production||local)||!CALLBACK.equals(redirect.getPath())||redirect.getQuery()!=null||redirect.getFragment()!=null||redirect.getUserInfo()!=null)throw new IllegalStateException("Google login redirect URI is invalid");
        return CommonOAuth2Provider.GOOGLE.getBuilder("google").clientId(clientId).clientSecret(clientSecret).issuerUri("https://accounts.google.com").redirectUri(redirectUri).scope("openid","email","profile").build();
    }
    // Package-private constructor lets protocol tests use an isolated signed-token provider.
    GoogleOAuthFlow(IdentityApi identity,ClientRegistration client){
        this(identity,client,false);
    }
    GoogleOAuthFlow(IdentityApi identity,ClientRegistration client,boolean existingAccountsOnly){
        this(identity,client,existingAccountsOnly,"",()->null);
    }
    GoogleOAuthFlow(IdentityApi identity,ClientRegistration client,boolean existingAccountsOnly,
                            String localConnectorId,java.util.function.Supplier<LogtoAccountRouter> logtoRouting){
        this.identity=identity;clients=new InMemoryClientRegistrationRepository(client);
        this.existingAccountsOnly=existingAccountsOnly;
        if(!localConnectorId.isEmpty()&&!localConnectorId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalStateException("Invalid self-hosted Google connector ID");
        this.localConnectorId=localConnectorId;
        this.logtoRouting=logtoRouting;
        resolver=new DefaultOAuth2AuthorizationRequestResolver(clients,"/unused-google-get-entry");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce().andThen(builder->builder.additionalParameters(parameters->parameters.put("prompt","select_account"))));
        requests=new BoundRequests();
    }

    public String start(HttpServletRequest request,HttpServletResponse response){
        String token=CreatorSessionFilter.token(request);
        String creator=identity.resolve(token).orElseThrow(()->new DomainException("GOOGLE_SESSION_REQUIRED","请刷新页面后重新开始Google登录"));
        if(shared==null)request.getSession(true).setMaxInactiveInterval(600);
        var authorization=resolver.resolve(request,"google");
        authorization=OAuth2AuthorizationRequest.from(authorization).attributes(attributes->{
            attributes.put(CREATOR,creator);attributes.put(TOKEN,fingerprint(token));attributes.put(CREATED,Instant.now().getEpochSecond());
        }).build();
        requests.saveAuthorizationRequest(authorization,request,response);
        return authorization.getAuthorizationRequestUri();
    }

    public void configure(HttpSecurity http)throws Exception{
        // QF_SESSION remains the only API identity; OAuth state is a short-lived HttpSession.
        http.securityContext(context->context.securityContextRepository(new NullSecurityContextRepository()));
        http.oauth2Login(oauth->oauth.clientRegistrationRepository(clients)
            .authorizedClientRepository(new DiscardAuthorizedClients())
            .authorizationEndpoint(endpoint->endpoint.authorizationRequestRepository(requests).authorizationRequestResolver(new OAuth2AuthorizationRequestResolver(){
                public OAuth2AuthorizationRequest resolve(HttpServletRequest request){return null;}
                public OAuth2AuthorizationRequest resolve(HttpServletRequest request,String registration){return null;}
            }))
            .redirectionEndpoint(endpoint->endpoint.baseUri(CALLBACK))
            .successHandler(this::success)
            .failureHandler((request,response,error)->finish(request,response,error instanceof OAuth2AuthenticationException oauthError&&"access_denied".equals(oauthError.getError().getErrorCode())?"cancelled":"failed")));
    }

    private void success(HttpServletRequest request,HttpServletResponse response,Authentication authentication)throws IOException{
        String outcome="failed";
        try{
            var saved=(OAuth2AuthorizationRequest)request.getAttribute(CONTEXT);
            if(saved==null||!(authentication.getPrincipal() instanceof OidcUser user))throw new IllegalStateException("Missing Google login context");
            String token=CreatorSessionFilter.token(request);
            if(!Objects.equals(saved.getAttribute(TOKEN),fingerprint(token)))throw new IllegalStateException("Creator session changed");
            var signed=signIn(token,saved.getAttribute(CREATOR),user);
            var session=signed.session();
            GuestDraftAssociation.prepare(request,saved.getAttribute(CREATOR),session.creatorId(),session.token(),shared);
            var cookie=ResponseCookie.from("QF_SESSION",session.token()).httpOnly(true).secure(request.isSecure()).sameSite("Lax").path("/api").maxAge(Duration.ofDays(30)).build();
            response.addHeader(HttpHeaders.SET_COOKIE,cookie.toString());outcome=signed.selfHosted()?"local_success":"success";
        }catch(DomainException error){
            if("GOOGLE_ACCOUNT_CONFLICT".equals(error.code()))outcome="conflict";
            if(Set.of("GOOGLE_VERIFICATION_REQUIRED","LOGIN_ACCOUNT_REVIEW").contains(error.code()))outcome="verification_required";
        }
        catch(RuntimeException error){/* Never expose provider tokens, credentials or database errors. */}
        finish(request,response,outcome);
    }

    /** The proof stays on the server and is only usable by the browser that completed OAuth. */
    public LogtoAccountRouter.GoogleLinkProof googleLink(HttpServletRequest request,String email,String consumeState) {
        String token=CreatorSessionFilter.token(request);
        if(token==null)return null;
        var state=canary==null?shared:canary.active()?canary.state():null;
        if(state==null)return null;
        var claim=state.take(linkBinding(token));
        byte[] payload=claim.original();
        long expiresAt=0;
        try {
            if(payload==null)return null;
            var proof=JSON.readValue(payload,LogtoAccountRouter.GoogleLinkProof.class);
            expiresAt=proof.createdAt()+LINK_TTL_MS;
            if(expiresAt<=System.currentTimeMillis() || googleLinkState(proof.locator().value())!=state
                || (email!=null && !proof.locator().equals(LogtoAccountRouter.Locator.of("email",email))))return null;
            if(consumeState!=null){
                if(!consumeState.equals(proof.flow().state()))return null;
                payload=null;
            }
            return proof;
        }finally{
            claim.finish(expiresAt>System.currentTimeMillis()?payload:null,expiresAt);
        }
    }

    SharedLoginState googleLinkState(String email) {
        if(canary!=null)return canary.includes(email) && canary.active()?canary.state():null;
        if(shared==null || enrollment==null || email==null || email.isBlank())return null;
        var router=logtoRouting.get();
        return router!=null && router.explicitlyAllowsGoogleLink(enrollment,email)?shared:null;
    }

    private static String linkBinding(String token){
        return fingerprint("self-host-google-link|"+token);
    }

    private record GoogleSignIn(IdentityApi.Session session,boolean selfHosted){}

    private GoogleSignIn signIn(String token,String browser,OidcUser user){
        var proof=user.getIdToken();
        boolean scoped=canary!=null&&(canary.includes(proof.getEmail())||canary.includes(user.getEmail()));
        if(!existingAccountsOnly&&!scoped)
            return new GoogleSignIn(identity.signInWithGoogle(token,browser,user.getSubject(),user.getEmail(),user.getFullName()),false);
        try{
            return new GoogleSignIn(identity.signInWithExistingGoogle(token,browser,user.getSubject(),user.getEmail(),user.getFullName()),false);
        }catch(DomainException error){
            String email=proof.getEmail();
            if(!"GOOGLE_VERIFICATION_REQUIRED".equals(error.code())||localConnectorId.isEmpty()
                || (scoped&&(!canary.active()||!canary.includes(email)||!email.equalsIgnoreCase(user.getEmail()))))
                throw error;
            if(!googleControlsEmail(email,proof.getEmailVerified(),proof.getClaimAsString("hd")))throw error;
            var routing=logtoRouting.get();
            if(routing==null)throw error;
            var linkState=googleLinkState(email);
            if(linkState==null)
                return new GoogleSignIn(routing.signInWithGoogle(token,browser,proof.getSubject(),
                    email,proof.getTokenValue(),localConnectorId),true);
            var linking=verifiedPersonalGmail(user)
                ?LogtoAccountRouter.GoogleLinkMethod.VERIFIED_GMAIL:LogtoAccountRouter.GoogleLinkMethod.OWNER_SESSION;
            return new GoogleSignIn(routing.signInWithGoogle(token,browser,proof.getSubject(),
                email,proof.getTokenValue(),localConnectorId,linking,()->googleLinkState(email)==linkState),true);
        }
    }

    // The OAuth client has already verified the signed ID token and bound it to this browser.
    // Only a consumer Gmail primary address can independently prove ownership of that mailbox.
    static boolean verifiedPersonalGmail(OidcUser user){
        var token=user.getIdToken();
        var info=user.getUserInfo();
        String email=token.getEmail(), hostedDomain=token.getClaimAsString("hd");
        return email!=null && email.matches("[A-Za-z0-9]+(?:[.][A-Za-z0-9]+)*@(?i:gmail)[.](?i:com)")
            && (hostedDomain==null || hostedDomain.isBlank()) && Boolean.TRUE.equals(token.getEmailVerified())
            && info!=null && token.getSubject()!=null && token.getSubject().equals(info.getSubject())
            && email.equalsIgnoreCase(info.getEmail()) && Boolean.TRUE.equals(info.getEmailVerified());
    }

    static boolean googleControlsEmail(String email,Boolean verified,String hostedDomain){
        return email!=null&&email.indexOf('@')>0&&Boolean.TRUE.equals(verified)
            &&(email.toLowerCase(java.util.Locale.ROOT).endsWith("@gmail.com")||hostedDomain!=null&&!hostedDomain.isBlank());
    }

    private void finish(HttpServletRequest request,HttpServletResponse response,String outcome)throws IOException{
        SecurityContextHolder.clearContext();
        GuestDraftAssociation.rotate(request);
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");response.setHeader("Referrer-Policy","no-referrer");
        response.setStatus(HttpServletResponse.SC_FOUND);response.setHeader(HttpHeaders.LOCATION,
            ("success".equals(outcome)||"local_success".equals(outcome)) && com.qingfeng.music.server.summit.SummitController.hasPendingScan(request)
                ? "/newyork" : "local_success".equals(outcome)?"/account?logto=success":"/account?google="+outcome);
    }

    private static String fingerprint(String value){
        if(value==null)return "";
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException error){throw new IllegalStateException(error);}
    }

    private final class BoundRequests implements AuthorizationRequestRepository<OAuth2AuthorizationRequest>{

        public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request){return delegate.loadAuthorizationRequest(request);}
        public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorization,HttpServletRequest request,HttpServletResponse response){delegate.saveAuthorizationRequest(authorization,request,response);}
        public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,HttpServletResponse response){
            var authorization=delegate.removeAuthorizationRequest(request,response);
            if(authorization==null)return null;
            Object created=authorization.getAttribute(CREATED);
            String token=CreatorSessionFilter.token(request);
            if(!(created instanceof Long started)||Instant.now().getEpochSecond()-started>600||!Objects.equals(authorization.getAttribute(TOKEN),fingerprint(token))
                ||identity.resolve(token).filter(id->id.equals(authorization.getAttribute(CREATOR))).isEmpty())return null;
            request.setAttribute(CONTEXT,authorization);return authorization;
        }
    }

    private static final class DiscardAuthorizedClients implements OAuth2AuthorizedClientRepository{
        public <T extends OAuth2AuthorizedClient>T loadAuthorizedClient(String registration,Authentication principal,HttpServletRequest request){return null;}
        public void saveAuthorizedClient(OAuth2AuthorizedClient client,Authentication principal,HttpServletRequest request,HttpServletResponse response){}
        public void removeAuthorizedClient(String registration,Authentication principal,HttpServletRequest request,HttpServletResponse response){}
    }
}
