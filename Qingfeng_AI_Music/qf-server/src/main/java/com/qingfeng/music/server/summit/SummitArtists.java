package com.qingfeng.music.server.summit;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** The directory contains public summit releases, never merely checked-in accounts. */
@Service
@Profile({"mysql", "test"})
public class SummitArtists {
    public record Artist(String artistId, String stageName, String avatarKey, long songs) {}
    public record Page(List<Artist> artists, long total, int page, int pageSize) {}

    private static final String VISIBLE_RELEASES = """
            FROM artist_song_release r
            JOIN artist_profile p ON p.creator_id=r.creator_id AND p.published=TRUE
            JOIN music_work w ON w.id=r.work_id AND w.owner_id=r.creator_id AND w.deleted_at IS NULL
            JOIN media_asset a ON a.id=r.asset_id AND a.work_id=w.id
            JOIN summit_work s ON s.work_id=w.id AND s.published_asset_id=r.asset_id
            JOIN summit_participant g ON g.creator_id=w.owner_id
            WHERE r.show_on_profile=TRUE AND r.discover_published_at IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM media_asset_annotation v
                              WHERE v.asset_id=r.asset_id AND v.deleted_at IS NOT NULL)
            """;
    // Keep an artist's original release chronology when older songs leave Discover.
    // Adding another release must not promote the artist to the top of the directory.
    private static final String FIRST_RELEASE = """
            (SELECT MIN(prior.published_at) FROM artist_song_release prior
             JOIN summit_work prior_summit ON prior_summit.work_id=prior.work_id
             WHERE prior.creator_id=p.creator_id)
            """;
    private final JdbcTemplate db;
    private final SummitStorage storage;

    public SummitArtists(JdbcTemplate db) {
        this.db = db;
        this.storage = new SummitStorage(db);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(boolean preview, int requestedPage) {
        int size = preview ? 8 : 24;
        if (!storage.ready()) return new Page(List.of(), 0, 1, size);
        long total = db.queryForObject("SELECT COUNT(DISTINCT p.creator_id) " + VISIBLE_RELEASES, Long.class);
        int lastPage = (int) Math.max(1, (total + size - 1) / size);
        int page = preview ? 1 : Math.max(1, Math.min(requestedPage, lastPage));
        var artists = db.query("""
                SELECT p.public_id,p.stage_name,p.avatar_key,COUNT(DISTINCT r.id) AS songs,
                """ + FIRST_RELEASE + " AS first_published_at " + VISIBLE_RELEASES + """
                GROUP BY p.creator_id,p.public_id,p.stage_name,p.avatar_key
                ORDER BY first_published_at DESC,p.public_id ASC LIMIT ? OFFSET ?
                """, (rs, row) -> new Artist(rs.getString("public_id"), rs.getString("stage_name"),
                rs.getString("avatar_key"), rs.getLong("songs")), size, (long) (page - 1) * size);
        return new Page(artists, total, page, size);
    }
}
