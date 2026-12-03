package com.qingfeng.music.server.summit;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile({"mysql", "test"})
@DependsOnDatabaseInitialization
public class SummitCertificates {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean enabled;
    private final boolean readable;

    @Autowired
    public SummitCertificates(JdbcTemplate db, PlatformTransactionManager manager, Environment env) {
        this(db, new TransactionTemplate(manager), Clock.systemUTC(),
            env.getProperty("qingfeng.summit.new-york.certificates.enabled", Boolean.class, false)
                || env.getProperty("qingfeng.summit.new-york.rewards.enabled", Boolean.class, false));
    }

    SummitCertificates(JdbcTemplate db, TransactionTemplate tx, Clock clock, boolean enabled) {
        this.db = db;
        this.tx = tx;
        this.clock = clock;
        this.enabled = enabled;
        if (enabled) db.queryForList("SELECT creator_id FROM summit_creator_certificate WHERE 1=0");
        readable = enabled || Boolean.TRUE.equals(db.queryForObject("""
            SELECT COUNT(*)>0 FROM information_schema.tables
            WHERE table_schema=SCHEMA() AND table_name='summit_creator_certificate'
            """, Boolean.class));
    }

    public record Certificate(String id, String number, String creatorName, String songTitle,
                              String workId, Instant issuedAt, boolean acknowledged) {}

    private record CompletedSong(String creator, String work, String title, String artist) {}

    /** No gift deadline or capacity: only a completed, durably archived summit-entry song qualifies. */
    public boolean issueForFirstSong(String task) {
        if (!enabled) return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            var eligible = db.query("""
                SELECT w.owner_id,w.id,COALESCE(NULLIF(TRIM(t.title),''),NULLIF(TRIM(w.title),''),'Untitled'),
                       NULLIF(TRIM(p.stage_name),'')
                FROM generation_task t JOIN music_work w ON w.id=t.work_id
                JOIN summit_work s ON s.work_id=w.id JOIN summit_participant v ON v.creator_id=w.owner_id
                JOIN media_asset a ON a.id=t.asset_id AND a.work_id=w.id
                LEFT JOIN artist_profile p ON p.creator_id=w.owner_id
                WHERE t.id=? AND t.status='SUCCEEDED' AND a.origin='GENERATED'
                """, (rs, n) -> new CompletedSong(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), task);
            if (eligible.isEmpty()) return false;
            var song = eligible.get(0);
            String id = UUID.randomUUID().toString();
            String name = song.artist() == null ? "NYC Creator " + id.substring(0, 8).toUpperCase(Locale.ROOT) : song.artist();
            // The account primary key elects the first completion, even on concurrent archive callbacks.
            db.update("""
                INSERT INTO summit_creator_certificate(id,creator_id,work_id,song_title,creator_name,issued_at)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE creator_id=creator_id
                """, id, song.creator(), song.work(), song.title(), name,
                Timestamp.from(clock.instant()));
            // Read the existing primary-key record after the insert. A no-op duplicate never offers a second gift.
            return id.equals(db.queryForObject("SELECT id FROM summit_creator_certificate WHERE creator_id=? FOR UPDATE",
                String.class, song.creator()));
        }));
    }

    public Certificate status(String creator, String work) {
        if (!readable) return null;
        if (work != null && db.queryForObject("""
            SELECT COUNT(*) FROM summit_work s JOIN music_work w ON w.id=s.work_id
            WHERE w.id=? AND w.owner_id=?
            """, Integer.class, work, creator) != 1) return null;
        return db.query("SELECT * FROM summit_creator_certificate WHERE creator_id=?", (rs, n) -> {
            String id = rs.getString("id");
            return new Certificate(id, "NYC-C-" + id.toUpperCase(Locale.ROOT), rs.getString("creator_name"),
                rs.getString("song_title"), rs.getString("work_id"), rs.getTimestamp("issued_at").toInstant(),
                rs.getTimestamp("seen_at") != null);
        }, creator).stream().findFirst().orElse(null);
    }

    public record PublicCertificate(String creatorName, Instant issuedAt) {}

    public PublicCertificate publicCertificate(String artist) {
        if (!readable) return null;
        return db.query("""
            SELECT p.stage_name,c.issued_at FROM summit_creator_certificate c
            JOIN artist_profile p ON p.creator_id=c.creator_id
            WHERE p.public_id=? AND p.published=TRUE
            """, (rs, n) -> new PublicCertificate(rs.getString(1), rs.getTimestamp(2).toInstant()),
            artist).stream().findFirst().orElse(null);
    }

    public boolean acknowledge(String creator) {
        return readable && db.update("UPDATE summit_creator_certificate SET seen_at=? WHERE creator_id=? AND seen_at IS NULL",
            Timestamp.from(clock.instant()), creator) == 1;
    }
}
