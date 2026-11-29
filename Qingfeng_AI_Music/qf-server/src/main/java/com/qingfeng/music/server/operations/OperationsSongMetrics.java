package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.operations.SongMetricAdjustments.Adjustment;
import com.qingfeng.music.server.operations.SongMetricAdjustments.Counts;
import com.qingfeng.music.server.operations.SongMetricAdjustments.Source;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
class OperationsSongMetrics {
    private static final int PAGE_SIZE = 20;
    private static final String RELEASES = """
            SELECT r.id song_id,r.title title,r.creator_id owner_id,p.stage_name artist,r.published_at sort_at,
                   COALESCE(m.plays,0) real_plays,
                   (SELECT COUNT(*) FROM discover_song_like l
                    WHERE l.release_id=r.id%s AND l.release_version=r.version) real_likes
            FROM artist_song_release r JOIN artist_profile p ON p.creator_id=r.creator_id
            JOIN music_work w ON w.id=r.work_id
            LEFT JOIN hot_song_metric m ON m.track_id=CONCAT('discover:',r.id)
            WHERE p.published=TRUE AND r.show_on_profile=TRUE AND r.discover_published_at IS NOT NULL AND w.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM media_asset_annotation v WHERE v.asset_id=r.asset_id AND v.deleted_at IS NOT NULL)
            """;
    private static final String SHARES = """
            SELECT s.public_song_id song_id,s.title title,w.owner_id,COALESCE(a.stage_name,'匿名创作者') artist,s.created_at sort_at,
                   (SELECT COALESCE(SUM(h.playback_starts),0) FROM share_link h
                    WHERE h.public_song_id=s.public_song_id AND h.work_id=s.work_id AND h.asset_id=s.asset_id) real_plays,
                   (SELECT COUNT(*) FROM listening_reaction l WHERE l.share_id=s.id AND l.kind='like') real_likes
            FROM share_link s JOIN music_work w ON w.id=s.work_id
            LEFT JOIN artist_profile a ON a.creator_id=w.owner_id AND a.published=TRUE
            LEFT JOIN media_asset_annotation v ON v.asset_id=s.asset_id
            WHERE s.public_song_id IS NOT NULL AND s.active=TRUE AND s.expires_at>CURRENT_TIMESTAMP
              AND w.deleted_at IS NULL AND v.deleted_at IS NULL
              AND s.id=(SELECT h.id FROM share_link h JOIN music_work hw ON hw.id=h.work_id
                        LEFT JOIN media_asset_annotation hv ON hv.asset_id=h.asset_id
                        WHERE h.public_song_id=s.public_song_id AND h.active=TRUE AND h.expires_at>CURRENT_TIMESTAMP
                          AND hw.deleted_at IS NULL AND hv.deleted_at IS NULL
                        ORDER BY h.created_at DESC,h.id DESC LIMIT 1)
            """;
    private static final String UPLOADS = """
            SELECT id song_id,title,uploaded_by owner_id,artist,uploaded_at sort_at,0 real_plays,0 real_likes
            FROM ops_uploaded_track
            """;

    record Song(Source source, String id, String title, String ownerId, String artist, Counts real, Counts displayed,
                long revision, boolean adjusted) {}
    record Page(List<Song> songs, boolean hasMore) {}
    private record Raw(String id, String title, String ownerId, String artist, Counts counts) {}

    private final JdbcTemplate db;
    private final SongMetricAdjustments metrics;
    private final Optional<EditorialUploads> uploads;
    private final String releases;

    OperationsSongMetrics(JdbcTemplate db, SongMetricAdjustments metrics, Optional<EditorialUploads> uploads,
                          Environment environment) {
        this.db = db;
        this.metrics = metrics;
        this.uploads = uploads;
        // Match the collation of the indexed like ID on MySQL. The H2 test profile uses plain equality.
        this.releases = RELEASES.formatted(environment.acceptsProfiles(Profiles.of("mysql"))
                ? " COLLATE utf8mb4_0900_ai_ci" : "");
    }

