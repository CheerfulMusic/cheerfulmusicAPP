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
                   boolean canReviewDistribution, boolean rbacManaged, boolean canManageStaff,
                   boolean canManageChannels, boolean canReviewRefunds, boolean canViewContent,
                   boolean canReviewImages, boolean canAdjustSongMetrics, boolean canRedeemSummitRewards,
                   boolean canViewUserEntitlements, boolean canGrantUserCredits, boolean canGrantUserMembership,
                   boolean canViewEntitlementAudit,boolean canViewSongs,boolean canDownloadSongs,
                   boolean canProcessSongs,boolean canEditSongs) {
        Profile(String id,String name,boolean canEdit,boolean canPublish,boolean canViewPayments,
                boolean canReviewDistribution,boolean rbacManaged,boolean canManageStaff,
                boolean canManageChannels,boolean canReviewRefunds,boolean canViewContent,
                boolean canReviewImages,boolean canAdjustSongMetrics,boolean canRedeemSummitRewards,
                boolean canViewUserEntitlements,boolean canGrantUserCredits,boolean canGrantUserMembership,
                boolean canViewEntitlementAudit) {
            this(id,name,canEdit,canPublish,canViewPayments,canReviewDistribution,rbacManaged,canManageStaff,
                canManageChannels,canReviewRefunds,canViewContent,canReviewImages,canAdjustSongMetrics,
                canRedeemSummitRewards,canViewUserEntitlements,canGrantUserCredits,canGrantUserMembership,
                canViewEntitlementAudit,false,false,false,false);
        }
        Profile(String id,String name,boolean canEdit,boolean canPublish,boolean canViewPayments,boolean canReviewDistribution,
                boolean rbacManaged,boolean canManageStaff,boolean canManageChannels,boolean canReviewRefunds,
                boolean canViewContent,boolean canReviewImages,boolean canAdjustSongMetrics,boolean canRedeemSummitRewards) {
            this(id,name,canEdit,canPublish,canViewPayments,canReviewDistribution,rbacManaged,canManageStaff,canManageChannels,
                    canReviewRefunds,canViewContent,canReviewImages,canAdjustSongMetrics,canRedeemSummitRewards,false,false,false,false);
        }
        Profile(String id, String name, boolean canEdit, boolean canPublish, boolean canViewPayments, boolean canReviewDistribution) {
            this(id, name, canEdit, canPublish, canViewPayments, canReviewDistribution, false, false, false, false, true,
                    canEdit && canPublish, canEdit && canPublish, false);
        }
    }
    private final JdbcTemplate jdbc;
    private final OpsRbac rbac;
    private final StaffPasswords passwords;

    OpsStaff(JdbcTemplate jdbc) { this(jdbc, null, null); }

    OpsStaff(JdbcTemplate jdbc, OpsRbac rbac, StaffPasswords passwords) {
        this.jdbc = jdbc;
        this.rbac = rbac;
        this.passwords = passwords;
    }

    Profile require(Authentication authentication) {
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof StaffPasswords.Principal principal) {
            if (passwords == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            return lookup(passwords.sessionIdentity(principal));
        }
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
        var legacy = jdbc.query("""
                SELECT id, display_name, can_edit, can_publish, can_view_payments, can_review_distribution
                FROM ops_staff WHERE identity_key=? AND active=TRUE
                """, (row, n) -> new Profile(row.getString(1), row.getString(2), row.getBoolean(3),
                row.getBoolean(4), row.getBoolean(5), row.getBoolean(6)), identity)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        if (rbac == null) return legacy;
        rbac.bootstrap(legacy.id());
        var permissions = rbac.effective(legacy.id());
        if (permissions == null) return legacy;
        return new Profile(legacy.id(), legacy.name(),
                permissions.contains(OpsRbac.Permission.CONTENT_EDIT), permissions.contains(OpsRbac.Permission.CONTENT_PUBLISH),
                permissions.contains(OpsRbac.Permission.PAYMENTS_VIEW), permissions.contains(OpsRbac.Permission.DISTRIBUTION_REVIEW),
                true, permissions.contains(OpsRbac.Permission.STAFF_MANAGE), permissions.contains(OpsRbac.Permission.CHANNEL_MANAGE),
                permissions.contains(OpsRbac.Permission.REFUND_REVIEW),
                permissions.contains(OpsRbac.Permission.CONTENT_VIEW) || permissions.contains(OpsRbac.Permission.CONTENT_EDIT)
                        || permissions.contains(OpsRbac.Permission.CONTENT_PUBLISH),
                permissions.contains(OpsRbac.Permission.IMAGE_REVIEW), permissions.contains(OpsRbac.Permission.SONG_METRICS_ADJUST),
                permissions.contains(OpsRbac.Permission.SUMMIT_REWARDS_REDEEM),
                permissions.contains(OpsRbac.Permission.USER_ENTITLEMENTS_VIEW),
                permissions.contains(OpsRbac.Permission.USER_CREDITS_GRANT),
                permissions.contains(OpsRbac.Permission.USER_MEMBERSHIP_GRANT),
                permissions.contains(OpsRbac.Permission.USER_ENTITLEMENTS_AUDIT),
                permissions.contains(OpsRbac.Permission.SONGS_VIEW),permissions.contains(OpsRbac.Permission.SONGS_DOWNLOAD),
                permissions.contains(OpsRbac.Permission.SONGS_PROCESS),permissions.contains(OpsRbac.Permission.SONGS_EDIT));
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
