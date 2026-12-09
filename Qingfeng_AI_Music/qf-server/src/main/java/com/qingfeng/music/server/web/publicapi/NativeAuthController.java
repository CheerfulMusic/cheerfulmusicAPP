package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.*;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Same-origin login endpoints; provider cookies, verification IDs and tokens stay on the server. */
@RestController @Profile({"mysql","test"})
@RequestMapping("/api/public/auth/native")
public class NativeAuthController {
    private static final String GOOGLE_LINK="google-link";
    private static final String PENDING=NativeAuthController.class.getName()+".pending";
    private static final Pattern EMAIL=Pattern.compile("^[^\\s@\\p{Cntrl}]+@[^\\s@\\p{Cntrl}]+\\.[^\\s@\\p{Cntrl}]+$");
    private static final Pattern PHONE=Pattern.compile("\\+[1-9][0-9]{7,14}");
    private final ObjectProvider<LogtoNativeClient> clients;
    private final IdentityApi identity;
    private final LogtoIdentityService identities;
    private final SmsDestinationPolicy destinations;
    private final boolean emailEnabled,phoneEnabled,phoneInternationalEnabled;
    private final String issuer;
    private final NativeLoginRateLimiter rateLimiter;
    private SharedLoginState shared;
    private java.util.function.Supplier<LogtoAccountRouter> routers=()->null;
    private LogtoCanary canary;
    private ObjectProvider<GoogleOAuthFlow> google;

    @org.springframework.beans.factory.annotation.Autowired
    void useGoogleLink(ObjectProvider<GoogleOAuthFlow> google){this.google=google;}

    @org.springframework.beans.factory.annotation.Autowired
    void useAccountRouting(ObjectProvider<LogtoAccountRouter> routers,ObjectProvider<LogtoCanary> canary){
        this.routers=routers::getIfAvailable;
        this.canary=canary.getIfAvailable();
    }
    private static final tools.jackson.databind.ObjectMapper FLOW_JSON = new tools.jackson.databind.ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useSharedState(SharedLoginState shared) { this.shared=shared; }

    private record SavedPending(String creator,String tokenHash,String channel,String value,String purpose,String verification,
                                long started,int attempts,boolean codeVerified,boolean identified,LogtoNativeClient.Interaction.Snapshot flow,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                LogtoAccountRouter.Choice route) {
        @Override public String toString(){return "Pending native login";}
    }
    private static final class Slot {
        final LogtoAccountRouter router;
        Pending pending;
        SharedLoginState.Claim claim;
        Slot(LogtoAccountRouter router){this.router=router;}
        void ensureOwned(){if(claim!=null)claim.ensureOwned();}
    }
    private static final class Pending {
        final String creator,tokenHash,channel,value,purpose,verification;
        final long started;
        final LogtoNativeClient.Interaction flow;
        final LogtoAccountRouter.Choice route;
        int attempts;
        boolean codeVerified, identified;
        Pending(String creator,String token,String channel,String value,String purpose,String verification,
                LogtoNativeClient.Interaction flow,LogtoAccountRouter.Choice route){
            this.started=System.currentTimeMillis();this.creator=creator;this.tokenHash=hash(token);this.channel=channel;
            this.value=value;this.purpose=purpose;this.verification=verification;this.flow=flow;this.route=route;
        }
        Pending(SavedPending p,String issuer){
            creator=p.creator();tokenHash=p.tokenHash();channel=p.channel();value=p.value();purpose=p.purpose();verification=p.verification();
            started=p.started();attempts=p.attempts();codeVerified=p.codeVerified();identified=p.identified();
            route=p.route();
            flow=LogtoNativeClient.Interaction.restore(p.flow(),route==null?issuer:route.issuer());
        }
    }
    private static SavedPending snapshot(Pending p){
        return new SavedPending(p.creator,p.tokenHash,p.channel,p.value,p.purpose,p.verification,p.started,p.attempts,p.codeVerified,p.identified,p.flow.snapshot(),p.route);
    }
    // Deliberately ordinary classes: generated record toString() must never expose submitted passwords or codes.
    public static final class Credentials { public String email,password,code,phone; }
    public static final class CodeRequest { public String channel,identifier,purpose,locale; }
    private static final class Failure extends RuntimeException {
        final int status; final String code; long retryAfter=60;
        Failure(int status,String code,String message){super(message);this.status=status;this.code=code;}
    }

