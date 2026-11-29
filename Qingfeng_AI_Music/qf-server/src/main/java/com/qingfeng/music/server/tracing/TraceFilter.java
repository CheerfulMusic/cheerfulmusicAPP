package com.qingfeng.music.server.tracing;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.LOWEST_PRECEDENCE - 100)
public class TraceFilter extends OncePerRequestFilter {
    private final TraceStore store;
    private final ObjectProvider<IdentityApi> identity;
    @org.springframework.beans.factory.annotation.Value("${qingfeng.observability.enabled:false}") private boolean standard;
    public TraceFilter(TraceStore store, ObjectProvider<IdentityApi> identity) { this.store = store; this.identity = identity; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (standard || !store.enabled() || path == null || !path.startsWith("/api/") || path.startsWith("/api/app/analytics/trace")) { chain.doFilter(request, response); return; }
        long start = System.nanoTime();
        boolean failed = false;
        try { trace(request, response, chain); }
        catch (IOException | ServletException | RuntimeException e) { failed = true; throw e; }
        finally {
            try {
                Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                String route = pattern == null ? "unmatched" : pattern.toString();
                if (route.length() > 200) route = "unmatched";
                store.recordRequest(route, failed ? 500 : response.getStatus(), Math.max(0, (System.nanoTime() - start) / 1_000_000));
            } catch (RuntimeException ignored) { }
        }
    }
    private void trace(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String consent = request.getHeader("X-QF-Diagnostic-Consent");
        if (consent == null || consent.length() > 128) { chain.doFilter(request, response); return; }
        String user = "";
        try {
            var api = identity.getIfAvailable();
            var token = CreatorSessionFilter.token(request);
            if (api != null && token != null) user = api.resolve(token).orElse("");
        } catch (RuntimeException ignored) { }
        long generation = store.authorize(user, consent);
        if (generation < 0) { chain.doFilter(request, response); return; }
        TraceContext context = new TraceContext(user, UUID.randomUUID().toString(), generation);
        Instant started = Instant.now();
        TraceContext.CURRENT.set(context);
        com.qingfeng.music.common.observability.ProviderObservation.install((op, start, success) -> context.external(op.name(), start, success));
        boolean failed = false;
        try { chain.doFilter(request, response); }
        catch (IOException | ServletException | RuntimeException e) { failed = true; throw e; }
        finally {
            com.qingfeng.music.common.observability.ProviderObservation.clear();
            TraceContext.CURRENT.remove();
            try {
                Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                String route = pattern == null ? "unmatched" : pattern.toString();
                if (route.length() > 200) route = "unmatched";
                store.add(new TraceRecord(context.traceId, user, request.getMethod(), route, failed ? 500 : response.getStatus(), started, Math.max(0, (System.nanoTime() - context.started) / 1_000_000), List.copyOf(context.spans)), generation);
            } catch (RuntimeException ignored) { }
        }
    }
}