    Page search(Source source, String query, String owner, int page) {
        var results = raw(source, query, owner, null, page);
        var settings = metrics.getAll(source, results.stream().map(Raw::id).toList());
        return new Page(results.stream().limit(PAGE_SIZE)
                .map(song -> view(source, song, settings.getOrDefault(song.id(), Adjustment.NONE))).toList(),
                results.size() > PAGE_SIZE);
    }

    Song change(Source source, String id, long revision, Long plays, Long likes, boolean reset, String actor, String reason) {
        var song = requireSong(source, id);
        return view(source, song, metrics.change(source, id, revision, song.counts(), plays, likes, reset, actor, reason));
    }

    List<SongMetricAdjustments.Change> history(Source source, String id, int page) {
        return metrics.history(source, id, page);
    }

    private Raw requireSong(Source source, String id) {
        return raw(source, "", "", id, 0).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private List<Raw> raw(Source source, String query, String owner, String id, int page) {
        var keyword = query.strip().toLowerCase(Locale.ROOT);
        var user = owner.strip().toLowerCase(Locale.ROOT);
        if (source == Source.SAMPLE) return samples(keyword, user, id, page);
        if (source == Source.UPLOAD && uploads.isEmpty())
            throw new Unavailable("当前环境尚未开启运营上传曲库");
        var base = switch (source) {
            case RELEASE -> releases;
            case SHARE -> SHARES;
            case UPLOAD -> UPLOADS;
            default -> throw new IllegalStateException("Unsupported metric source");
        };
        if (source == Source.SHARE && Boolean.FALSE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM information_schema.tables
                               WHERE table_schema=SCHEMA() AND LOWER(table_name)='listening_reaction')
                """, Boolean.class))) throw new Unavailable("当前环境尚未启用公开分享互动");
        String sql = "SELECT * FROM (" + base + ") songs "
                + (id != null ? "WHERE song_id=?" : """
                  WHERE (LOWER(title) LIKE ? ESCAPE '!' OR song_id=?)
                    AND (?='' OR LOWER(owner_id)=? OR LOWER(artist) LIKE ? ESCAPE '!')
                  ORDER BY sort_at DESC,song_id LIMIT ? OFFSET ?
                  """);
        Object[] args = id == null ? new Object[]{pattern(keyword), query.strip(), user, user, pattern(user), PAGE_SIZE + 1, page * PAGE_SIZE}
                : new Object[]{id};
        return db.query(sql, (row, index) -> new Raw(row.getString("song_id"), row.getString("title"),
                row.getString("owner_id"), row.getString("artist"), new Counts(row.getLong("real_plays"), row.getLong("real_likes"))), args);
    }

    private List<Raw> samples(String query, String owner, String id, int page) {
        var matches = OperationsCatalog.metricSamples().stream()
                .filter(track -> id != null ? track.ref().id().equals(id)
                        : (track.title().toLowerCase(Locale.ROOT).contains(query) || track.ref().id().equals(query))
                            && track.artist().toLowerCase(Locale.ROOT).contains(owner))
                .skip((long) page * PAGE_SIZE).limit(PAGE_SIZE + 1).toList();
        if (matches.isEmpty()) return List.of();
        var totals = metrics.sampleCounts(matches.stream().map(track -> track.ref().id()).toList());
        return matches.stream().map(track -> new Raw(track.ref().id(), track.title(), null, track.artist(),
                totals.getOrDefault(track.ref().id(), new Counts(0, 0)))).toList();
    }

    private static String pattern(String value) {
        return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static Song view(Source source, Raw song, Adjustment adjustment) {
        return new Song(source, song.id(), song.title(), song.ownerId(), song.artist(), song.counts(),
                adjustment.display(song.counts()), adjustment.revision(), adjustment.active());
    }

    static final class Unavailable extends RuntimeException {
        Unavailable(String message) { super(message); }
    }
}
