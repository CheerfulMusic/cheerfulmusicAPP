package com.qingfeng.music.server.operations;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.operations.EditorialService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile({"mysql", "test"})
public class SongMetricAdjustments {
    public enum Source { RELEASE, SHARE, SAMPLE, UPLOAD }

    public record Counts(long plays, long likes) {}

    public record Adjustment(long revision, long playsOffset, long likesOffset) {
        static final Adjustment NONE = new Adjustment(0, 0, 0);
        public Counts display(Counts raw) {
            return new Counts(Math.max(0, raw.plays() + playsOffset), Math.max(0, raw.likes() + likesOffset));
        }
        public boolean active() { return playsOffset != 0 || likesOffset != 0; }
    }

    public record Change(long revision, String actor, Instant at, String reason, Counts real, Counts before, Counts after) {}

    static final class Conflict extends RuntimeException {}

    private final JdbcTemplate db;
    private final boolean enabled;
    private final String discoverReleaseJoin;

    public SongMetricAdjustments(JdbcTemplate db, boolean enabled) {
        this(db, enabled, false);
    }

    @Autowired
    public SongMetricAdjustments(JdbcTemplate db, @Value("${qingfeng.operations.song-metrics.enabled:false}") boolean enabled,
                                 Environment environment) {
        this(db, enabled, environment.acceptsProfiles(Profiles.of("mysql")));
    }

    private SongMetricAdjustments(JdbcTemplate db, boolean enabled, boolean mysql) {
        this.db = db;
        this.enabled = enabled;
        // Compare against the collation of the indexed V5 song ID, including with older release tables.
        this.discoverReleaseJoin = enabled
                ? " LEFT JOIN ops_song_metric_adjustment sm ON sm.song_source='RELEASE' AND sm.song_id=r.id"
                    + (mysql ? " COLLATE utf8mb4_0900_ai_ci" : "") + " "
                : "";
    }

    public boolean enabled() { return enabled; }

    public String discoverReleaseJoin() { return discoverReleaseJoin; }

    public Adjustment get(Source source, String id) {
        return getAll(source, List.of(id)).getOrDefault(id, Adjustment.NONE);
    }

