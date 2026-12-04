package com.qingfeng.music.server.web;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Runs after authorization, before any public sample CDN redirect. A guest creator cookie is not a login. */
public final class GuestListeningFilter extends OncePerRequestFilter {
    private static final String ATTRIBUTE = GuestListeningFilter.class.getName();
    private final ListeningIdentity identity;
    private final GuestAudioPreviews previews;
    public record Preview(GuestAudioPreviews service, String key) {}
    public GuestListeningFilter(IdentityApi identity, JdbcTemplate db, GuestAudioPreviews previews) {
        this.identity = new ListeningIdentity(identity, db); this.previews = previews;
    }
    public static boolean publicAudio(String path) {
        return path.matches("/api/public/(?:artists/[^/]+/songs/[^/]+/[0-9]+/(?:audio|profile-audio)|discover/songs/[^/]+/[0-9]+/audio|editorial/uploads/[0-9a-fA-F-]{36}/audio|gifts/[A-Za-z0-9_-]{43}/audio)")
                || path.matches("/api/songs/[A-Za-z0-9_-]{43}/audio")
                || path.startsWith("/api/public/listening/samples/") && path.endsWith(".mp3");
    }
    public static Preview current() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
            return (Preview) attributes.getRequest().getAttribute(ATTRIBUTE);
        return null;
    }
    public static Preview current(HttpServletRequest request) { return (Preview) request.getAttribute(ATTRIBUTE); }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        if (("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())) && publicAudio(path)
                && !CreatorSessionFilter.isGiftDownload(request)) {
            boolean signedIn = identity.signedIn(request);
            if (!signedIn) request.setAttribute(ATTRIBUTE, new Preview(previews,
                com.qingfeng.music.server.web.publicapi.ListeningController.samplePath(path)));
            response.setHeader("Cache-Control", "private, no-store");
            response.addHeader("Vary", "Cookie");
        }
        chain.doFilter(request, response);
    }
}
