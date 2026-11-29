package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.security.ApiRateLimitFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

final class StaffPasswords {
    static final String PATH = "/api/admin/auth/password";
    static final String ISSUER = "urn:qingfeng:operations:password";
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);

    StaffPasswords(JdbcTemplate db) { this.db = db; }

    static String identity(String id) { return OpsStaff.identityKey(ISSUER, id); }

    static String username(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    static boolean validUsername(String name) { return name.matches("[a-z0-9][a-z0-9._@+\\-]{2,99}"); }

    String hashInitialPassword(String password) { return hash(password, 6); }

    String hash(String password) { return hash(password, 12); }

    private String hash(String password, int minimumLength) {
        if (password == null || password.length() < minimumLength || password.isBlank()
                || password.indexOf(0) >= 0 || byteLength(password) > 72)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "密码至少 " + minimumLength + " 个字符，UTF-8 长度最多 72 字节");
        return encoder.encode(password);
    }

    DaoAuthenticationProvider provider() {
        var provider = new DaoAuthenticationProvider(value -> {
            String name = username(value);
            if (!validUsername(name)) throw new UsernameNotFoundException("Unknown employee");
            return db.query("""
                    SELECT c.staff_id,c.password_hash,c.session_version
                    FROM ops_staff_password c JOIN ops_staff s ON s.id=c.staff_id
                    WHERE c.username=? AND s.active=TRUE
                    """, (r, n) -> new Principal(r.getString(1), name, r.getString(2), r.getLong(3)), name)
                    .stream().findFirst().orElseThrow(() -> new UsernameNotFoundException("Unknown employee"));
        });
        provider.setPasswordEncoder(encoder);
        return provider;
    }

    String sessionIdentity(Principal principal) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ops_staff_password c JOIN ops_staff s ON s.id=c.staff_id
                WHERE c.staff_id=? AND c.session_version=? AND s.active=TRUE)
                """, Boolean.class, principal.staffId, principal.version)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return identity(principal.staffId);
    }

    OncePerRequestFilter guard() {
        var rate = new ApiRateLimitFilter(Clock.systemUTC());
        return new OncePerRequestFilter() {
            @Override protected boolean shouldNotFilter(HttpServletRequest request) {
                return !"POST".equals(request.getMethod()) || !PATH.equals(request.getServletPath());
            }

            @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                if (!rate.allow("employee-login:" + request.getRemoteAddr(), 20)) {
                    response.setStatus(429);
                    response.setHeader("Retry-After", "60");
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().print("登录尝试过多，请稍后重试。");
                    return;
                }
                var password = request.getParameter("password");
                if (password != null && (password.indexOf(0) >= 0 || byteLength(password) > 72)) {
                    response.sendRedirect(PATH + "?error=true");
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }

    private static int byteLength(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    static final class Principal extends User {
        private final String staffId;
        private final long version;

        Principal(String staffId, String name, String hash, long version) {
            super(name, hash, List.of());
            this.staffId = staffId;
            this.version = version;
        }
    }
}
