package com.qingfeng.music.server.security;

import com.qingfeng.music.server.invite.InviteGateFilter;
import com.qingfeng.music.server.web.publicapi.WechatSelfCardController;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;

/** 公开引导与带令牌的礼物读取；个人写接口要求创建者会话与CSRF。 */
@Configuration(proxyBeanMethods = false)
public class WebSecurityConfiguration {
    private static final Pattern X_PLAYER_PATH = Pattern.compile("/song/[A-Za-z0-9_-]{43}/x-player");
    private static final String SHORT_SONG_PAGE = "/s/{code:[A-Za-z0-9_-]{22}}";
    private static final XFrameOptionsHeaderWriter DENY_FRAMING = new XFrameOptionsHeaderWriter();
    private static final String X_PLAYER_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "img-src 'self'; media-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; "
            + "frame-ancestors https://x.com https://twitter.com https://platform.x.com https://platform.twitter.com";

    private static final String[] SEO_PAGES = {
            "/robots.txt", "/sitemap.xml", "/favicon.ico", "/brand/favicon-96.png", "/brand/favicon-symbol-96.png",
            "/zh", "/zh/", "/zh/index.html", "/zh-CN", "/zh-CN/", "/zh-CN/index.html",
            "/en", "/en/", "/en/index.html",
            "/discover", "/discover/", "/discover/index.html",
            "/en/discover", "/en/discover/", "/en/discover/index.html",
            "/help", "/help/", "/help/index.html",
            "/guide/*", "/guide/*/", "/guide/*/index.html",
            "/en/guide/*", "/en/guide/*/", "/en/guide/*/index.html"
    };

    private static final String[] SPA_PAGES = {
            "/", "/index.html", "/create", "/create/photo", "/works", "/works/*",
            "/account", "/account/orders", "/account/credits", "/profile", "/artist/*", "/artist/*/albums/*", "/discover/songs/**", "/en/discover/songs/**",
            "/recharge", "/analytics", "/agent", "/distribution", "/distribution/mine",
            "/distribution/orders/*", "/distribution/orders/*/apply", "/newyork", "/newyork/artists"
    };

