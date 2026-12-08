package com.qingfeng.music.server.moderation;

import com.qingfeng.music.common.exception.DomainException;
import java.time.Instant;
import java.sql.Timestamp;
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
    public enum Kind { ARTIST_NAME, ARTIST_BIO, SONG_TITLE, SONG_DESCRIPTION, ALBUM_TITLE, ALBUM_DESCRIPTION, SONG_STORY }
    public enum Status { APPROVED, PENDING, REJECTED, PROCESSING, SUPERSEDED }
    public record OwnerReview(Kind kind, Status status, String note, String id, String message,
                              boolean canRetry, boolean canAppeal) {}
    public record PendingReview(String id, String owner, String target, long version, Kind kind,
                                String text, String labels, Instant createdAt) {}
    public record Submission(String owner, String target, long version, Kind kind, String before, String text,
                             String previousId, Status status, String requestId, String labels, String errorCode) {}
    private record Review(PendingReview candidate, Status status, String before, String note,
                          String reviewer, String error, int attempts, Instant appealed) {}

    private static final int MAX_ATTEMPTS = 3;
    private static final String COLUMNS = "id,creator_id,target_id,target_version,kind,body,provider_labels,created_at,status,previous_body,review_note,reviewed_by,error_code,attempts,appealed_at";
    private static final RowMapper<Review> ROW = (rs, i) -> new Review(
            new PendingReview(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                    Kind.valueOf(rs.getString(5)), rs.getString(6), rs.getString(7), rs.getTimestamp(8).toInstant()),
            Status.valueOf(rs.getString(9)), rs.getString(10), rs.getString(11), rs.getString(12), rs.getString(13),
            rs.getInt(14), rs.getTimestamp(15) == null ? null : rs.getTimestamp(15).toInstant());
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
                && (latest.status() == Status.PENDING || latest.status() == Status.REJECTED || latest.status() == Status.PROCESSING))
            return new Submission(owner, target, version, kind, before, proposed, latest.candidate().id(),
                    latest.status(), null, null, latest.error());

        // Multiple provider requests can exceed the web request deadline. Persist long candidates first.
        var decision = proposed.isEmpty() ? new AliyunTextModeration.Decision(Status.APPROVED, null, null)
                : proposed.length() > 600 ? new AliyunTextModeration.Decision(Status.PROCESSING, null, null)
                : check(kind, proposed);
        return new Submission(owner, target, version, kind, before, proposed,
                latest == null ? null : latest.candidate().id(), decision.status(), decision.requestId(), decision.labels(), decision.errorCode());
    }

    private AliyunTextModeration.Decision check(Kind kind, String text) {
        AliyunTextModeration.Decision result;
        try { result = gateway.check(kind, text); }
        catch (RuntimeException unavailable) { result = AliyunTextModeration.failed("UNAVAILABLE", true); }
        return result.status() == Status.PROCESSING && !result.retryable()
                ? new AliyunTextModeration.Decision(Status.PENDING, result.requestId(), result.labels(), result.errorCode(), false) : result;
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
                && (latest.status() == Status.PENDING || latest.status() == Status.REJECTED || latest.status() == Status.PROCESSING)) return current;
        if (latest != null && (latest.status() == Status.PENDING || latest.status() == Status.PROCESSING))
            db.update("UPDATE text_moderation SET status='SUPERSEDED' WHERE id=?", latest.candidate().id());
        db.update("""
                INSERT INTO text_moderation(id,creator_id,target_id,target_version,kind,status,body,previous_body,
                    provider_request_id,provider_labels,error_code,attempts,next_attempt_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), submission.owner(), submission.target(), submission.version(),
                submission.kind().name(), submission.status().name(), submission.text(), current,
                limited(submission.requestId(), 128), limited(submission.labels(), 500), submission.errorCode(),
                submission.text().isEmpty() || submission.status() == Status.PROCESSING && submission.errorCode() == null ? 0 : 1,
                submission.status() == Status.PROCESSING ? Timestamp.from(Instant.now().plusSeconds(15)) : null);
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
                submission.status() == Status.REJECTED ? "TEXT_REVIEW_REJECTED" : "TEXT_REVIEW_PENDING",
                submission.status() == Status.REJECTED ? "艺名未通过审核，请修改后重试。" : "艺名正在审核，请通过后再发布。");
    }

    public OwnerReview ownerStatus(String owner, String target, long version, Kind kind) {
        if (!enabled) return null;
        var row = latest(owner, target, version, kind);
        if (row == null || row.status() == Status.SUPERSEDED) return null;
        String note = row.note();
        if (row.status() == Status.REJECTED && (note == null || note.isBlank())) note = rejection(row.candidate().labels());
        String message = switch (row.status()) {
            case APPROVED -> "内容已通过审核。";
            case PROCESSING -> row.error() == null ? "内容已保存，正在自动审核。原内容继续显示。"
                    : "内容已保存，审核服务暂时异常，正在自动重试。原内容继续显示。";
            case PENDING -> row.error() != null ? "自动审核暂不可用，内容已保存并转人工复核。原内容继续显示。"
                    : row.appealed() != null ? "已申请人工复核，处理结果会在这里更新。原内容继续显示。"
                    : "新内容正在审核，原内容继续显示。";
            case REJECTED -> note == null || note.isBlank() ? "内容未通过审核，请修改后重试。" : note;
            default -> "这次内容已被更新的提交替换。";
        };
        return new OwnerReview(kind, row.status(), note, row.candidate().id(), message,
                row.status() == Status.PROCESSING && row.attempts() < MAX_ATTEMPTS,
                row.status() == Status.REJECTED && row.reviewer() == null && row.appealed() == null);
    }

    public List<OwnerReview> profileStatus(String owner) {
        return java.util.stream.Stream.of(Kind.ARTIST_NAME, Kind.ARTIST_BIO)
                .map(kind -> ownerStatus(owner, owner, 0, kind)).filter(Objects::nonNull).toList();
    }

    public List<PendingReview> pending() {
        if (!enabled) return List.of();
        return db.query("SELECT " + COLUMNS + " FROM text_moderation WHERE status IN ('PENDING','PROCESSING') ORDER BY queue_position LIMIT 40", ROW)
                .stream().map(Review::candidate).toList();
    }

    public void decide(String id, boolean approve, String reviewer, String note) {
        if (!enabled) throw missing();
        var pending = lookup(id);
        if (pending == null || !unsettled(pending.status())) throw missing();
        if (!approve && (note == null || note.isBlank())) throw new DomainException("TEXT_REVIEW_NOTE_REQUIRED", "拒绝时请填写给用户的原因。");
        var target = pending.candidate();
        boolean applied = Boolean.TRUE.equals(tx.execute(status -> {
            lockOwner(target.owner());
            var latest = latest(target.owner(), target.target(), target.version(), target.kind());
            if (latest == null || !latest.candidate().id().equals(id) || !unsettled(latest.status())) throw missing();
            if (!currentMatches(latest)) {
                db.update("UPDATE text_moderation SET status='SUPERSEDED' WHERE id=?", id);
                return false;
            }
            if (approve) apply(latest);
            db.update("""
                    UPDATE text_moderation SET status=?,reviewed_by=?,review_note=?,reviewed_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND status IN ('PENDING','PROCESSING')
                    """, approve ? Status.APPROVED.name() : Status.REJECTED.name(), reviewer, limited(note, 300), id);
            return true;
        }));
        if (!applied) throw missing();
    }

    private static boolean unsettled(Status status) { return status == Status.PENDING || status == Status.PROCESSING; }

    private boolean currentMatches(Review review) {
        var target = review.candidate();
        if (target.kind() == Kind.SONG_TITLE) {
            return db.query("""
                    SELECT a.finalized_title FROM media_asset a JOIN music_work w ON w.id=a.work_id
                    LEFT JOIN media_asset_annotation v ON v.asset_id=a.id
                    WHERE a.id=? AND w.owner_id=? AND w.deleted_at IS NULL AND v.deleted_at IS NULL FOR UPDATE
                    """, (row,n)->row.getString(1), target.target(), target.owner()).stream().anyMatch(review.before()::equals);
        }
        if (target.kind() == Kind.SONG_STORY) {
            boolean active = !db.queryForList("""
                    SELECT s.id FROM share_link s JOIN music_work w ON w.id=s.work_id
                    LEFT JOIN media_asset_annotation v ON v.asset_id=s.asset_id
                    WHERE s.id=? AND w.owner_id=? AND s.active=TRUE AND s.expires_at>CURRENT_TIMESTAMP
                      AND w.deleted_at IS NULL AND v.deleted_at IS NULL FOR UPDATE
                    """,target.target(),target.owner()).isEmpty();
            return active && review.before().equals(storyText(target.target()));
        }
        if (target.kind() == Kind.ALBUM_TITLE || target.kind() == Kind.ALBUM_DESCRIPTION) {
            String column = target.kind() == Kind.ALBUM_TITLE ? "title" : "description";
            return db.query("SELECT " + column + " FROM listening_album WHERE id=? AND creator_id=? FOR UPDATE",
                    (row,n)->row.getString(1), target.target(), target.owner()).stream().anyMatch(review.before()::equals);
        }
        if (target.kind() != Kind.SONG_DESCRIPTION) return review.before().equals(profileText(target.owner(), target.kind()));
        return !db.queryForList("SELECT id FROM artist_song_release WHERE id=? AND creator_id=? AND version=? AND discover_published_at IS NOT NULL FOR UPDATE",
                target.target(), target.owner(), target.version()).isEmpty() && review.before().equals(songText(target.target(), target.version()));
    }

    private void apply(Review review) {
        var target = review.candidate();
        if (target.kind() == Kind.SONG_TITLE) publishSongTitle(target.owner(), target.target(), target.text());
        else if (target.kind() == Kind.ALBUM_TITLE || target.kind() == Kind.ALBUM_DESCRIPTION) {
            String column = target.kind() == Kind.ALBUM_TITLE ? "title" : "description";
            db.update("UPDATE listening_album SET " + column + "=?,version=version+1,updated_at=CURRENT_TIMESTAMP WHERE id=? AND creator_id=?",
                    target.text(), target.target(), target.owner());
        } else if (target.kind() == Kind.SONG_STORY) publishStory(target.target(),target.text());
        else if (target.kind() == Kind.SONG_DESCRIPTION) publishDescription(target.target(), target.version(), target.text());
        else applyProfile(target.owner(), target.kind(), target.text());
    }

    public List<OwnerReview> status(String owner, String target, long version) {
        return java.util.Arrays.stream(Kind.values()).map(kind -> ownerStatus(owner, target == null ? owner : target, version, kind))
                .filter(Objects::nonNull).toList();
    }

    private Review ownedLatest(String owner, String id) {
        if (!enabled) throw missing();
        var row = lookup(id);
        if (row == null || !row.candidate().owner().equals(owner) || row.status() == Status.SUPERSEDED) throw missing();
        var target = row.candidate();
        if (!latest(owner, target.target(), target.version(), target.kind()).candidate().id().equals(id)) throw missing();
        return row;
    }

    public OwnerReview retry(String owner, String id) {
        return tx.execute(transaction -> {
            lockOwner(owner);
            var row = ownedLatest(owner, id);
            if (row.status() == Status.PROCESSING && row.attempts() < MAX_ATTEMPTS)
                db.update("UPDATE text_moderation SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=? AND status='PROCESSING' AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)", id);
            var target = row.candidate();
            return ownerStatus(owner, target.target(), target.version(), target.kind());
        });
    }

    public OwnerReview appeal(String owner, String id) {
        return tx.execute(transaction -> {
            lockOwner(owner);
            var row = ownedLatest(owner, id);
            var target = row.candidate();
            if (row.status() != Status.PENDING) {
                if (row.status() != Status.REJECTED || row.reviewer() != null || row.appealed() != null)
                    throw new DomainException("TEXT_REVIEW_APPEAL_UNAVAILABLE", "这次内容无法再次复核，请修改后重新提交。");
                db.update("UPDATE text_moderation SET status='PENDING',appealed_at=CURRENT_TIMESTAMP,next_attempt_at=NULL WHERE id=? AND status='REJECTED'", id);
            }
            return ownerStatus(owner, target.target(), target.version(), target.kind());
        });
    }

    public void processOnce() {
        if (!enabled) return;
        db.update("UPDATE text_moderation SET status='PENDING',error_code='WORKER_INTERRUPTED',lease_token=NULL,lease_until=NULL,next_attempt_at=NULL WHERE status='PROCESSING' AND attempts>=? AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)", MAX_ATTEMPTS);
        var ids = db.queryForList("SELECT id FROM text_moderation WHERE status='PROCESSING' AND attempts<? AND next_attempt_at<=CURRENT_TIMESTAMP AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP) ORDER BY queue_position LIMIT 1", String.class, MAX_ATTEMPTS);
        if (ids.isEmpty()) return;
        String id = ids.get(0), token = UUID.randomUUID().toString();
        if (db.update("UPDATE text_moderation SET lease_token=?,lease_until=?,attempts=attempts+1 WHERE id=? AND status='PROCESSING' AND attempts<? AND next_attempt_at<=CURRENT_TIMESTAMP AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)",
                token, Timestamp.from(Instant.now().plusSeconds(120)), id, MAX_ATTEMPTS) != 1) return;
        var candidate = lookup(id);
        var result = check(candidate.candidate().kind(), candidate.candidate().text());
        tx.executeWithoutResult(transaction -> {
            var target = candidate.candidate();
            lockOwner(target.owner());
            var latest = latest(target.owner(), target.target(), target.version(), target.kind());
            if (latest == null || !latest.candidate().id().equals(id) || latest.status() != Status.PROCESSING) return;
            boolean matches = currentMatches(latest);
            boolean retry = result.status() == Status.PROCESSING && latest.attempts() < MAX_ATTEMPTS;
            Status next = !matches ? Status.SUPERSEDED : result.status() == Status.PROCESSING && !retry ? Status.PENDING : result.status();
            if (db.update("""
                    UPDATE text_moderation SET status=?,provider_request_id=?,provider_labels=?,error_code=?,
                        next_attempt_at=?,lease_token=NULL,lease_until=NULL,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PROCESSING' AND lease_token=? AND lease_until>CURRENT_TIMESTAMP
                    """, next.name(), limited(result.requestId(),128), limited(result.labels(),500), result.errorCode(),
                    retry && matches ? Timestamp.from(Instant.now().plusSeconds(30)) : null, id, token) != 1) return;
            if (next == Status.APPROVED) apply(latest);
        });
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

    /** Metadata-only change: keep public URLs, comments, likes and distribution snapshots on their original versions. */
    public void publishSongTitle(String owner, String asset, String text) {
        int changed = db.update("""
                UPDATE media_asset SET finalized_title=? WHERE id=? AND origin='GENERATED' AND finalized_title IS NOT NULL
                  AND EXISTS (SELECT 1 FROM music_work w WHERE w.id=media_asset.work_id AND w.owner_id=? AND w.deleted_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM media_asset_annotation v WHERE v.asset_id=media_asset.id AND v.deleted_at IS NOT NULL)
                """, text, asset, owner);
        if (changed != 1) throw missing();
        db.update("UPDATE artist_song_release SET title=? WHERE creator_id=? AND asset_id=?", text, owner, asset);
    }

    public String storyText(String share) {
        return db.query("SELECT body FROM listening_story WHERE share_id=?",(row,n)->row.getString(1),share).stream().findFirst().orElse("");
    }

    public void publishStory(String share, String text) {
        if (text.isEmpty()) db.update("DELETE FROM listening_story WHERE share_id=?",share);
        else db.update("INSERT INTO listening_story(share_id,body) VALUES(?,?) ON DUPLICATE KEY UPDATE body=?",share,text,text);
    }

    public void publishDescription(String song, long version, String text) {
        if (text.isEmpty()) db.update("DELETE FROM discover_song_description WHERE release_id=? AND release_version=?", song, version);
        else db.update("""
                INSERT INTO discover_song_description(release_id,release_version,body) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE body=?
                """, song, version, text, text);
    }

    private static String rejection(String labels) {
        String risk = Objects.toString(labels, "").toLowerCase(java.util.Locale.ROOT);
        if (risk.contains("politic")) return "内容疑似涉及政治敏感信息，请修改或申请人工复核。";
        if (risk.contains("porn") || risk.contains("sexual")) return "内容涉及色情或低俗信息，请修改后重试。";
        if (risk.contains("violence")) return "内容涉及暴力信息，请修改后重试。";
        if (risk.contains("gambl") || risk.contains("contraband")) return "内容疑似涉及赌博或违禁信息，请修改后重试。";
        if (risk.matches(".*(?:\\bad\\b|ad_compliance|spam).*")) return "内容可能涉及违规广告或引流，请修改后重试。";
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
