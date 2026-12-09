package com.qingfeng.music.server.security;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Server-only Experience API adapter. Each browser flow gets an isolated provider cookie jar. */
public final class LogtoNativeClient {
    private static final String ONE_TAP_CREDENTIAL_COOKIE="_logto_google_one_tap_credential";
    private static final String EMAIL_LOCALE_QUERY = "&ui_locales=en";
    // Reuse the connection pool and selector threads, never the authentication cookies.
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ClientRegistration registration;
    private final JwtDecoder decoder;
    private final URI origin;
    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    private volatile Capabilities capabilities;
    private volatile long capabilitiesUntil;
    private long capabilitiesUnavailableUntil;

    public record Capabilities(boolean emailPassword, boolean emailCode, boolean phone, boolean reset,
                               boolean emailRegistration, boolean phoneRegistration) {}
    public record VerifiedUser(String subject, String email, String phone, String name) {}
    public static final class ProviderFailure extends RuntimeException {
        private final int status;
        private final String code;
        ProviderFailure(int status, String code) { super("Identity verification failed"); this.status=status; this.code=code; }
        public int status(){return status;}
        public String code(){return code;}
    }
    public static final class Interaction {
        private final NativeFlowCookies cookies;
        private final String state, nonce, verifier;
        private Interaction(NativeFlowCookies cookies, String state, String nonce, String verifier) {
            this.cookies=cookies; this.state=state; this.nonce=nonce; this.verifier=verifier;
        }

        public record Snapshot(String issuer,String state,String nonce,String verifier,List<NativeFlowCookies.Stored> cookies) {
            @Override public String toString(){return "Native identity interaction";}
        }
        public Snapshot snapshot(){
            // The saved verification record is sufficient once Logto has checked the Google credential.
            var resumableCookies=cookies.snapshot().stream()
                .filter(cookie->!ONE_TAP_CREDENTIAL_COOKIE.equals(cookie.name())).toList();
            return new Snapshot(cookies.origin().toString(),state,nonce,verifier,resumableCookies);
        }
        public static Interaction restore(Snapshot snapshot,String expectedIssuer){
            URI root=URI.create(expectedIssuer).resolve("/");
            if (!root.toString().equals(snapshot.issuer())) throw new IllegalArgumentException("Identity issuer changed");
            var jar=new NativeFlowCookies(root);
            jar.restore(snapshot.cookies());
            return new Interaction(jar,snapshot.state(),snapshot.nonce(),snapshot.verifier());
        }
    }

    public LogtoNativeClient(LogtoOAuthFlow flow, JwtDecoderFactory<ClientRegistration> decoders) {
        this(flow.clientRegistration(), decoders.createDecoder(flow.clientRegistration()));
    }
    public static LogtoNativeClient forLocal(String issuer,String clientId,String clientSecret,String redirectUri,
                                               LogtoSubjectBridge bridge,JwtDecoderFactory<ClientRegistration> decoders) {
        var registration=LogtoOAuthFlow.registration(issuer,clientId,clientSecret,redirectUri,bridge,"logto-local",true);
        return new LogtoNativeClient(registration,decoders.createDecoder(registration));
    }
    LogtoNativeClient(ClientRegistration registration, JwtDecoder decoder) {
        this.registration=registration; this.decoder=decoder;
        this.origin=URI.create(registration.getProviderDetails().getIssuerUri()).resolve("/");
    }

    public synchronized Capabilities capabilities() {
        if(capabilities!=null && System.currentTimeMillis()<capabilitiesUntil)return capabilities;
        if(System.currentTimeMillis()<capabilitiesUnavailableUntil)throw unavailable();
        JsonNode config;
        try { config=api(newCookies(),"GET","/api/.well-known/experience",null); }
        catch(RuntimeException unavailable) { capabilitiesUnavailableUntil=System.currentTimeMillis()+5000; throw unavailable; }
        boolean password=false, email=false, phone=false;
        for(JsonNode method:config.path("signIn").path("methods")) {
            String type=method.path("identifier").asText();
            if("email".equals(type)){password=method.path("password").asBoolean();email=method.path("verificationCode").asBoolean();}
            if("phone".equals(type))phone=method.path("verificationCode").asBoolean();
        }
        boolean emailRegistration=false,phoneRegistration=false;
        if("SignInAndRegister".equals(config.path("signInMode").asText())||"Register".equals(config.path("signInMode").asText())){
            for(var identifier:config.path("signUp").path("identifiers")){
                emailRegistration|="email".equals(identifier.asText());
                phoneRegistration|="phone".equals(identifier.asText());
            }
        }
        capabilities=new Capabilities(password,email,phone,config.path("forgotPassword").path("email").asBoolean(),
            emailRegistration,phoneRegistration);
        capabilitiesUntil=System.currentTimeMillis()+60000;
        return capabilities;
    }