    public NativeAuthController(ObjectProvider<LogtoNativeClient> clients,IdentityApi identity,LogtoIdentityService identities,SmsDestinationPolicy destinations,NativeLoginRateLimiter rateLimiter,
        @Value("${qingfeng.auth.logto.email-enabled:false}")boolean emailEnabled,
        @Value("${qingfeng.auth.logto.phone-enabled:false}")boolean phoneEnabled,
        @Value("${qingfeng.auth.logto.phone-international-enabled:false}")boolean phoneInternationalEnabled,
        @Value("${qingfeng.auth.logto.issuer:}")String issuer){
        this.clients=clients;this.identity=identity;this.identities=identities;this.destinations=destinations;this.rateLimiter=rateLimiter;this.emailEnabled=emailEnabled;this.phoneEnabled=phoneEnabled;this.phoneInternationalEnabled=phoneInternationalEnabled;this.issuer=issuer;
    }

    @GetMapping("/status") public ResponseEntity<Map<String,Object>> status(HttpServletRequest request){
        boolean password=false,email=false,phone=false,reset=false;
        var client=clients.getIfAvailable();
        var routing=canary==null?routers.get():null;
        if(client!=null) {
            var cloud=capabilities(client);
            var local=routing==null?null:capabilities(routing.localClient());
            if(cloud==null && local==null)throw unavailable();
            for(var c:new LogtoNativeClient.Capabilities[]{cloud,local}) {
                if(c==null)continue;
                password|=emailEnabled&&c.emailPassword();email|=emailEnabled&&c.emailCode();
                phone|=phoneEnabled&&c.phone();reset|=emailEnabled&&c.reset();
            }
        }
        List<String> allowedRegions=destinations.availableRegions(phone,phoneInternationalEnabled);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("emailPasswordEnabled",password);result.put("emailCodeEnabled",email);result.put("phoneEnabled",!allowedRegions.isEmpty());result.put("phoneInternationalEnabled",allowedRegions.stream().anyMatch(region->!"CN".equals(region)));result.put("phoneAllowedRegions",allowedRegions);result.put("passwordResetEnabled",reset);
        result.put("emailCodePreferred",routing!=null&&email);
        var profile=identity.resolve(CreatorSessionFilter.token(request)).flatMap(identities::profile);
        result.put("authenticated",profile.isPresent());
        profile.ifPresent(p->{if(p.email()!=null)result.put("email",p.email());if(p.phoneMasked()!=null)result.put("phoneMasked",p.phoneMasked());if(p.name()!=null)result.put("name",p.name());});
        return ok(result);
    }

