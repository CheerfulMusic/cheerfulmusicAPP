package com.qingfeng.music.server.moderation;

import com.qingfeng.music.common.exception.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile({"mysql", "test"})
public class TextReviewWorkflow {
    public enum Kind { ARTIST_NAME, ARTIST_BIO, SONG_DESCRIPTION }
    public enum Status { APPROVED, PENDING, REJECTED, SUPERSEDED }
    public record OwnerReview(Kind kind, Status status, String note) {}
    public record PendingReview(String id, String owner, String target, long version, Kind kind,
                                String text, String labels, Instant createdAt) {}
    public record Submission(String owner, String target, long version, Kind kind, String before, String text,
                             String previousId, Status status, String requestId, String labels) {}
    private record Review(PendingReview candidate, Status status, String before, String note) {}

    private static final String COLUMNS = "id,creator_id,target_id,target_version,kind,body,provider_labels,created_at,status,previous_body,review_note";
    private static final RowMapper<Review> ROW = (rs, i) -> new Review(
            new PendingReview(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                    Kind.valueOf(rs.getString(5)), rs.getString(6), rs.getString(7), rs.getTimestamp(8).toInstant()),
            Status.valueOf(rs.getString(9)), rs.getString(10), rs.getString(11));
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AliyunTextModeration gateway;
    private final boolean enabled;

    TextReviewWorkflow(JdbcTemplate db, TransactionTemplate tx, AliyunTextModeration gateway, Environment env) {
        this.db = db;
        this.tx = tx;
        this.gateway = gateway;
        enabled = env.getProperty("qingfeng.text-review.enabled", Boolean.class, false);
    }

    public boolean enabled() { return enabled; }

    public Submission prepare(String owner, String target, long version, Kind kind, String before, String proposed) {
        if (!enabled || proposed.equals(before)) return null;
        var latest = latest(owner, target, version, kind);
        if (latest != null && latest.before().equals(before) && latest.candidate().text().equals(proposed)
                && (latest.status() == Status.PENDING || latest.status() == Status.REJECTED))
            return new Submission(owner, target, version, kind, before, proposed, latest.candidate().id(),
                    latest.status(), null, null);

        var decision = proposed.isEmpty() ? new AliyunTextModeration.Decision(Status.APPROVED, null, null)
                : gateway.check(kind, proposed);
        return new Submission(owner, target, version, kind, before, proposed,
                latest == null ? null : latest.candidate().id(), decision.status(), decision.requestId(), decision.labels());
    }