    public Interaction begin(String event) {
        return begin(event, false);
    }

    public Interaction beginEmailCode(String event) {
        return begin(event, true);
    }

    private Interaction begin(String event, boolean emailCode) {
        var flow=new Interaction(newCookies(), token(), token(), token());
        String query = authorizationQuery(flow) + (emailCode ? EMAIL_LOCALE_QUERY : "");
        follow(flow, URI.create(registration.getProviderDetails().getAuthorizationUri()+"?"+query), false);
        api(flow.cookies,"PUT","/api/experience",Map.of("interactionEvent",event));
        return flow;
    }

    private String authorizationQuery(Interaction flow) {
        return "response_type=code&client_id="+encode(registration.getClientId())
            +"&redirect_uri="+encode(registration.getRedirectUri())+"&scope=openid%20profile%20email%20phone"
            +"&state="+encode(flow.state)+"&nonce="+encode(flow.nonce)
            +"&code_challenge_method=S256&code_challenge="+encode(digest(flow.verifier))+"&prompt=login";
    }

    Interaction beginGoogle(String idToken) {
        if (idToken==null || idToken.isBlank()) throw unavailable();
        var flow=new Interaction(newCookies(),token(),token(),token());
        URI authorization=URI.create(registration.getProviderDetails().getAuthorizationUri());
        // Logto's external Google One Tap initiation creates the short-lived CSRF binding.
        // Send the verified credential in the form body so it never appears in the request URL.
        // A later email verification can reuse this interaction when linking an account.
        String form=authorizationQuery(flow)+EMAIL_LOCALE_QUERY+"&google_one_tap_credential="+encode(idToken);
        var request=HttpRequest.newBuilder(authorization).timeout(Duration.ofSeconds(15))
            .header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        var response=send(flow.cookies,request);
        if (response.statusCode()!=302 && response.statusCode()!=303) throw unavailable();
        URI next=authorization.resolve(response.headers().firstValue("location").orElseThrow(LogtoNativeClient::unavailable));
        checkProvider(next);
        if (!"/direct/social/google".equals(next.getRawPath())) throw unavailable();
        boolean bound=flow.cookies.getCookieStore().get(origin).stream()
            .anyMatch(cookie -> ONE_TAP_CREDENTIAL_COOKIE.equals(cookie.getName()) && !cookie.hasExpired()
                && MessageDigest.isEqual(idToken.getBytes(StandardCharsets.UTF_8),cookie.getValue().getBytes(StandardCharsets.UTF_8)));
        if (!bound) throw unavailable();
        api(flow.cookies,"PUT","/api/experience",Map.of("interactionEvent","SignIn"));
        return flow;
    }