    @PostMapping("/password/sign-in") public ResponseEntity<Map<String,Object>> password(@RequestBody Credentials input,HttpServletRequest request,HttpServletResponse response){
        String email=email(input.email);password(input.password,false);boundCreator(request);rate(request,email,false);
        var routing=routingFor("email",email);
        var route=resolve(routing,"email",email,"password",null);
        var client=client(routing,route);if(!emailEnabled||!client.capabilities().emailPassword())throw unavailable();
        return withFlow(request,true,routing,slot -> {
            slot.pending=null;
            var flow=client.begin("SignIn");
            try{
                client.identify(flow,client.password(flow,email,input.password));
                return finish(request,response,slot,client,flow,"email",email,route);
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,false);}
        });
    }

    @PostMapping("/code") public ResponseEntity<Map<String,Object>> sendCode(@RequestBody CodeRequest input,HttpServletRequest request){
        String channel=input.channel,purpose=input.purpose;
        if(!Set.of("email","phone").contains(Objects.toString(channel,""))||!Set.of("register","reset","sign-in","bind","migration",GOOGLE_LINK).contains(Objects.toString(purpose,""))
            ||("phone".equals(channel)&&!Set.of("sign-in","bind","migration").contains(purpose)))throw invalid();
        String value="email".equals(channel)?email(input.identifier):phone(input.identifier);
        if("phone".equals(channel)){
            String digits=value.substring(1);
            String region=destinations.region(digits).orElse(null);
            if(region==null){
                if(destinations.isValidMobile(digits))throw new Failure(400,"LOGIN_REGION_UNAVAILABLE","当前暂不支持向该地区发送验证码");
                throw invalid();
            }
            if(!destinations.availableRegions(phoneEnabled,phoneInternationalEnabled).contains(region))
                throw new Failure(400,"LOGIN_REGION_UNAVAILABLE","当前暂不支持向该地区发送验证码");
        }
        String creator=boundCreator(request);
        if("bind".equals(purpose)){
            if(!"phone".equals(channel)||!identities.canBindPhone(creator))throw expired();
            requireLegacyPhoneBinding(creator);
        }
        if("migration".equals(purpose)&&canary!=null)throw invalid();
        var proof=GOOGLE_LINK.equals(purpose)?requireGoogleLink(request,value,null):null;
        var routing=routingFor(channel,value);
        if(proof!=null&&routing==null)throw expired();
        rateRoutedCodeRequest(request,value,true,routing);
        var route=proof==null?resolve(routing,channel,value,purpose,creator):proof.choice();
        if(proof!=null)value=proof.locator().value();
        String target=value;
        var client=client(routing,route);var caps=client.capabilities();
        boolean routedRegistration=route!=null&&route.newAccount()&&!"bind".equals(purpose);
        if(routedRegistration&&"phone".equals(channel)&&(!caps.phone()||!caps.phoneRegistration()))
            throw new Failure(409,"LOGIN_PHONE_REGISTRATION_UNAVAILABLE","暂不支持手机号注册，请使用邮箱注册。");
        if("email".equals(channel)?!emailEnabled||!caps.emailCode()||("reset".equals(purpose)&&!caps.reset()):!phoneEnabled||!caps.phone())throw unavailable();
        if(routedRegistration&&"email".equals(channel)&&!caps.emailRegistration())throw unavailable();
        return withFlow(request,true,routing,slot -> {
            if(routing!=null)rate(request,target,true);
            String event="register".equals(purpose)||routedRegistration?"Register":"reset".equals(purpose)?"ForgotPassword":"SignIn";
            try{
                LogtoNativeClient.Interaction flow;
                if (proof != null) {
                    flow = routing.beginGoogleLink(proof);
                } else if ("email".equals(channel) && "Register".equals(event)) {
                    String emailLocale = "zh-CN".equals(input.locale) ? "zh-CN" : "en";
                    flow = client.begin(event, emailLocale);
                } else {
                    flow = client.begin(event);
                }
                String verification=client.sendCode(flow,channel,target,event);
                slot.pending=new Pending(creator,CreatorSessionFilter.token(request),channel,target,purpose,verification,flow,route);
                return ok(Map.of("sent",true,"resendAfter",60));
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
        });
    }

    @PostMapping("/register") public ResponseEntity<Map<String,Object>> register(@RequestBody Credentials input,HttpServletRequest request,HttpServletResponse response){
        String value=email(input.email);password(input.password,true);code(input.code);
        var routing=routingFor("email",value);
        rateRoutedCodeRequest(request,value,false,routing);
        return withFlow(request,false,routing,slot -> {
            Pending pending=verificationPending(request,slot,"email",value,"register");var client=client(slot.router,pending.route);
            try{
                if (!pending.codeVerified) {
                    client.verifyCode(pending.flow,"email",value,pending.verification,input.code);
                    pending.codeVerified = true;
                }
                confirmNew(slot,pending);
                client.registrationPassword(pending.flow,input.password);
                if(pending.route!=null)
                    return finishRegistration(request,response,slot,client,pending);
                client.identify(pending.flow,pending.verification);
                return finish(request,response,slot,client,pending.flow,"email",value,pending.route);
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
        });
    }

    @PostMapping("/password/reset") public ResponseEntity<Map<String,Object>> reset(@RequestBody Credentials input,HttpServletRequest request){
        String value=email(input.email);password(input.password,true);code(input.code);rate(request,value,false);
        return withFlow(request,false,routingFor("email",value),slot -> {
            Pending pending=pending(request,slot,"email",value,"reset");var client=client(slot.router,pending.route);
            try{
                if (!pending.codeVerified) {
                    client.verifyCode(pending.flow,"email",value,pending.verification,input.code);
                    pending.codeVerified = true;
                }
                if (!pending.identified) {
                    client.identify(pending.flow,pending.verification);
                    pending.identified = true;
                }
                slot.ensureOwned();
                client.resetPassword(pending.flow,input.password);
                if(pending.route==null)identities.revokeSessionsForVerifiedEmail(value);
                else identities.revokeSessionsForOwner(pending.route.owner());
                slot.pending=null;
                return ok(Map.of("reset",true));
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
        });
    }

    @PostMapping("/phone/sign-in") public ResponseEntity<Map<String,Object>> phoneSignIn(@RequestBody Credentials input,HttpServletRequest request,HttpServletResponse response){
        return codeSignIn("phone",phone(input.phone),input.code,request,response);
    }
    @PostMapping("/phone/bind") public ResponseEntity<Map<String,Object>> bindPhone(@RequestBody Credentials input,HttpServletRequest request){
        String value=phone(input.phone);code(input.code);rate(request,value,false);
        return withFlow(request,false,routingFor("phone",value),slot -> {
            Pending pending=pending(request,slot,"phone",value,"bind");
            requireLegacyPhoneBinding(pending.creator);
            var client=client(slot.router,pending.route);
            try{
                client.verifyCode(pending.flow,"phone",value,pending.verification,input.code);
                try{client.identify(pending.flow,pending.verification);}
                catch(LogtoNativeClient.ProviderFailure missing){
                    if(!"user.user_not_exist".equals(missing.code()))throw missing;
                    confirmNew(slot,pending);
                    client.switchToRegister(pending.flow);client.identify(pending.flow,pending.verification);
                }
                var verified=client.complete(pending.flow);
                if(verified.phone()==null||!value.equals("+"+verified.phone().replaceFirst("^\\+","")))throw invalid();
                slot.ensureOwned();
                try{
                    String token=CreatorSessionFilter.token(request);
                    if(pending.route==null)identities.bindPhone(token,pending.creator,issuer,verified.subject(),verified.phone());
                    else slot.router.completePhoneBinding(LogtoAccountRouter.Locator.of("phone",value),pending.route,token,
                        pending.creator,verified.subject(),verified.phone());
                }
                catch(DomainException conflict){throw new Failure(409,"LOGIN_ACCOUNT_CONFLICT","该手机号或当前账号已绑定");}
                slot.pending=null;return ok(Map.of("bound",true));
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
        });
    }
    @PostMapping("/email/sign-in") public ResponseEntity<Map<String,Object>> emailSignIn(@RequestBody Credentials input,HttpServletRequest request,HttpServletResponse response){
        return codeSignIn("email",email(input.email),input.code,request,response);
    }
    @PostMapping("/migration") public ResponseEntity<Map<String,Object>> migrate(@RequestBody Credentials input,
                                                                                  HttpServletRequest request,HttpServletResponse response){
        if(canary!=null || routers.get()==null || (input.email==null)==(input.phone==null))throw invalid();
        String channel=input.email==null?"phone":"email";
        String value=input.email==null?phone(input.phone):email(input.email);
        return finishCode(channel,value,input.code,"migration",request,response);
    }

    @GetMapping("/google/link") public ResponseEntity<Map<String,Object>> pendingGoogleLink(HttpServletRequest request) {
        boundCreator(request);
        return ok(Map.of("email",requireGoogleLink(request,null,null).locator().value()));
    }

    @PostMapping("/google/link") public ResponseEntity<Map<String,Object>> linkGoogle(@RequestBody Credentials input,
            HttpServletRequest request,HttpServletResponse response){
        String value=LogtoAccountRouter.Locator.of("email",email(input.email)).value();
        code(input.code);
        var proof=requireGoogleLink(request,value,null);
        var routing=routingFor("email",value);
        if(routing==null)throw expired();
        rateRoutedCodeRequest(request,value,false,routing);
        return withFlow(request,false,routing,slot->{
            var pending=verificationPending(request,slot,"email",value,GOOGLE_LINK);
            if(!pending.flow.snapshot().state().equals(proof.flow().state()))throw expired();
            var local=client(routing,pending.route);
            try {
                local.verifyCode(pending.flow,"email",value,pending.verification,input.code);
                local.identify(pending.flow,pending.verification);
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
            slot.ensureOwned();
            var claimed=requireGoogleLink(request,value,pending.flow.snapshot().state());
            slot.pending=null;
            String token=CreatorSessionFilter.token(request), creator=boundCreator(request);
            try {
                return signedIn(request,response,slot,creator,routing.finishGoogleLink(claimed,pending.flow,token,creator));
            }catch(DomainException error){throw routeFailure(error);}
            catch(LogtoNativeClient.ProviderFailure error){throw failure(error,false);}
        });
    }

    private LogtoAccountRouter.GoogleLinkProof requireGoogleLink(HttpServletRequest request,String value,String consumeState){
        var oauth=google==null?null:google.getIfAvailable();
        if(oauth==null)throw expired();
        try {
            var proof=oauth.googleLink(request,value,consumeState);
            if(proof==null)throw expired();
            return proof;
        }catch(SharedLoginState.Busy error){throw limited(2);}
        catch(SharedLoginState.Unavailable error){throw unavailable();}
    }

    private ResponseEntity<Map<String,Object>> codeSignIn(String channel,String value,String code,HttpServletRequest request,HttpServletResponse response){
        return finishCode(channel,value,code,"sign-in",request,response);
    }

    private ResponseEntity<Map<String,Object>> finishCode(String channel,String value,String code,String purpose,
                                                           HttpServletRequest request,HttpServletResponse response){
        code(code);
        var routing=routingFor(channel,value);
        rateRoutedCodeRequest(request,value,false,routing);
        return withFlow(request,false,routing,slot -> {
            Pending pending=verificationPending(request,slot,channel,value,purpose);var client=client(slot.router,pending.route);
            try{
                if(!pending.codeVerified){
                    client.verifyCode(pending.flow,channel,value,pending.verification,code);
                    if(pending.route!=null&&(pending.route.newAccount()||pending.route.recovery()))pending.codeVerified=true;
                }
                if(pending.route!=null&&pending.route.newAccount()){
                    confirmNew(slot,pending);
                    return finishRegistration(request,response,slot,client,pending);
                }
                try{client.identify(pending.flow,pending.verification);}
                catch(LogtoNativeClient.ProviderFailure missing){
                    if(pending.route!=null||!"user.user_not_exist".equals(missing.code()))throw missing;
                    client.switchToRegister(pending.flow);client.identify(pending.flow,pending.verification);
                }
                return finish(request,response,slot,client,pending.flow,channel,value,pending.route);
            }catch(LogtoNativeClient.ProviderFailure error){throw failure(error,true);}
        });
    }

    private ResponseEntity<Map<String,Object>> finish(HttpServletRequest request,HttpServletResponse response,Slot slot,
            LogtoNativeClient client,LogtoNativeClient.Interaction flow,String channel,String value,LogtoAccountRouter.Choice route){
        String creator=boundCreator(request);
        var signed=bind(request,slot,channel,value,route,creator,client.complete(flow));
        return signedIn(request,response,slot,creator,signed);
    }

    private ResponseEntity<Map<String,Object>> finishRegistration(HttpServletRequest request,HttpServletResponse response,
            Slot slot,LogtoNativeClient client,Pending pending){
        String creator=boundCreator(request);
        var locator=LogtoAccountRouter.Locator.of(pending.channel,pending.value);
        slot.ensureOwned();
        try {
            var signed=slot.router.register(locator,pending.route,()->client.identify(pending.flow,pending.verification),
                ()->client.complete(pending.flow),
                verified->bind(request,slot,pending.channel,pending.value,pending.route,creator,verified));
            return signedIn(request,response,slot,creator,signed);
        } catch(DomainException error) {
            if("LOGIN_REGISTRATION_CLOSED".equals(error.code()))pending.attempts--;
            throw routeFailure(error);
        }
    }

    private IdentityApi.Session bind(HttpServletRequest request,Slot slot,String channel,String value,
            LogtoAccountRouter.Choice route,String creator,LogtoNativeClient.VerifiedUser verified){
        // The verified token/userinfo must prove the exact identifier entered in this browser flow.
        if("email".equals(channel)?verified.email()==null||!value.equalsIgnoreCase(verified.email()):verified.phone()==null||!value.equals("+"+verified.phone().replaceFirst("^\\+","")))throw new Failure(401,"LOGIN_INVALID_CREDENTIALS","身份验证未通过，请重试");
        slot.ensureOwned();
        try{
            String token=CreatorSessionFilter.token(request);
            return route==null?identities.signIn(token,creator,issuer,verified.subject(),verified.email(),verified.phone(),verified.name())
                :slot.router.complete(LogtoAccountRouter.Locator.of(channel,value),route,token,creator,verified.subject(),
                    verified.email(),verified.phone(),verified.name());
        } catch(DomainException conflict){throw routeFailure(conflict);}
    }

    private ResponseEntity<Map<String,Object>> signedIn(HttpServletRequest request,HttpServletResponse response,Slot slot,
            String creator,IdentityApi.Session signed){
        slot.pending=null;
        GuestDraftAssociation.prepare(request,creator,signed.creatorId(),signed.token(),shared);
        GuestDraftAssociation.rotate(request);
        response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("QF_SESSION",signed.token()).httpOnly(true).secure(request.isSecure()).sameSite("Lax").path("/api").maxAge(Duration.ofDays(30)).build().toString());
        return ok(Map.of("authenticated",true));
    }
    private Pending pending(HttpServletRequest request,Slot slot,String channel,String value,String purpose){
        String creator=boundCreator(request);
        Pending p=slot.pending;
        if(p==null||(p.route==null)!=(slot.router==null)||System.currentTimeMillis()-p.started>600000||!p.creator.equals(creator)||!p.tokenHash.equals(hash(CreatorSessionFilter.token(request)))
            ||!p.channel.equals(channel)||!p.value.equals(value)||!p.purpose.equals(purpose)||p.attempts++>=5){slot.pending=null;throw expired();}
        return p;
    }
    private Pending verificationPending(HttpServletRequest request,Slot slot,String channel,String value,String purpose){
        var pending=pending(request,slot,channel,value,purpose);
        if(slot.router!=null&&!pending.codeVerified){
            try { rate(request,value,false); }
            catch(Failure limited) { pending.attempts--; throw limited; }
        }
        return pending;
    }
    private <T> T withFlow(HttpServletRequest request,boolean create,LogtoAccountRouter routing,java.util.function.Function<Slot,T> operation){
        Slot slot=new Slot(routing);
        SharedLoginState state=canary!=null&&routing!=null?canary.state():shared;
        if(state!=null){
            String token=CreatorSessionFilter.token(request);
            if(token==null || token.isBlank())throw expired();
            String namespace=routing==null?issuer:routing.stateNamespace();
            if(canary!=null&&routing!=null)namespace+="|canary";
            var claim=state.take(hash(namespace+"|"+token));
            slot.claim=claim;
            try{
                if(claim.original()!=null){
                    var saved=FLOW_JSON.readValue(claim.original(),SavedPending.class);
                    if(System.currentTimeMillis()-saved.started()<=600_000)slot.pending=new Pending(saved,issuer);
                }
                return operation.apply(slot);
            }finally{
                var p=slot.pending;
                claim.finish(p==null?null:FLOW_JSON.writeValueAsBytes(snapshot(p)),p==null?0:p.started+600_000);
            }
        }
        HttpSession browser=create?request.getSession(true):session(request);
        synchronized(browser){
            if(create)browser.setMaxInactiveInterval(600);
            slot.pending=(Pending)browser.getAttribute(PENDING);
            try{return operation.apply(slot);}
            finally{
                // A successful login rotates the session. Never write pending state into its successor.
                if(request.getSession(false)==browser){
                    if(slot.pending==null)browser.removeAttribute(PENDING);
                    else browser.setAttribute(PENDING,slot.pending);
                }
            }
        }
    }
    private String boundCreator(HttpServletRequest request){return identity.resolve(CreatorSessionFilter.token(request)).orElseThrow(NativeAuthController::expired);}
    private static HttpSession session(HttpServletRequest request){var session=request.getSession(false);if(session==null)throw expired();return session;}
    private static LogtoNativeClient.Capabilities capabilities(LogtoNativeClient client) {
        try{return client.capabilities();}catch(RuntimeException unavailable){return null;}
    }
    private LogtoNativeClient client(LogtoAccountRouter routing,LogtoAccountRouter.Choice choice) {
        var cloud=clients.getIfAvailable();
        if(cloud==null)throw unavailable();
        return choice==null?cloud:routing.client(choice,cloud);
    }
    private LogtoAccountRouter routingFor(String channel,String value) {
        if(canary==null)return routers.get();
        if(!"email".equals(channel)||!canary.includes(value))return null;
        if(!canary.active())throw unavailable();
        try {
            var routing=routers.get();
            if(routing!=null)return routing;
        } catch(org.springframework.beans.BeansException failure) {
            // A canary dependency failure must never send the selected account to the legacy provider.
        }
        throw unavailable();
    }
    private void requireLegacyPhoneBinding(String creator) {
        if(canary!=null&&identities.profile(creator).map(profile->canary.includes(profile.email())).orElse(false))
            throw invalid();
    }
    private LogtoAccountRouter.Choice resolve(LogtoAccountRouter routing,String channel,String value,String purpose,String creator) {
        if(routing==null){if("migration".equals(purpose))throw invalid();return null;}
        var contact=LogtoAccountRouter.Locator.of(channel,value);
        try{
            if("migration".equals(purpose))return routing.migration(contact,creator);
            if("bind".equals(purpose))return routing.forPhoneBinding(contact,creator);
            var choice=Set.of("sign-in","register").contains(purpose)
                ?routing.resolveForCode(contact,"email".equals(channel)&&"sign-in".equals(purpose)):routing.resolve(contact);
            if(!choice.allowed() || ("register".equals(purpose) && !choice.newAccount())
                || (Set.of("password","reset").contains(purpose) && choice.newAccount()))
                throw LogtoAccountRouter.failure(choice.kind());
            return choice;
        }catch(DomainException error){throw routeFailure(error);}
    }
    private void confirmNew(Slot slot,Pending pending) {
        if(pending.route!=null)try{
            slot.router.confirmNew(LogtoAccountRouter.Locator.of(pending.channel,pending.value),pending.route);
        }catch(DomainException error){
            if(Set.of("LOGIN_DIRECTORY_BUSY","LOGIN_REGISTRATION_CLOSED").contains(error.code()))pending.attempts--;
            throw routeFailure(error);
        }
    }
    private static Failure routeFailure(DomainException error) {
        if("LOGIN_DIRECTORY_BUSY".equals(error.code())){
            var busy=new Failure(429,error.code(),error.getMessage());
            busy.retryAfter=2;
            return busy;
        }
        if("LOGIN_UNAVAILABLE".equals(error.code()))return unavailable();
        if("LOGIN_REGISTRATION_CLOSED".equals(error.code()))return new Failure(503,error.code(),error.getMessage());
        if("LOGIN_ACCOUNT_REVIEW".equals(error.code()))return new Failure(409,error.code(),error.getMessage());
        return new Failure(409,"LOGIN_ACCOUNT_CONFLICT","当前账号无法合并，请退出后重新登录");
    }
    private void rate(HttpServletRequest request,String identifier,boolean sending){
        try { rateLimiter.acquire(request.getRemoteAddr(),identifier,sending); }
        catch (NativeLoginRateLimiter.Limited limit) { throw limited(limit.retryAfter()); }
    }
    private void rateRoutedCodeRequest(HttpServletRequest request,String value,boolean sending,LogtoAccountRouter routing){
        if(routing==null){
            rate(request,value,sending);
            return;
        }
        try { rateLimiter.acquireRoutedCodeRequest(request.getRemoteAddr(),sending); }
        catch (NativeLoginRateLimiter.Limited limit) { throw limited(limit.retryAfter()); }
    }
    private static String email(String value){if(value==null||value.length()>254||!EMAIL.matcher(value.trim()).matches())throw invalid();return value.trim();}
    private static String phone(String value){if(value==null||!PHONE.matcher(value).matches())throw invalid();return value;}
    private static void password(String value,boolean creating){if(value==null||value.length()<(creating?8:1)||value.length()>128)throw invalid();}
    private static void code(String value){if(value==null||!value.matches("[0-9]{6}"))throw invalid();}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Objects.toString(value,"").getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    private static Failure invalid(){return new Failure(400,"INVALID_LOGIN_INPUT","请检查邮箱、手机号、密码或验证码格式");}
    private static Failure expired(){return new Failure(409,"LOGIN_FLOW_EXPIRED","登录已过期，请重新获取验证码或刷新后重试");}
    private static Failure unavailable(){return new Failure(503,"LOGIN_UNAVAILABLE","此登录方式暂不可用，请稍后重试");}
    private static Failure limited(){return limited(60);}
    private static Failure limited(long retryAfter){
        var failure=new Failure(429,"LOGIN_RATE_LIMITED","操作较频繁，请稍后重试");
        failure.retryAfter=retryAfter;
        return failure;
    }
    private static Failure failure(LogtoNativeClient.ProviderFailure error,boolean code){
        org.slf4j.LoggerFactory.getLogger(NativeAuthController.class).warn("Native authentication rejected: status={}, code={}",error.status(),error.code().replaceAll("[^a-zA-Z0-9_.-]","_"));
        if(error.status()>=500||error.status()==403)return unavailable();
        if(Set.of("user.email_already_in_use","user.phone_already_in_use").contains(error.code()))return new Failure(409,"LOGIN_ACCOUNT_EXISTS","该账号已注册，请登录或找回密码");
        if(error.status()==429||error.code().contains("attempts"))return limited();
        if(error.code().startsWith("password.")||error.code().contains("password_policy")||error.code().contains("same_password"))return new Failure(400,"LOGIN_PASSWORD_REJECTED","密码不符合要求，请尝试其他密码");
        if(code&&Set.of("session.not_found","session.verification_failed","session.verification_session_not_found","session.invalid_credentials").contains(error.code()))return expired();
        if(code&&!error.code().startsWith("verification_code."))return unavailable();
        return new Failure(code?400:401,code?"LOGIN_CODE_INVALID":"LOGIN_INVALID_CREDENTIALS",code?"验证码无效或操作未完成，请检查后重试":"邮箱或密码不正确，请重试");
    }
    @ExceptionHandler(Failure.class) ResponseEntity<Map<String,Object>> failure(Failure error){
        var builder=ResponseEntity.status(error.status).cacheControl(CacheControl.noStore());if(error.status==429)builder.header("Retry-After",Long.toString(error.retryAfter));
        return builder.body(Map.of("code",error.code,"message",error.getMessage()));
    }
    @ExceptionHandler(SharedLoginState.Busy.class) ResponseEntity<Map<String,Object>> busyFlow(){
        return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).header("Retry-After","1")
                .body(Map.of("code","LOGIN_FLOW_BUSY","message","上一步登录操作仍在处理，请稍后重试"));
    }
    @ExceptionHandler(SharedLoginState.Unavailable.class) ResponseEntity<Map<String,Object>> sharedUnavailable(){return failure(unavailable());}
    @ExceptionHandler(LogtoNativeClient.ProviderFailure.class) ResponseEntity<Map<String,Object>> providerFailure(LogtoNativeClient.ProviderFailure error){return failure(failure(error,false));}
    private static ResponseEntity<Map<String,Object>> ok(Map<String,Object> body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);}
}
