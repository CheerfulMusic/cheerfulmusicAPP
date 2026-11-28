package com.qingfeng.music.server.observability;

import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Runs after authentication. HTTP metrics start in the agent before security filters. */
public final class DiagnosticRequestFilter extends OncePerRequestFilter {
    private final DiagnosticAuthorizations grants;
    public DiagnosticRequestFilter(DiagnosticAuthorizations grants){this.grants=grants;}
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(request.getRequestURI().startsWith("/api/app/analytics/trace") || auth==null || !(auth.getPrincipal() instanceof CreatorPrincipal creator)) {chain.doFilter(request,response);return;}
        java.util.Optional<String> subject;
        try { subject=grants.authorize(creator.id(),request.getHeader("X-QF-Diagnostic-Consent")); }
        catch(RuntimeException e){chain.doFilter(request,response);return;}
        if(subject.isEmpty()){chain.doFilter(request,response);return;}
        try(var scope=DiagnosticScope.authorized(subject.get())){response.setHeader("X-QF-Trace-Id",io.opentelemetry.api.trace.Span.current().getSpanContext().getTraceId());chain.doFilter(request,response);}
    }
}
