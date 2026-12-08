package com.qingfeng.music.server.invite;

import com.qingfeng.music.server.web.publicapi.WechatSelfCardController;
import com.qingfeng.music.server.web.RecommendationOssRedirect;

import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;

/** 内测期间只拦截 /api 与 /media；页面、静态资源、门禁端点、支付回调与已放行会话不受影响。 */
public final class InviteGateFilter extends OncePerRequestFilter {
    private static final Set<String> ENTRANCES = Set.of(
            "/api/public/invite/status", "/api/public/invite/enter");
    private static final Set<String> WEBHOOKS = Set.of(
            "/api/public/payments/airwallex/webhook", "/api/public/paypal/webhook", "/api/public/stripe/webhook", "/api/public/auth/sms/deliver",
            WechatSelfCardController.CALLBACK);
    private static final Set<String> ANALYTICS = Set.of(
            "/api/public/events", "/api/app/analytics/access", "/api/app/analytics/summary");
    private static final String GOOGLE_CALLBACK = "/api/public/auth/google/callback";
    private static final Set<String> SUMMIT_LOGIN_GET = Set.of(
            "/api/public/csrf", "/api/public/auth/native/status", "/api/public/auth/native/google/link", "/api/public/auth/google/status", GOOGLE_CALLBACK,
            "/api/public/auth/logto/status", "/api/public/auth/logto/callback");
    private static final Set<String> SUMMIT_LOGIN_POST = Set.of(
            "/api/public/session", "/api/public/auth/google/start", "/api/public/auth/logto/start",
            "/api/public/auth/native/code", "/api/public/auth/native/register", "/api/public/auth/native/password/sign-in",
            "/api/public/auth/native/password/reset", "/api/public/auth/native/phone/sign-in",
            "/api/public/auth/native/email/sign-in", "/api/public/auth/native/google/link", "/api/app/summit/check-in");
    private static final String PUBLIC_ID = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Pattern ARTIST_READ = Pattern.compile("/api/public/artists/" + PUBLIC_ID
            + "(?:/summit-certificate|/(?:avatar|cover)/" + PUBLIC_ID + "|/songs/" + PUBLIC_ID + "/[1-9][0-9]{0,18}/(?:audio|cover|lyrics|profile-(?:audio|cover|lyrics))|/albums(?:/" + PUBLIC_ID + "(?:/cover/" + PUBLIC_ID + ")?)?)?");
    private static final String DISCOVER_SONG = "/api/public/discover/songs/" + PUBLIC_ID + "/[1-9][0-9]{0,18}";
    private static final Pattern DISCOVER_SONG_READ = Pattern.compile(DISCOVER_SONG + "(?:/comments|/audio|/cover|/lyrics|/thumbnail[.]png)?");

    private final InviteGateService gate;

    public InviteGateFilter(InviteGateService gate) { this.gate = gate; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!gate.settings().enabled()) {
            chain.doFilter(request, response);
            return;
        }
        String path = request.getServletPath();
        boolean apiLike = path.startsWith("/api/") || path.startsWith("/media/");
        boolean post = "POST".equals(request.getMethod());
        boolean webhook = post && WEBHOOKS.contains(path);
        // Expired invitation access must never prevent revoking an existing login.
        // The logout POST still passes through Spring Security's CSRF protection.
        boolean logout = ("GET".equals(request.getMethod()) && "/api/public/csrf".equals(path))
                || (post && "/api/public/session/logout".equals(path));
        boolean summitScan = post && "/api/public/summit/scan".equals(path);
        boolean summitLogin = ("GET".equals(request.getMethod()) && SUMMIT_LOGIN_GET.contains(path))
                || (post && SUMMIT_LOGIN_POST.contains(path));
        // Public listening may identify/sign in a visitor without granting creation or staff access.
        boolean publicLogin = summitLogin && !"/api/app/summit/check-in".equals(path);
        boolean listening = (("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
                && path.startsWith("/api/public/listening/"));
        boolean legacySample = ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
                && path.endsWith(".mp3") && RecommendationOssRedirect.isSamplePath(path);
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        boolean downloadLink = read && path.matches("/api/public/download-links/[A-Za-z0-9_-]{1,2048}\\.[A-Za-z0-9_-]{43}(?:/file)?");
        boolean publicGift = read && path.matches("/api/public/gifts/[A-Za-z0-9_-]{43}(?:/audio|/cover)?")
                && !CreatorSessionFilter.isGiftDownload(request);
        boolean publicSong = read && (path.matches("/api/songs/[A-Za-z0-9_-]{43}/(?:public|community|audio|cover|thumbnail[.]png|whatsapp-cover[.]jpg)")
                || path.equals("/api/wechat/jssdk-config") || path.equals(WechatSelfCardController.AVAILABILITY)
                || path.equals(WechatSelfCardController.CALLBACK));
        boolean songPlay = "POST".equals(request.getMethod()) && path.matches("/api/songs/[A-Za-z0-9_-]{43}/play");
        boolean publicArtist = read && ARTIST_READ.matcher(path).matches();
        boolean publicDiscoverSong = read && ("/api/public/discover".equals(path) || "/api/public/summit/status".equals(path)
                || "/api/public/summit/artists".equals(path)
                || DISCOVER_SONG_READ.matcher(path).matches()
                || path.matches("/api/public/editorial/banner-images/" + PUBLIC_ID)
                || path.matches("/api/public/editorial/uploads/" + PUBLIC_ID + "/(audio|cover)"));
        boolean analytics = ANALYTICS.contains(path) || ("POST".equals(request.getMethod()) && path.equals("/api/wechat/jssdk-error"));
        // 热歌推荐是首页公开展示，播放计次也不含个人信息；内测门禁不应让它变成 0。
        boolean hotSong = ("GET".equals(request.getMethod()) && ("/api/public/hot-songs".equals(path) || "/api/public/editorial".equals(path)))
                || ("GET".equals(request.getMethod()) && path.matches("/api/public/hot-songs/[a-z0-9-]{1,64}/(?:lyrics|creation-reference)"))
                || ("POST".equals(request.getMethod()) && path.matches("/api/public/hot-songs/[A-Za-z0-9_-]{1,64}/play"));
        boolean summitMedia = read && RecommendationOssRedirect.isSummitMediaPath(path);
        if (!apiLike || downloadLink || publicSong || songPlay || publicGift || publicArtist
                || publicDiscoverSong || listening || legacySample || publicLogin || summitMedia || ENTRANCES.contains(path) || analytics || hotSong || webhook
                || logout || summitScan || (summitLogin && gate.hasPendingSummitScan(request)) || gate.expiresAt(request) > 0) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        if ("GET".equals(request.getMethod()) && GOOGLE_CALLBACK.equals(path)) {
            response.setStatus(HttpServletResponse.SC_FOUND);
            response.setHeader("Location", "/account");
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"INVITE_REQUIRED\",\"message\":\"请先输入内测邀请码\"}");
    }
}
