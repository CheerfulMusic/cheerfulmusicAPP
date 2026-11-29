package com.qingfeng.music.server.security;

import com.qingfeng.music.credits.CreationSpending;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** A customer API request needs server-issued authority for every creative debit. */
@Component @Profile({"mysql","test"})
public class CreationSpendingFilter extends OncePerRequestFilter {
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/api/");
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        try (var scope=CreationSpending.requireApproval()) { chain.doFilter(request,response); }
    }
}
