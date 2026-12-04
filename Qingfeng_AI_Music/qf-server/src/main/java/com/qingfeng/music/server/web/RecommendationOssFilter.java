package com.qingfeng.music.server.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/** Installed after the existing security and invite filters; all other requests remain unchanged. */
public final class RecommendationOssFilter extends OncePerRequestFilter {
    private final RecommendationOssRedirect redirect;
    public RecommendationOssFilter(RecommendationOssRedirect redirect) { this.redirect = redirect; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var guest = GuestListeningFilter.current(request);
        String path = request.getServletPath();
        if (guest != null && path.startsWith("/media/") && path.endsWith(".mp3")) {
            if (!RecommendationOssRedirect.isSamplePath(path)) { response.sendError(404); return; }
            try {
                var clip = guest.service().response(path, redirect.source(path), request.getHeader("Range"));
                response.setStatus(clip.getStatusCode().value());
                clip.getHeaders().forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
                if (!"HEAD".equals(request.getMethod()) && clip.getBody() != null)
                    try (var input = clip.getBody().getInputStream()) { input.transferTo(response.getOutputStream()); }
            } catch (org.springframework.web.server.ResponseStatusException unavailable) {
                response.setHeader("Retry-After", "3"); response.sendError(unavailable.getStatusCode().value());
            } catch (RuntimeException | IOException unavailable) { response.sendError(503); }
            return;
        }
        var location = redirect.destination(request.getServletPath(), request.getMethod(), request.getParameter("reauth") != null);
        if (location.isEmpty()) { chain.doFilter(request, response); return; }
        response.setStatus(HttpServletResponse.SC_FOUND);
        response.setHeader("Location", location.get().toASCIIString());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
    }
}