    @Bean UserDetailsService unavailableIdentity() {
        return username -> { throw new UsernameNotFoundException("身份服务尚未接入"); };
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.observability.DiagnosticRequestFilter diagnosticRequests;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.web.GuestAudioPreviews guestPreviews;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.identity.api.IdentityApi listeningIdentity;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.springframework.jdbc.core.JdbcTemplate listeningDb;
    @Bean @org.springframework.core.annotation.Order(2) SecurityFilterChain apiSecurity(HttpSecurity http, ObjectProvider<CreatorSessionFilter> sessionFilter, ObjectProvider<GoogleOAuthFlow> googleFlow, ObjectProvider<InviteGateFilter> inviteGate,org.springframework.core.env.Environment env,ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis,ObjectProvider<com.qingfeng.music.server.web.RecommendationOssRedirect> recommendationOss) throws Exception {
        var google=googleFlow.getIfAvailable();if(google!=null)google.configure(http);
        var filter=sessionFilter.getIfAvailable();
        if (filter!=null) {
            if(diagnosticRequests!=null){
                http.addFilterAfter(filter,org.springframework.security.web.context.SecurityContextHolderFilter.class);
                http.addFilterAfter(diagnosticRequests,CreatorSessionFilter.class);
            }else http.addFilterBefore(filter, AnonymousAuthenticationFilter.class);
        }
        var invite=inviteGate.getIfAvailable();
        if (invite!=null) http.addFilterBefore(invite, org.springframework.security.web.csrf.CsrfFilter.class);
        var samples = recommendationOss.getIfAvailable();
        if (guestPreviews != null && listeningIdentity != null && listeningDb != null
                && env.getProperty("qingfeng.listening.guest-preview.enabled", Boolean.class, !env.matchesProfiles("test"))) {
            var listening = new com.qingfeng.music.server.web.GuestListeningFilter(listeningIdentity, listeningDb, guestPreviews);
            http.addFilterAfter(listening, org.springframework.security.web.access.intercept.AuthorizationFilter.class);
            if (samples != null) http.addFilterAfter(new com.qingfeng.music.server.web.RecommendationOssFilter(samples), com.qingfeng.music.server.web.GuestListeningFilter.class);
        } else if (samples != null) http.addFilterAfter(new com.qingfeng.music.server.web.RecommendationOssFilter(samples), org.springframework.security.web.access.intercept.AuthorizationFilter.class);
        if (filter!=null) http.addFilterAfter(new ApiRateLimitFilter(java.time.Clock.systemUTC(),env.getProperty("qingfeng.redis.enabled",Boolean.class,false)&&env.getProperty("qingfeng.redis.api-rate-limit-enabled",Boolean.class,true)?new RedisApiRateGate(redis.getObject()):null,env.getProperty("qingfeng.payment.webhook.rate-limit-per-minute",Integer.class,600),LoginTrafficPolicy.from(env)),diagnosticRequests==null?CreatorSessionFilter.class:com.qingfeng.music.server.observability.DiagnosticRequestFilter.class);
        var coverNotice = org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, com.qingfeng.music.server.ai.CoverCapacityCallbacks.PATH);
        return http.headers(headers -> headers.frameOptions(frame -> frame.disable())
            .addHeaderWriter((request, response) -> writeFrameProtection(request, response, env.getProperty("qingfeng.cdn.domain", "")))
            .addHeaderWriter((request, response) -> {
                if (request.getDispatcherType() == DispatcherType.REQUEST && "/index.html".equals(request.getServletPath())) {
                    response.setHeader("X-Robots-Tag", "noindex");
                }
            }))
            .csrf(csrf -> csrf.ignoringRequestMatchers("/api/public/payments/airwallex/webhook", "/api/public/paypal/webhook", "/api/public/events", "/api/wechat/jssdk-error", "/api/songs/*/play", "/api/public/hot-songs/*/play", "/api/public/discover/songs/*/*/play")
            .ignoringRequestMatchers(request->"POST".equals(request.getMethod())&&java.util.Set.of("/api/public/auth/sms/deliver","/api/public/stripe/webhook",WechatSelfCardController.CALLBACK).contains(request.getServletPath()))
            .ignoringRequestMatchers(coverNotice)
            .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse()).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/public/listening/status", "/api/public/listening/samples/**").permitAll()
                .requestMatchers(HttpMethod.HEAD, "/api/public/listening/samples/**").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/invite/status", "/api/public/summit/status", "/api/public/summit/artists").permitAll()
                .requestMatchers(HttpMethod.HEAD, "/api/public/summit/artists").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/invite/enter", "/api/public/summit/scan").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/public/download-links/*", "/api/public/download-links/*/file").permitAll()
                .requestMatchers(HttpMethod.HEAD, "/api/public/download-links/*", "/api/public/download-links/*/file").permitAll()
                .requestMatchers(HttpMethod.GET, SPA_PAGES).permitAll()
                .requestMatchers(HttpMethod.HEAD, SPA_PAGES).permitAll()
                .requestMatchers(HttpMethod.GET, SEO_PAGES).permitAll()
                .requestMatchers(HttpMethod.HEAD, SEO_PAGES).permitAll()
                .requestMatchers(WebSecurityConfiguration::isXPlayerRequest).permitAll()
                .requestMatchers(HttpMethod.GET, SHORT_SONG_PAGE).permitAll()
                .requestMatchers(HttpMethod.HEAD, SHORT_SONG_PAGE).permitAll()
                .requestMatchers(HttpMethod.GET,"/assets/**","/brand/**","/media/**","/gift/*","/song/*","/api/songs/*/public","/api/songs/*/community","/api/songs/*/audio","/api/songs/*/cover","/api/songs/*/thumbnail.png","/api/songs/*/whatsapp-cover.jpg","/api/wechat/jssdk-config","/legal/**").permitAll()
                .requestMatchers(HttpMethod.HEAD,"/gift/*","/song/*","/api/songs/*/public","/api/songs/*/community","/api/songs/*/audio","/api/songs/*/cover","/api/songs/*/thumbnail.png","/api/songs/*/whatsapp-cover.jpg","/brand/share-default-cover.png","/brand/logo-mark.svg").permitAll()
                .requestMatchers(HttpMethod.HEAD,"/brand/x-player.css","/brand/x-player.js","/brand/guest-listening.js","/brand/guest-listening.css","/brand/logo-symbol.svg").permitAll()
                .requestMatchers(request -> "HEAD".equals(request.getMethod()) && com.qingfeng.music.server.web.RecommendationOssRedirect.isSamplePath(request.getServletPath())).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/public/artists/*/summit-certificate").permitAll()
                .requestMatchers("/api/public/system/info", "/api/public/csrf", "/api/public/session", "/actuator/health").permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health/traffic", "/actuator/health/loginState").permitAll()
                .requestMatchers(HttpMethod.HEAD, "/actuator/health/traffic", "/actuator/health/loginState").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/events","/api/wechat/jssdk-error").permitAll()
                .requestMatchers(HttpMethod.GET, WechatSelfCardController.AVAILABILITY, WechatSelfCardController.CALLBACK).permitAll()
                .requestMatchers(HttpMethod.POST, WechatSelfCardController.CALLBACK).permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/hot-songs","/api/public/hot-songs/*/lyrics","/api/public/hot-songs/*/creation-reference").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/discover","/api/public/editorial","/api/public/editorial/banner-images/*").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.HEAD,"/api/public/editorial/banner-images/*").permitAll()
                .requestMatchers(HttpMethod.GET,"/api/public/editorial/uploads/*/audio","/api/public/editorial/uploads/*/cover").permitAll()
                .requestMatchers(HttpMethod.HEAD,"/api/public/editorial/uploads/*/audio","/api/public/editorial/uploads/*/cover").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.HEAD,"/api/public/discover").permitAll()
                .requestMatchers(HttpMethod.GET,"/api/public/discover/songs/*/*","/api/public/discover/songs/*/*/comments","/api/public/discover/songs/*/*/audio","/api/public/discover/songs/*/*/lyrics","/api/public/discover/songs/*/*/cover","/api/public/discover/songs/*/*/thumbnail.png").permitAll()
                .requestMatchers(HttpMethod.HEAD,"/api/public/discover/songs/*/*","/api/public/discover/songs/*/*/comments","/api/public/discover/songs/*/*/audio","/api/public/discover/songs/*/*/lyrics","/api/public/discover/songs/*/*/cover","/api/public/discover/songs/*/*/thumbnail.png").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/discover/songs/*/*/play").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/hot-songs/*/play","/api/songs/*/play").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/auth/google/status",GoogleOAuthFlow.CALLBACK).permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/auth/google/start","/api/public/session/logout").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/auth/logto/status").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/auth/logto/start").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/auth/native/status","/api/public/auth/native/google/link").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/auth/native/password/sign-in","/api/public/auth/native/code","/api/public/auth/native/register","/api/public/auth/native/password/reset","/api/public/auth/native/phone/sign-in","/api/public/auth/native/email/sign-in","/api/public/auth/native/google/link").permitAll()
                .requestMatchers(HttpMethod.POST,"/api/public/auth/native/migration").hasRole("CREATOR")
                .requestMatchers(coverNotice).permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/payments/airwallex/webhook").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/paypal/webhook").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/stripe/webhook").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/public/auth/sms/deliver").permitAll()
                .requestMatchers(CreatorSessionFilter::isGiftDownload).hasRole("CREATOR")
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/gifts/*","/api/public/gifts/*/audio","/api/public/gifts/*/cover").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.HEAD,"/api/public/gifts/*","/api/public/gifts/*/audio","/api/public/gifts/*/cover").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/public/artists/*","/api/public/artists/*/albums","/api/public/artists/*/albums/*","/api/public/artists/*/albums/*/cover/*","/api/public/artists/*/avatar/*","/api/public/artists/*/cover/*","/api/public/artists/*/songs/*/*/audio","/api/public/artists/*/songs/*/*/profile-audio","/api/public/artists/*/songs/*/*/profile-cover","/api/public/artists/*/songs/*/*/profile-lyrics","/api/public/artists/*/songs/*/*/cover","/api/public/artists/*/songs/*/*/lyrics").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.HEAD,"/api/public/artists/*","/api/public/artists/*/albums","/api/public/artists/*/albums/*","/api/public/artists/*/albums/*/cover/*","/api/public/artists/*/avatar/*","/api/public/artists/*/cover/*","/api/public/artists/*/songs/*/*/audio","/api/public/artists/*/songs/*/*/profile-audio","/api/public/artists/*/songs/*/*/profile-cover","/api/public/artists/*/songs/*/*/profile-lyrics","/api/public/artists/*/songs/*/*/cover","/api/public/artists/*/songs/*/*/lyrics").permitAll()
                .requestMatchers("/api/app/**").hasRole("CREATOR")
                .anyRequest().denyAll())
            .exceptionHandling(errors -> errors.authenticationEntryPoint((request,response,error)->{
                if(request.getRequestURI().startsWith("/api/app/")){response.sendError(401);return;}
                boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
                if(!read || !isPageNavigation(request.getRequestURI())){response.sendError(403);return;}
                // Preserve Vue's friendly missing-page UI and return an actual 404 to crawlers.
                response.setHeader("X-Robots-Tag", "noindex");
                response.setStatus(404);
                request.getRequestDispatcher("/index.html").forward(request,response);
            }))
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .build();
    }

    private static boolean isXPlayerRequest(HttpServletRequest request) {
        if (request.getDispatcherType() != DispatcherType.REQUEST) return false;
        String method = request.getMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method)) return false;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return X_PLAYER_PATH.matcher(path).matches();
    }

    static void writeFrameProtection(HttpServletRequest request, HttpServletResponse response) {
        writeFrameProtection(request, response, "");
    }

    static void writeFrameProtection(HttpServletRequest request, HttpServletResponse response, String cdnDomain) {
        String type = response.getContentType();
        if (isXPlayerRequest(request) && response.getStatus() == HttpServletResponse.SC_OK
                && type != null && (type.equals("text/html") || type.startsWith("text/html;"))) {
            String source = "";
            try {
                var uri = java.net.URI.create(cdnDomain);
                if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                        && uri.getQuery() == null && uri.getFragment() == null
                        && (uri.getPath().isEmpty() || "/".equals(uri.getPath())))
                    source = " https://" + uri.getRawAuthority();
            } catch (IllegalArgumentException ignored) { /* No untrusted policy text. */ }
            response.setHeader("Content-Security-Policy", X_PLAYER_POLICY.replace("media-src 'self'", "media-src 'self'" + source));
        } else {
            DENY_FRAMING.writeHeaders(request, response);
        }
    }

    /**
     * 页面导航判定：无扩展名，且不是 /api、/actuator、/media 这类接口前缀。
     * 接口与静态资源被拒时保持 403；页面导航被拒时改由 Vue 入口接管。
     */
    private static boolean isPageNavigation(String uri){
        if(uri==null||uri.isEmpty())return false;
        if(uri.startsWith("/api/")||uri.startsWith("/actuator/")||uri.startsWith("/media/"))return false;
        int slash=uri.lastIndexOf('/');
        String last=slash<0?uri:uri.substring(slash+1);
        return !last.contains(".");
    }
}
