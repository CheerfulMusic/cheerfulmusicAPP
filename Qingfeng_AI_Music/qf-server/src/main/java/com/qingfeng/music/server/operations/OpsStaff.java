package com.qingfeng.music.server.operations;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.server.ResponseStatusException;

final class OpsStaff {
    record Profile(String id, String name, boolean canEdit, boolean canPublish, boolean canViewPayments,
                   boolean canReviewDistribution) {}
    private final JdbcTemplate jdbc;

    OpsStaff(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    Profile require(Authentication authentication) {
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof LocalOperationsLogin.StaffUser)
            return lookup(identityKey(LocalOperationsLogin.ISSUER, LocalOperationsLogin.USERNAME));
        if (!(authentication instanceof OAuth2AuthenticationToken token)
                || !"operations".equals(token.getAuthorizedClientRegistrationId())
                || !(token.getPrincipal() instanceof OidcUser user)
                || user.getIssuer() == null || user.getSubject() == null || user.getSubject().isBlank())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return lookup(identityKey(user.getIssuer().toString(), user.getSubject()));
    }

    private Profile lookup(String identity) {
        return jdbc.query("""
                SELECT id, display_name, can_edit, can_publish, can_view_payments, can_review_distribution
                FROM ops_staff WHERE identity_key=? AND active=TRUE
                """, (row, n) -> new Profile(row.getString(1), row.getString(2), row.getBoolean(3),
                row.getBoolean(4), row.getBoolean(5), row.getBoolean(6)), identity)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    static String identityKey(String issuer, String subject) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((issuer + "\n" + subject).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
