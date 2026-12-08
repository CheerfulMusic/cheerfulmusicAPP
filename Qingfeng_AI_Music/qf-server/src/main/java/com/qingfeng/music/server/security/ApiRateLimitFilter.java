package com.qingfeng.music.server.security;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.time.Clock;
import java.util.*;

/** DB Agent admission remains independent. Optional Redis shares HTTP buckets across instances. */
public final class ApiRateLimitFilter extends OncePerRequestFilter {
    @FunctionalInterface public interface SharedGate {boolean allow(String key,int limit);}
    // A session can use separate read, write and analytics buckets in the same minute.
    private static final int MAX_LOCAL_BUCKETS = 32_768;
    private final Map<String,Integer> buckets=new HashMap<>();
    private long localWindow=Long.MIN_VALUE;
    private static final String VERIFIED_WEBHOOK_GATE = ApiRateLimitFilter.class.getName() + ".verifiedWebhook";
    private final Clock clock;
    private final SharedGate shared;
    private final int webhookLimit;
    private final LoginTrafficPolicy login;
    private static final Set<String> LOGIN_READS = Set.of("/api/public/invite/status", "/api/public/summit/status", "/api/public/hot-songs", "/api/public/discover",
        "/api/public/auth/google/status", "/api/public/auth/google/callback",
        "/api/public/auth/logto/status", "/api/public/auth/logto/callback", "/api/public/auth/native/status", "/api/public/auth/native/google/link");
    private static final Set<String> LOGIN_WRITES = Set.of("/api/public/session", "/api/public/session/logout",
        "/api/public/invite/enter", "/api/public/summit/scan", "/api/public/auth/google/start", "/api/public/auth/logto/start",
        "/api/public/auth/native/code", "/api/public/auth/native/register", "/api/public/auth/native/password/sign-in",
        "/api/public/auth/native/password/reset", "/api/public/auth/native/email/sign-in", "/api/public/auth/native/google/link",
        "/api/public/auth/native/phone/sign-in", "/api/public/auth/native/phone/bind", "/api/public/auth/native/migration");
    public ApiRateLimitFilter(){this(Clock.systemUTC());}
    public ApiRateLimitFilter(Clock clock){this(clock,null);}
    public ApiRateLimitFilter(Clock clock,SharedGate shared){this(clock,shared,600);}
    public ApiRateLimitFilter(Clock clock,SharedGate shared,int webhookLimit){
        this(clock,shared,webhookLimit,LoginTrafficPolicy.defaults());
    }
    public ApiRateLimitFilter(Clock clock,SharedGate shared,int webhookLimit,LoginTrafficPolicy login){
        if(webhookLimit<1||webhookLimit>1_000_000)throw new IllegalArgumentException("Invalid webhook rate limit");
        this.clock=clock;this.shared=shared;this.webhookLimit=webhookLimit;this.login=Objects.requireNonNull(login);
    }
    public boolean allow(String key,int limit){
        if(shared!=null)return shared.allow(key,limit);
        return allowLocal(key,limit);
    }
    private synchronized boolean allowLocal(String key,int limit){
        long window=clock.millis()/60000;
        if (window > localWindow) {
            buckets.clear();
            localWindow = window;
        }
        Integer count = buckets.get(key);
        if (count == null && buckets.size() >= MAX_LOCAL_BUCKETS) return false;
        int used = count == null ? 0 : count;
        if (used >= limit) return false;
        buckets.put(key, used + 1);
        return true;
    }
    public static void admitVerifiedWebhook(HttpServletRequest request) {
        if (request.getAttribute(VERIFIED_WEBHOOK_GATE) instanceof Runnable gate) gate.run();
    }

    private void checkVerifiedWebhook(String path, HttpServletResponse response) {
        boolean admitted;
        try {
            admitted = allow("verified-payment-webhook:" + path, webhookLimit);
        } catch (RuntimeException unavailable) {
            response.setHeader("Retry-After", "30");
            response.setHeader("Cache-Control", "no-store");
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Payment callback admission unavailable");
        }
        if (!admitted) {
            response.setHeader("Retry-After", "60");
            response.setHeader("Cache-Control", "no-store");
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Payment callback rate limit");
        }
    }

    protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
        String path=request.getRequestURI();
        if(!path.startsWith("/api/")||path.equals("/api/public/system/info")||path.equals("/api/public/csrf")){chain.doFilter(request,response);return;}
        boolean write=!Set.of("GET","HEAD","OPTIONS").contains(request.getMethod());
        boolean analytics="POST".equals(request.getMethod())&&path.equals("/api/public/events");
        boolean webhook="POST".equals(request.getMethod())&&Set.of("/api/public/payments/airwallex/webhook","/api/public/paypal/webhook","/api/public/stripe/webhook").contains(path);
        if (webhook) {
            long maxBody = path.equals("/api/public/paypal/webhook") ? 262_144 : 1_000_000;
            if (request.getContentLengthLong() > maxBody) {
                response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
                return;
            }
            request.setAttribute(VERIFIED_WEBHOOK_GATE, (Runnable) () -> checkVerifiedWebhook(path,response));
            // Stripe and Airwallex verify the request locally before spending any admission quota.
            if (!path.equals("/api/public/paypal/webhook")) {
                chain.doFilter(request,response);
                return;
            }
        }
        boolean coverNotice = "POST".equals(request.getMethod())
            && path.startsWith(com.qingfeng.music.server.ai.CoverCapacityCallbacks.PREFIX);
        var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        String sourceIp=request.getRemoteAddr();
        String actor=auth!=null&&auth.getPrincipal() instanceof CreatorPrincipal creator?creator.id():sourceIp;
        // Bound remote PayPal verification per transport source before contacting the provider.
        String key=coverNotice?"cover-provider-notice:"+actor:webhook?"paypal-verification:"+sourceIp
                :analytics?"analytics:"+sourceIp:(write?"write:":"read:")+actor;
        int limit=coverNotice?3000:webhook?webhookLimit:analytics?300:write?60:180;
        if ("POST".equals(request.getMethod()) && path.equals("/api/public/auth/sms/deliver")) {
            key="login-sms-callback:"+request.getRemoteAddr(); limit=login.smsCallbackIpPerMinute();
        } else if (("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())) && LOGIN_READS.contains(path)) {
            key="login-read:"+request.getRemoteAddr(); limit=login.httpReadIpPerMinute();
        } else if ("POST".equals(request.getMethod()) && LOGIN_WRITES.contains(path)) {
            key="login-write:"+request.getRemoteAddr(); limit=login.httpWriteIpPerMinute();
        }
        boolean allowed;
        try{allowed=allow(key,limit);}
        catch(RuntimeException unavailable){response.setStatus(503);response.setHeader("Retry-After","30");response.setHeader("Cache-Control","no-store");response.setContentType("application/json;charset=UTF-8");response.getWriter().write("{\"code\":\"RATE_LIMIT_UNAVAILABLE\",\"message\":\"请求调度暂不可用，请稍后重试\"}");return;}
        if(!allowed){
            response.setStatus(429);response.setHeader("Retry-After","60");response.setHeader("Cache-Control","no-store");response.setContentType("application/json;charset=UTF-8");response.getWriter().write("{\"code\":\"RATE_LIMITED\",\"message\":\"操作较频繁，请稍后再试\"}");return;
        }
        chain.doFilter(request,response);
    }
}
