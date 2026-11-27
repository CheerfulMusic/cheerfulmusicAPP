package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.security.ApiRateLimitFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.HtmlUtils;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = {"qingfeng.operations.enabled", "qingfeng.operations.local-admin.enabled"}, havingValue = "true")
final class LocalOperationsLogin {
    static final String PATH = "/api/admin/auth/local";
    static final String USERNAME = "admin";
    static final String ISSUER = "urn:qingfeng:operations:local-idea";
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
    private final String passwordHash;

    LocalOperationsLogin(Environment environment) {
        if (!LOOPBACK.contains(environment.getProperty("server.address", "")))
            throw new IllegalStateException("Local operations login requires a loopback server address");
        passwordHash = environment.getRequiredProperty("qingfeng.operations.local-admin.password-hash");
        if (!passwordHash.matches("\\$2[aby]\\$(?:1[0-6])\\$[./A-Za-z0-9]{53}"))
            throw new IllegalStateException("Local operations login requires a BCrypt password hash");
    }

    DaoAuthenticationProvider provider() {
        var provider = new DaoAuthenticationProvider(name -> {
            if (!USERNAME.equals(name)) throw new UsernameNotFoundException("Unknown local operations employee");
            return new StaffUser(passwordHash);
        });
        provider.setPasswordEncoder(new BCryptPasswordEncoder());
        return provider;
    }

    static final class StaffUser extends User {
        StaffUser(String passwordHash) {
            super(USERNAME, passwordHash, Set.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_LOCAL_OPERATIONS")));
        }
    }

    OncePerRequestFilter guard() {
        var rate = new ApiRateLimitFilter(Clock.systemUTC());
        return new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                String host = request.getServerName();
                if (!LOOPBACK.contains(request.getRemoteAddr()) || !(LOOPBACK.contains(host) || "localhost".equalsIgnoreCase(host))
                        || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null
                        || request.getHeader("X-Forwarded-Host") != null) {
                    response.sendError(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                if ("POST".equals(request.getMethod()) && PATH.equals(request.getServletPath())
                        && !rate.allow("local-operations-login", 10)) {
                    response.sendError(429);
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }

    @GetMapping(PATH)
    ResponseEntity<String> form(CsrfToken csrf, @RequestParam(defaultValue = "false") boolean error) {
        String body = """
                <!doctype html><html lang="zh-CN"><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1"><title>本机运营后台登录</title>
                <main><h1>本机运营后台登录</h1>%s
                <form method="post" action="/api/admin/auth/local">
                  <input type="hidden" name="%s" value="%s">
                  <p><label>账号 <input name="username" autocomplete="username" required autofocus></label></p>
                  <p><label>密码 <input name="password" type="password" autocomplete="current-password" required></label></p>
                  <button type="submit">登录</button>
                </form></main></html>
                """.formatted(error ? "<p role=\"alert\">账号或密码错误。</p>" : "",
                HtmlUtils.htmlEscape(csrf.getParameterName()), HtmlUtils.htmlEscape(csrf.getToken()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("text/html;charset=UTF-8")).body(body);
    }
}
