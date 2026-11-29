package com.qingfeng.music.server.operations;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class OpsStaffTest {
    @Test void staffIdentityIsRegistrationAndIssuerScopedAndRevocable() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:ops_staff_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        var staff = new OpsStaff(jdbc);
        String issuer = "https://staff.example.test";
        jdbc.update("""
                INSERT INTO ops_staff(id,identity_key,display_name,can_edit,can_review_distribution)
                VALUES(?,?,?,?,?)
                """, "employee", OpsStaff.identityKey(issuer, "account"), "测试员工", true, true);
        assertThrows(ResponseStatusException.class, () -> staff.require(null));
        assertThrows(ResponseStatusException.class, () -> staff.require(token(issuer, "public")));
        assertThrows(ResponseStatusException.class, () -> staff.require(token("https://other.example.test", "operations")));
        var session = token(issuer, "operations");
        var profile = staff.require(session);
        assertTrue(profile.canEdit());
        assertTrue(profile.canReviewDistribution());
        assertFalse(profile.canPublish());
        assertFalse(profile.canViewPayments());
        jdbc.update("UPDATE ops_staff SET active=FALSE WHERE id='employee'");
        assertThrows(ResponseStatusException.class, () -> staff.require(session));
    }

    private static OAuth2AuthenticationToken token(String issuer, String registration) {
        var id = new OidcIdToken("test-id-token", Instant.EPOCH, Instant.EPOCH.plusSeconds(60),
                Map.of("iss", issuer, "sub", "account"));
        var authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
        return new OAuth2AuthenticationToken(new DefaultOidcUser(authorities, id), authorities, registration);
    }
}