    public String password(Interaction flow,String email,String password) {
        return required(api(flow.cookies,"POST","/api/experience/verification/password",
            Map.of("identifier",identifier("email",email),"password",password)),"verificationId");
    }
    public String sendCode(Interaction flow,String channel,String value,String event) {
        return required(api(flow.cookies,"POST","/api/experience/verification/verification-code",
            Map.of("identifier",identifier(channel,value),"interactionEvent",event)),"verificationId");
    }
    public void verifyCode(Interaction flow,String channel,String value,String verification,String code) {
        api(flow.cookies,"POST","/api/experience/verification/verification-code/verify",
            Map.of("identifier",identifier(channel,value),"verificationId",verification,"code",code));
    }
    public void identify(Interaction flow,String verification) {
        api(flow.cookies,"POST","/api/experience/identification",Map.of("verificationId",verification));
    }
    /** Stage the verified social identity on Logto's related user. The caller must pin the resulting subject before submit. */
    void identifyRelatedGoogle(Interaction flow,String verification) {
        api(flow.cookies,"POST","/api/experience/identification",
            Map.of("verificationId",verification,"linkSocialIdentity",true),204);
    }
    String verifyGoogle(Interaction flow,String connectorId,String idToken) {
        if(!connectorId.matches("[A-Za-z0-9_-]{1,128}"))throw unavailable();
        return required(api(flow.cookies,"POST","/api/experience/verification/social/"+connectorId+"/verify",
            Map.of("connectorData",Map.of("credential",idToken))),"verificationId");
    }
    String identifiedSignInSubject(Interaction flow) {
        var interaction=api(flow.cookies,"GET","/api/experience/interaction",null,200);
        if(!"SignIn".equals(required(interaction,"interactionEvent")))throw unavailable();
        String user=required(interaction,"userId");
        if(user.length()>255)throw unavailable();
        return user;
    }
    void stageGoogleLink(Interaction flow,String verification) {
        api(flow.cookies,"POST","/api/experience/profile",Map.of("type","social","verificationId",verification),204);
    }
    public void switchToRegister(Interaction flow) {
        api(flow.cookies,"PUT","/api/experience/interaction-event",Map.of("interactionEvent","Register"));
    }
    public void registrationPassword(Interaction flow,String password) {
        api(flow.cookies,"POST","/api/experience/profile",Map.of("type","password","value",password));
    }
    public void resetPassword(Interaction flow,String password) {
        api(flow.cookies,"PUT","/api/experience/profile/password",Map.of("password",password));
        api(flow.cookies,"POST","/api/experience/submit",Map.of());
    }

    public VerifiedUser complete(Interaction flow) {
        String redirect=required(api(flow.cookies,"POST","/api/experience/submit",Map.of()),"redirectTo");
        URI callback=follow(flow,origin.resolve(redirect),true);
        if(!sameCallback(callback))throw unavailable();
        Map<String,String> query=query(callback);
        if(!MessageDigest.isEqual(flow.state.getBytes(StandardCharsets.UTF_8),query.getOrDefault("state","").getBytes(StandardCharsets.UTF_8))
            ||query.containsKey("error")||!query.containsKey("code"))throw unavailable();
        String body="grant_type=authorization_code&code="+encode(query.get("code"))
            +"&redirect_uri="+encode(registration.getRedirectUri())+"&code_verifier="+encode(flow.verifier);
        String basic=Base64.getEncoder().encodeToString((encode(registration.getClientId())+":"+encode(registration.getClientSecret())).getBytes(StandardCharsets.UTF_8));
        var request=HttpRequest.newBuilder(URI.create(registration.getProviderDetails().getTokenUri())).timeout(Duration.ofSeconds(15))
            .header("Content-Type","application/x-www-form-urlencoded").header("Authorization","Basic "+basic)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        JsonNode tokens=parse(send(flow.cookies,request));
        org.springframework.security.oauth2.jwt.Jwt claims;
        try{claims=decoder.decode(required(tokens,"id_token"));}
        catch(org.springframework.security.oauth2.jwt.JwtException invalidToken){throw unavailable();}
        if(!flow.nonce.equals(claims.getClaimAsString("nonce"))||claims.getSubject()==null||claims.getSubject().isBlank())throw unavailable();
        // Verified email/phone and profile may be returned only by userinfo. Its subject must match the signed ID token.
        String userInfo=registration.getProviderDetails().getUserInfoEndpoint().getUri();
        checkProvider(URI.create(userInfo));
        JsonNode user=parse(send(flow.cookies,HttpRequest.newBuilder(URI.create(userInfo)).timeout(Duration.ofSeconds(15))
            .header("Authorization","Bearer "+required(tokens,"access_token")).GET().build()));
        if(!claims.getSubject().equals(required(user,"sub")))throw unavailable();
        return new VerifiedUser(claims.getSubject(),user.path("email_verified").asBoolean()?nullable(user,"email"):null,
            user.path("phone_number_verified").asBoolean()?nullable(user,"phone_number"):null,nullable(user,"name"));
    }

