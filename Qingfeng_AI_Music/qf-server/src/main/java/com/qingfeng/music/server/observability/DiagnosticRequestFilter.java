package com.qingfeng.music.server.observability;

import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Runs after authentication. HTTP metrics start in the agent before security filters. */
public final class DiagnosticRequestFilter extends OncePerRequestFilter {
    public DiagnosticRequestFilter(DiagnosticAuthorizations grants){}
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(request.getRequestURI().startsWith("/api/app/analytics/trace") || auth==null || !(auth.getPrincipal() instanceof CreatorPrincipal creator)) {chain.doFilter(request,response);return;}
        Object subject=request.getAttribute("qf.diagnostic.subject");
        if(!(subject instanceof String value)){chain.doFilter(request,response);return;}
        try(var scope=DiagnosticScope.authorized(value)){response.setHeader("X-QF-Trace-Id",io.opentelemetry.api.trace.Span.current().getSpanContext().getTraceId());chain.doFilter(request,response);}
    }
}