    public Map<String, Adjustment> getAll(Source source, Collection<String> ids) {
        if (!enabled || ids.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new java.util.ArrayList<Object>(ids.size() + 1);
        args.add(source.name());
        args.addAll(ids);
        return db.query("SELECT song_id,revision,plays_offset,likes_offset FROM ops_song_metric_adjustment"
                        + " WHERE song_source=? AND song_id IN (" + placeholders + ")", rows -> {
            Map<String, Adjustment> values = new HashMap<>();
            while (rows.next()) values.put(rows.getString(1), new Adjustment(rows.getLong(2), rows.getLong(3), rows.getLong(4)));
            return values;
        }, args.toArray());
    }

    public List<String> adjustedSampleIds() {
        if (!enabled) return List.of();
        return db.queryForList("""
                SELECT song_id FROM ops_song_metric_adjustment
                WHERE song_source='SAMPLE' AND (plays_offset<>0 OR likes_offset<>0)
                """, String.class);
    }

    Map<String, Counts> sampleCounts(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        return db.query("SELECT track_id,plays,likes FROM hot_song_metric WHERE track_id IN (" + placeholders + ")",
                rows -> {
                    Map<String, Counts> result = new HashMap<>();
                    while (rows.next()) result.put(rows.getString(1), new Counts(rows.getLong(2), rows.getLong(3)));
                    return result;
                }, ids.toArray());
    }

    Map<String, EditorialService.Slot> withEditorialCounts(Map<String, EditorialService.Slot> published) {
        if (!enabled || published.isEmpty()) return published;
        var tracks = published.values().stream().flatMap(slot -> slot.tracks().stream()).toList();
        var sampleIds = tracks.stream().map(EditorialCatalog.Track::ref).filter(ref -> ref.source() == EditorialCatalog.Source.SAMPLE)
                .map(EditorialCatalog.TrackRef::id).distinct().toList();
        var uploadIds = tracks.stream().map(EditorialCatalog.Track::ref).filter(ref -> ref.source() == EditorialCatalog.Source.UPLOADED)
                .map(EditorialCatalog.TrackRef::id).distinct().toList();
        var samples = getAll(Source.SAMPLE, sampleIds);
        var uploads = getAll(Source.UPLOAD, uploadIds);
        var totals = sampleCounts(samples.entrySet().stream().filter(item -> item.getValue().active()).map(Map.Entry::getKey).toList());
        var zero = new Counts(0, 0);
        Map<String, EditorialService.Slot> result = new HashMap<>();
        published.forEach((key, slot) -> {
            var updated = slot.tracks().stream().map(track -> {
                var id = track.ref().id();
                var adjustment = switch (track.ref().source()) {
                    case SAMPLE -> samples.getOrDefault(id, Adjustment.NONE);
                    case UPLOADED -> uploads.getOrDefault(id, Adjustment.NONE);
                    default -> Adjustment.NONE;
                };
                if (!adjustment.active()) return track;
                var visible = adjustment.display(track.ref().source() == EditorialCatalog.Source.SAMPLE ? totals.getOrDefault(id, zero) : zero);
                return track.withCounts(new EditorialCatalog.Counts(visible.plays(), visible.likes()));
            }).toList();
            result.put(key, new EditorialService.Slot(slot.enabled(), slot.version(), updated, slot.evaluatedAt(), slot.nextChangeAt()));
        });
        return result;
    }

    @Transactional
    public Adjustment change(Source source, String id, long expectedRevision, Counts real,
                             Long displayedPlays, Long displayedLikes, boolean reset, String actor, String reason) {
        if (!enabled) throw new IllegalStateException("Song metric adjustments are disabled");
        var previous = get(source, id);
        if (previous.revision() != expectedRevision) throw new Conflict();
        long plays = reset ? 0 : displayedPlays == null ? previous.playsOffset() : displayedPlays - real.plays();
        long likes = reset ? 0 : displayedLikes == null ? previous.likesOffset() : displayedLikes - real.likes();
        if (plays == previous.playsOffset() && likes == previous.likesOffset()) return previous;

        long revision = expectedRevision + 1;
        if (expectedRevision == 0) {
            try {
                db.update("INSERT INTO ops_song_metric_adjustment (song_source,song_id,plays_offset,likes_offset,revision) VALUES (?,?,?,?,?)",
                        source.name(), id, plays, likes, revision);
            } catch (DuplicateKeyException duplicate) {
                throw new Conflict();
            }
        } else if (db.update("""
                UPDATE ops_song_metric_adjustment SET plays_offset=?, likes_offset=?, revision=?
                WHERE song_source=? AND song_id=? AND revision=?
                """, plays, likes, revision, source.name(), id, expectedRevision) != 1) {
            throw new Conflict();
        }
        db.update("""
                INSERT INTO ops_song_metric_change (song_source,song_id,revision,staff_id,reason,real_plays,real_likes,
                    previous_plays_offset,previous_likes_offset,plays_offset,likes_offset) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, source.name(), id, revision, actor, reason, real.plays(), real.likes(),
                previous.playsOffset(), previous.likesOffset(), plays, likes);
        return new Adjustment(revision, plays, likes);
    }

    List<Change> history(Source source, String id, int page) {
        return db.query("""
                SELECT c.revision,COALESCE(s.display_name,c.staff_id) actor,c.changed_at,c.reason,c.real_plays,c.real_likes,
                       c.previous_plays_offset,c.previous_likes_offset,c.plays_offset,c.likes_offset
                FROM ops_song_metric_change c LEFT JOIN ops_staff s ON s.id=c.staff_id
                WHERE c.song_source=? AND c.song_id=? ORDER BY c.revision DESC LIMIT 20 OFFSET ?
                """, (row, index) -> {
            var real = new Counts(row.getLong(5), row.getLong(6));
            long revision = row.getLong(1);
            return new Change(revision, row.getString(2), row.getTimestamp(3).toInstant(), row.getString(4), real,
                    new Adjustment(revision - 1, row.getLong(7), row.getLong(8)).display(real),
                    new Adjustment(revision, row.getLong(9), row.getLong(10)).display(real));
        }, source.name(), id, page * 20);
    }
}