    public void lockOwner(String owner) {
        db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, owner);
    }

    /** Caller holds the creator lock and saves the returned published value in the same transaction. */
    public String accept(Submission submission, String current) {
        if (submission == null) return current;
        var latest = latest(submission.owner(), submission.target(), submission.version(), submission.kind());
        if (!current.equals(submission.before())
                || !Objects.equals(submission.previousId(), latest == null ? null : latest.candidate().id()))
            throw new DomainException("TEXT_REVIEW_CONFLICT", "内容已变化，请刷新后重新提交。");
        if (latest != null && latest.before().equals(current) && latest.candidate().text().equals(submission.text())
                && (latest.status() == Status.PENDING || latest.status() == Status.REJECTED)) return current;
        if (latest != null && latest.status() == Status.PENDING)
            db.update("UPDATE text_moderation SET status='SUPERSEDED' WHERE id=?", latest.candidate().id());
        db.update("""
                INSERT INTO text_moderation(id,creator_id,target_id,target_version,kind,status,body,previous_body,
                    provider_request_id,provider_labels)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), submission.owner(), submission.target(), submission.version(),
                submission.kind().name(), submission.status().name(), submission.text(), current,
                limited(submission.requestId(), 128), limited(submission.labels(), 500));
        return submission.status() == Status.APPROVED ? submission.text() : current;
    }

    public void reviewInitialName(String owner, String name) {
        if (!enabled || name == null || name.isBlank() || !profileText(owner, Kind.ARTIST_NAME).isEmpty()) return;
        String candidate = name.strip();
        var submission = prepare(owner, owner, 0, Kind.ARTIST_NAME, "", candidate);
        String saved = tx.execute(status -> {
            lockOwner(owner);
            String current = profileText(owner, Kind.ARTIST_NAME);
            if (!current.isEmpty()) return current;
            String approved = accept(submission, current);
            if (!approved.isEmpty()) applyProfile(owner, Kind.ARTIST_NAME, approved);
            return approved;
        });
        if (saved.isEmpty()) throw new DomainException(
                submission.status() == Status.PENDING ? "TEXT_REVIEW_PENDING" : "TEXT_REVIEW_REJECTED",
                submission.status() == Status.PENDING ? "艺名正在审核，请通过后再发布。" : "艺名未通过审核，请修改后重试。");
    }

    public OwnerReview ownerStatus(String owner, String target, long version, Kind kind) {
        if (!enabled) return null;
        var row = latest(owner, target, version, kind);
        if (row == null || row.status() == Status.SUPERSEDED) return null;
        String note = row.note();
        if (row.status() == Status.REJECTED && (note == null || note.isBlank())) note = rejection(row.candidate().labels());
        return new OwnerReview(kind, row.status(), note);
    }

    public List<OwnerReview> profileStatus(String owner) {
        return java.util.stream.Stream.of(Kind.ARTIST_NAME, Kind.ARTIST_BIO)
                .map(kind -> ownerStatus(owner, owner, 0, kind)).filter(Objects::nonNull).toList();
    }

    public List<PendingReview> pending() {
        if (!enabled) return List.of();
        return db.query("SELECT " + COLUMNS + " FROM text_moderation WHERE status='PENDING' ORDER BY queue_position LIMIT 40", ROW)
                .stream().map(Review::candidate).toList();
    }

    public void decide(String id, boolean approve, String reviewer, String note) {
        if (!enabled) throw missing();
        var pending = lookup(id);
        if (pending == null || pending.status() != Status.PENDING) throw missing();
        var target = pending.candidate();
        boolean applied = Boolean.TRUE.equals(tx.execute(status -> {
            lockOwner(target.owner());
            var latest = latest(target.owner(), target.target(), target.version(), target.kind());
            if (latest == null || !latest.candidate().id().equals(id) || latest.status() != Status.PENDING) throw missing();
            if (target.kind() == Kind.SONG_DESCRIPTION) {
                boolean active = !db.queryForList("""
                        SELECT id FROM artist_song_release WHERE id=? AND creator_id=? AND version=?
                            AND discover_published_at IS NOT NULL FOR UPDATE
                        """, target.target(), target.owner(), target.version()).isEmpty();
                if (!active || !latest.before().equals(songText(target.target(), target.version()))) {
                    db.update("UPDATE text_moderation SET status='SUPERSEDED' WHERE id=?", id);
                    return false;
                }
                if (approve) publishDescription(target.target(), target.version(), target.text());
            } else {
                if (!latest.before().equals(profileText(target.owner(), target.kind()))) {
                    db.update("UPDATE text_moderation SET status='SUPERSEDED' WHERE id=?", id);
                    return false;
                }
                if (approve) applyProfile(target.owner(), target.kind(), target.text());
            }
            db.update("""
                    UPDATE text_moderation SET status=?,reviewed_by=?,review_note=?,reviewed_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND status='PENDING'
                    """, approve ? Status.APPROVED.name() : Status.REJECTED.name(), reviewer, limited(note, 300), id);
            return true;
        }));
        if (!applied) throw missing();
    }

    private Review lookup(String id) {
        return db.query("SELECT " + COLUMNS + " FROM text_moderation WHERE id=?", ROW, id)
                .stream().findFirst().orElse(null);
    }

    private Review latest(String owner, String target, long version, Kind kind) {
        return db.query("SELECT " + COLUMNS + """
                 FROM text_moderation WHERE creator_id=? AND target_id=? AND target_version=? AND kind=?
                 ORDER BY queue_position DESC LIMIT 1
                """, ROW, owner, target, version, kind.name()).stream().findFirst().orElse(null);
    }

    private String profileText(String owner, Kind kind) {
        String column = kind == Kind.ARTIST_NAME ? "stage_name" : "tagline";
        return db.query("SELECT " + column + " FROM artist_profile WHERE creator_id=?",
                (rs, n) -> rs.getString(1), owner).stream().findFirst().orElse("");
    }

    private void applyProfile(String owner, Kind kind, String text) {
        String column = kind == Kind.ARTIST_NAME ? "stage_name" : "tagline";
        if (db.update("UPDATE artist_profile SET " + column + "=? WHERE creator_id=?", text, owner) == 0
                && db.queryForList("SELECT creator_id FROM artist_profile WHERE creator_id=?", owner).isEmpty())
            db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES(?,?,?,?,FALSE)",
                    owner, UUID.randomUUID().toString(), kind == Kind.ARTIST_NAME ? text : "",
                    kind == Kind.ARTIST_BIO ? text : "");
    }

    public String songText(String song, long version) {
        return db.query("SELECT body FROM discover_song_description WHERE release_id=? AND release_version=?",
                (rs, n) -> rs.getString(1), song, version).stream().findFirst().orElse("");
    }

    public void publishDescription(String song, long version, String text) {
        if (text.isEmpty()) db.update("DELETE FROM discover_song_description WHERE release_id=? AND release_version=?", song, version);
        else db.update("""
                INSERT INTO discover_song_description(release_id,release_version,body) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE body=?
                """, song, version, text, text);
    }

    private static String rejection(String labels) {
        String risk = Objects.toString(labels, "");
        if (risk.contains("porn") || risk.contains("sexual")) return "内容涉及色情或低俗信息，请修改后重试。";
        if (risk.contains("violence")) return "内容涉及暴力信息，请修改后重试。";
        if (risk.contains("ad") || risk.contains("spam")) return "内容可能涉及违规广告或引流，请修改后重试。";
        if (risk.contains("profanity") || risk.contains("cyberbullying")) return "内容涉及辱骂或攻击，请修改后重试。";
        return "内容未通过审核，请修改后重试。";
    }

    private static String limited(String value, int max) {
        return value == null ? null : value.substring(0, Math.min(value.length(), max));
    }

    private static DomainException missing() {
        return new DomainException("TEXT_REVIEW_CONFLICT", "内容已处理或被更新的提交替换。");
    }
}
