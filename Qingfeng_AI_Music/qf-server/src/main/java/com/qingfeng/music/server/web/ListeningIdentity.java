package com.qingfeng.music.server.web;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** A creator cookie alone is not a verified login. Shared by playback and the public status read. */
@Service
@Profile({"mysql", "test"})
public final class ListeningIdentity {
    private final IdentityApi identity;
    private final JdbcTemplate db;

    public ListeningIdentity(IdentityApi identity, JdbcTemplate db) { this.identity = identity; this.db = db; }

    public boolean signedIn(HttpServletRequest request) {
        String owner = identity.resolve(CreatorSessionFilter.token(request)).orElse(null);
        return owner != null && Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM creator_google_identity WHERE creator_id=?)
                OR EXISTS(SELECT 1 FROM creator_oidc_identity WHERE creator_id=?)
                OR EXISTS(SELECT 1 FROM creator_authing_identity WHERE creator_id=?)
            """, Boolean.class, owner, owner, owner));
    }
}