    private NativeFlowCookies newCookies() {
        return new NativeFlowCookies(origin);
    }
    private URI follow(Interaction flow,URI start,boolean expectCallback) {
        URI current=start;
        for(int i=0;i<8;i++) {
            if(sameCallback(current)) { if(expectCallback)return current; throw unavailable(); }
            checkProvider(current);
            HttpResponse<String> response=send(flow.cookies,HttpRequest.newBuilder(current).timeout(Duration.ofSeconds(15))
                .header("Accept","text/html").GET().build());
            if(response.statusCode()>=300&&response.statusCode()<400) {
                current=current.resolve(response.headers().firstValue("location").orElseThrow(LogtoNativeClient::unavailable));
            } else if(response.statusCode()==200&&!expectCallback) return current;
            else throw unavailable();
        }
        throw unavailable();
    }
    private JsonNode api(NativeFlowCookies http,String method,String path,Object data) {
        return api(http,method,path,data,0);
    }
    private JsonNode api(NativeFlowCookies http,String method,String path,Object data,int expectedStatus) {
        var builder=HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(15))
            .header("Accept","application/json").header("Origin",origin.toString().replaceAll("/$",""))
            .header("Referer",origin.resolve("/sign-in").toString());
        if(data==null)builder.method(method,HttpRequest.BodyPublishers.noBody());
        else builder.header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(json.writeValueAsString(data)));
        var response=send(http,builder.build());
        JsonNode parsed=parse(response);
        if(expectedStatus!=0 && response.statusCode()!=expectedStatus)throw unavailable();
        return parsed;
    }
    private HttpResponse<String> send(NativeFlowCookies cookies,HttpRequest request) {
        if(!origin.equals(cookies.origin()))throw unavailable();
        checkProvider(request.uri());
        try {
            var builder=HttpRequest.newBuilder(request,(name,value)->!name.equalsIgnoreCase("Cookie")&&!name.equalsIgnoreCase("Cookie2"));
            cookies.get(request.uri(),request.headers().map()).forEach((name,values)->values.forEach(value->builder.header(name,value)));
            var response=HTTP.send(builder.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            cookies.put(request.uri(),response.headers().map());
            return response;
        }
        catch(InterruptedException e){Thread.currentThread().interrupt();throw unavailable();}
        catch(java.io.IOException e){
            org.slf4j.LoggerFactory.getLogger(LogtoNativeClient.class).warn("Identity transport failed: method={}, path={}, kind={}",request.method(),request.uri().getPath(),e.getClass().getSimpleName());
            throw unavailable();
        }
    }
    private JsonNode parse(HttpResponse<String> response) {
        // Koa returns text/plain "Created" for successful registration identification, with no JSON payload.
        if(response.statusCode()==201||response.statusCode()==204)return json.createObjectNode();
        JsonNode value;
        try{value=response.body().isBlank()?json.createObjectNode():json.readTree(response.body());}
        catch(RuntimeException malformed){throw unavailable();}
        if(response.statusCode()<200||response.statusCode()>=300)throw new ProviderFailure(response.statusCode(),value.path("code").asText("unknown"));
        return value;
    }
    private void checkProvider(URI uri) {
        if(!Objects.equals(origin.getScheme(),uri.getScheme())||!Objects.equals(origin.getRawAuthority(),uri.getRawAuthority())||uri.getUserInfo()!=null||uri.getFragment()!=null)throw unavailable();
    }
    private boolean sameCallback(URI uri) {
        URI expected=URI.create(registration.getRedirectUri());
        return Objects.equals(expected.getScheme(),uri.getScheme())&&Objects.equals(expected.getRawAuthority(),uri.getRawAuthority())
            &&Objects.equals(expected.getPath(),uri.getPath())&&uri.getFragment()==null&&uri.getUserInfo()==null;
    }
    private static Map<String,String> query(URI uri) {
        Map<String,String> result=new HashMap<>();
        for(String pair:Optional.ofNullable(uri.getRawQuery()).orElse("").split("&")) {
            String[] parts=pair.split("=",2);if(parts.length!=2)continue;
            String key=URLDecoder.decode(parts[0],StandardCharsets.UTF_8);
            if(result.put(key,URLDecoder.decode(parts[1],StandardCharsets.UTF_8))!=null)throw unavailable();
        }
        return result;
    }
    private static Map<String,String> identifier(String channel,String value) {
        // Logto stores international numbers as country code + subscriber digits, without the display '+'.
        return Map.of("type",channel,"value","phone".equals(channel)?value.substring(1):value);
    }
    private String token(){byte[] bytes=new byte[32];random.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private static String digest(String value) {
        try{return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static String required(JsonNode value,String name){String result=nullable(value,name);if(result==null||result.isBlank())throw unavailable();return result;}
    private static String nullable(JsonNode value,String name){return value.path(name).isString()?value.path(name).asText():null;}
    private static ProviderFailure unavailable(){return new ProviderFailure(503,"unavailable");}
}
