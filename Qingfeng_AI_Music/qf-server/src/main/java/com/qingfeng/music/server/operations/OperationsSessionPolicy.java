package com.qingfeng.music.server.operations;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.filter.OncePerRequestFilter;

/** The servlet's last-access time includes polling; staff inactivity deliberately does not. */
final class OperationsSessionPolicy {
    private static final String STARTED = OperationsSessionPolicy.class.getName() + ".started";
    private static final String ACTIVE = OperationsSessionPolicy.class.getName() + ".active";
    private final Clock clock;
    private final long idleMillis;
    private final long maximumMillis;

    OperationsSessionPolicy(Clock clock, Duration idle, Duration maximum) {
        if (idle.isNegative() || idle.isZero() || maximum.compareTo(idle) < 0
                || maximum.toSeconds() > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid operations session timeouts");
        this.clock = clock;
        this.idleMillis = idle.toMillis();
        this.maximumMillis = maximum.toMillis();
    }

    private void start(HttpSession session, long now) {
        session.setAttribute(STARTED, now);
        session.setAttribute(ACTIVE, now);
        session.setMaxInactiveInterval(Math.toIntExact(idleMillis / 1000));
    }

    AuthenticationSuccessHandler loginSuccess() {
        return (request, response, authentication) -> {
            start(request.getSession(), clock.millis());
            response.sendRedirect("/");
        };
    }

    OncePerRequestFilter filter() {
        return new OncePerRequestFilter() {
            @Override protected boolean shouldNotFilter(HttpServletRequest request) {
                return request.getServletPath().startsWith("/api/admin/auth/");
            }

            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws IOException, ServletException {
                var authentication = SecurityContextHolder.getContext().getAuthentication();
                if (authentication == null || !authentication.isAuthenticated()
                        || authentication instanceof AnonymousAuthenticationToken) {
                    chain.doFilter(request, response);
                    return;
                }
                var session = request.getSession(false);
                boolean expired = session == null;
                if (session != null) {
                    try {
                        synchronized (session) {
                            long now = clock.millis();
                            if (!(session.getAttribute(STARTED) instanceof Long)) {
                                // Existing sessions never receive a new absolute lifetime on each request.
                                start(session, session.getCreationTime());
                            }
                            long started = (Long) session.getAttribute(STARTED);
                            long active = (Long) session.getAttribute(ACTIVE);
                            expired = now - started >= maximumMillis || now - active >= idleMillis;
                            // GET polls, media requests and session checks cannot keep an unattended tab alive.
                            if (!expired && !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod()))
                                session.setAttribute(ACTIVE, now);
                        }
                    } catch (IllegalStateException concurrentLogout) { expired = true; }
                }
                if (expired) {
                    try { new SecurityContextLogoutHandler().logout(request, response, authentication); }
                    catch (IllegalStateException concurrentLogout) { SecurityContextHolder.clearContext(); }
                    response.setStatus(401);
                    response.setHeader("Cache-Control", "no-store");
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"message\":\"登录已过期，请重新登录。当前页面的编辑内容仍保留。\"}");
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
