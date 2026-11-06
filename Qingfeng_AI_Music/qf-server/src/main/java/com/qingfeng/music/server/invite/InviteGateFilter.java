package com.qingfeng.music.server.invite;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;

/** UI assets remain loadable to show the gate; API data and sample media require admission. */
public final class InviteGateFilter extends OncePerRequestFilter {
    private static final Set<String> ENTRANCES = Set.of("/api/public/invite/status", "/api/public/invite/enter");
    private static final Set<String> WEBHOOKS = Set.of("/api/public/payments/airwallex/webhook", "/api/public/paypal/webhook");
    private final InviteGateService gate;
    public InviteGateFilter(InviteGateService gate) { this.gate = gate; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String path = request.getServletPath();
        boolean protectedPath = path.startsWith("/api/") || path.startsWith("/media/");
        // A share token authorizes only this immutable snapshot, never the owner's editor.
        boolean publicGift = ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
            && path.matches("/api/public/gifts/[A-Za-z0-9_-]{43}(?:/audio|/cover)?");
        if (!gate.settings().enabled() || !protectedPath || publicGift || ENTRANCES.contains(path) || ("POST".equals(request.getMethod()) && WEBHOOKS.contains(path)) || gate.expiresAt(request) > 0) {
            chain.doFilter(request, response); return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        if ("GET".equals(request.getMethod()) && path.equals("/api/public/auth/google/callback")) { response.setStatus(302); response.setHeader("Location", "/account"); return; }
        response.setStatus(403);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"INVITE_REQUIRED\",\"message\":\"请先输入内测邀请码\"}");
    }
}
