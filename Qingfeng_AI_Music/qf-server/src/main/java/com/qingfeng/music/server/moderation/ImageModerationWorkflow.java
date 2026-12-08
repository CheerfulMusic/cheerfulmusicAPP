package com.qingfeng.music.server.moderation;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.infrastructure.storage.CoverImageStore;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.ArtistProfileService.MyProfile;
import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Kind;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Result;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
@Profile({"mysql", "test"})
public class ImageModerationWorkflow {
    private static final String JPEG = "image/jpeg";
    private static final String PNG = "image/png";
    private static final String SUMMARY = "id,creator_id,target_id,kind,status,created_at,provider_labels";
    private static final int MAX_ATTEMPTS = 3;
    private static final String OWNER_SUMMARY = "id,kind,status,provider_labels,error_code,reviewed_by,review_note,reviewed_at,retained_until,appealed_at,attempts,next_attempt_at,source_cover_id,generated_candidate,(image_bytes IS NOT NULL) AS has_image";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ArtistProfileService profiles;
    private final CoverApi covers;
    private final ObjectProvider<DistributionService> distributions;
    private final ImageModerationGateway gateway;
    private final FinalizedSongPublication publications;
    private final boolean enabled;
    private final boolean generatedEnabled;
    private final TextReviewWorkflow texts;
    private final TransactionTemplate coverReviewTx;
    // Queue IDs only. Images remain durable and private in the database, including after a restart.
    private final ThreadPoolExecutor coverChecks = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                var thread = new Thread(task, "distribution-cover-review");
                thread.setDaemon(true);
                return thread;
            });
    private static final String MANUAL_REVIEW = "自动审核暂不可用，已转人工复核";

    public ImageModerationWorkflow(JdbcTemplate db, TransactionTemplate tx, ArtistProfileService profiles,
            CoverApi covers, ObjectProvider<DistributionService> distributions, ImageModerationGateway gateway,
            FinalizedSongPublication publications, TextReviewWorkflow texts, Environment env) {
        this.db = db;
        this.tx = tx;
        this.profiles = profiles;
        this.covers = covers;
        this.distributions = distributions;
        this.gateway = gateway;
        this.publications = publications;
        this.texts = texts;
        coverReviewTx = new TransactionTemplate(tx.getTransactionManager());
        coverReviewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        coverChecks.allowCoreThreadTimeOut(true);
        enabled = env.getProperty("qingfeng.image-review.enabled", Boolean.class, false);
        generatedEnabled = env.getProperty("qingfeng.image-review.generated-enabled", Boolean.class, enabled ||
                !env.acceptsProfiles(org.springframework.core.env.Profiles.of("test"))
                && env.getProperty("qingfeng.cover.automatic.enabled", Boolean.class, false));
    }

    public record OwnerReview(String id, Kind kind, Status status, String reasonCode, String message,
            boolean canRetry, boolean canAppeal, String reviewNote, Instant reviewedAt, Instant retryAt, String coverId, boolean generated) {}
    public record Review(String id, String owner, String target, Kind kind, Status status, Instant createdAt, String labels) {}
    public record Picture(byte[] bytes, String mediaType) {}
    public record Checked(Picture image, Result result) {
        byte[] approved() { return result.status() == Status.APPROVED ? image.bytes() : null; }
    }
    private record Candidate(Review review, Long targetVersion, Picture image, String coverId) {}

    public MyProfile saveProfile(String owner, String name, String tagline, MultipartFile avatarFile,
            boolean removeAvatar, MultipartFile coverFile, boolean removeCover, String featuredReleaseId) {
        if (!enabled && !texts.enabled())
            return profiles.save(owner, name, tagline, avatarFile, removeAvatar, coverFile, removeCover, featuredReleaseId);
        var previous = texts.enabled() ? profiles.mine(owner) : null;
        var nameCheck = previous == null ? null : texts.prepare(owner, owner, 0, TextReviewWorkflow.Kind.ARTIST_NAME,
                previous.stageName(), ArtistProfileService.validStageName(name));
        var bioCheck = previous == null ? null : texts.prepare(owner, owner, 0, TextReviewWorkflow.Kind.ARTIST_BIO,
                previous.tagline(), ArtistProfileService.validTagline(tagline));
        if (avatarFile != null && removeAvatar || coverFile != null && removeCover)
            throw new DomainException("INVALID_ARTIST_IMAGE", "请重新选择图片后保存。");
        byte[] avatarBytes = profiles.prepareAvatar(avatarFile), coverBytes = profiles.prepareCover(coverFile);
        var avatar = enabled ? checkProfileImage(Kind.PROFILE_AVATAR, avatarBytes) : null;
        var cover = enabled ? checkProfileImage(Kind.PROFILE_COVER, coverBytes) : null;
        return tx.execute(status -> {
            lockOwner(owner);
            var current = previous == null ? null : profiles.mine(owner);
            var profile = profiles.savePrepared(owner,
                    current == null ? name : texts.accept(nameCheck, current.stageName()),
                    current == null ? tagline : texts.accept(bioCheck, current.tagline()),
                    enabled ? avatar == null ? null : avatar.approved() : avatarBytes, removeAvatar,
                    enabled ? cover == null ? null : cover.approved() : coverBytes, removeCover, featuredReleaseId);
            if (enabled) {
                recordProfileImage(owner, Kind.PROFILE_AVATAR, avatar, removeAvatar);
                recordProfileImage(owner, Kind.PROFILE_COVER, cover, removeCover);
            }
            return profile;
        });
    }

    private Checked checkProfileImage(Kind kind, byte[] bytes) {
        return bytes == null ? null : check(kind, new Picture(bytes, JPEG));
    }

    private void recordProfileImage(String owner, Kind kind, Checked image, boolean removed) {
        if (image != null) record(owner, owner, kind, null, image);
        else if (removed) {
            supersede(owner, owner, kind);
            db.update("""
                    INSERT INTO image_moderation (id,creator_id,target_id,kind,status,media_type)
                    VALUES (?,?,?,?,'SUPERSEDED',?)
                    """, UUID.randomUUID().toString(), owner, owner, kind.name(), JPEG);
        }
    }

    public CoverApi.Asset uploadSongCover(String owner, String work, MultipartFile file) throws IOException {
        if (!enabled) try (var input = file.getInputStream()) { return covers.upload(owner, work, input); }
        long version = covers.state(owner, work).version();
        var checked = check(Kind.SONG_COVER, new Picture(prepareSongCover(file), JPEG));
        var asset = tx.execute(status -> {
            lockOwner(owner);
            covers.state(owner, work);
            publications.coverSuperseded(owner, work);
            String review = record(owner, work, Kind.SONG_COVER, version, checked);
            var uploaded = checked.approved() == null ? null : covers.uploadReviewed(owner, work, checked.approved());
            if (uploaded != null) db.update("UPDATE image_moderation SET source_cover_id=? WHERE id=?", uploaded.id(), review);
            return uploaded;
        });
        requireApproved(checked.result().status());
        return asset;
    }

    private static byte[] prepareSongCover(MultipartFile file) throws IOException {
        try (var stream = file.getInputStream()) {
            return CoverImageStore.prepareUpload(stream);
        }
    }

    public Checked prepareAlbumCover(byte[] jpeg) {
        return !enabled || jpeg == null ? null : check(Kind.ALBUM_COVER, new Picture(jpeg, JPEG));
    }

    /** The album caller holds the creator lock; candidate recording and the public update commit together. */
    public byte[] acceptAlbumCover(String owner, String album, long version, byte[] jpeg, Checked checked, boolean removed) {
        if (!enabled) return jpeg;
        if (checked != null) {
            String id = record(owner, album, Kind.ALBUM_COVER, version, checked);
            var current = db.queryForList("SELECT cover_key FROM listening_album WHERE id=? AND creator_id=?", String.class, album, owner);
            db.update("UPDATE image_moderation SET source_cover_id=? WHERE id=?", current.isEmpty() ? null : current.get(0), id);
            return checked.approved();
        }
        if (removed) {
            supersede(owner, album, Kind.ALBUM_COVER);
            db.update("INSERT INTO image_moderation(id,creator_id,target_id,kind,status,media_type) VALUES(?,?,?,'ALBUM_COVER','SUPERSEDED',?)",
                    UUID.randomUUID().toString(),owner,album,JPEG);
        }
        return null;
    }

    public DistributionOrder uploadDistributionCover(DistributionService service, String owner, String order, long revision,
            MultipartFile file) throws IOException {
        try (var input = file.getInputStream()) {
            return uploadPreparedDistributionCover(service, owner, order, revision, service.prepareCoverUpload(owner, order, revision, input, null));
        }
    }

    public DistributionOrder uploadPreparedDistributionCover(DistributionService service, String owner, String order, long revision,
            com.qingfeng.music.distribution.DistributionRepository.Binary prepared) throws IOException {
        var picture = new Picture(prepared.bytes(), prepared.attachment().contentType());
        if (!enabled) return service.uploadPreparedCover(owner, order, revision, stream(picture));
        return tx.execute(status -> {
            lockOwner(owner);
            service.requireEditable(owner, order, revision);
            // This is a private application attachment. Delivery still requires the operator's final artwork confirmation.
            var saved = applyDistribution(service, owner, order, revision, picture);
            var id = record(owner, order, Kind.DISTRIBUTION_COVER, saved.revision(),
                    new Checked(picture, new Result(Status.PROCESSING, null, "封面已保存，正在自动审核")));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { dispatchCoverReview(owner, id); }
            });
            return saved;
        });
    }

    private void dispatchCoverReview(String owner, String id) {
        try {
            coverChecks.execute(() -> {
                try { checkSavedCover(owner, id); }
                catch (RuntimeException error) {
                    LoggerFactory.getLogger(getClass()).warn("Distribution cover review could not finish ({})", error.getClass().getSimpleName());
                    // A database outage leaves a durable PROCESSING row visible to staff and recoverable on the next status read.
                    fallbackCoverReview(owner, id);
                }
            });
        } catch (RejectedExecutionException busy) {
            fallbackCoverReview(owner, id);
        }
    }

    private void fallbackCoverReview(String owner, String id) {
        try { finishCoverReview(owner, id, new Result(Status.PENDING, null, MANUAL_REVIEW, "UNAVAILABLE", false)); }
        catch (RuntimeException error) {
            LoggerFactory.getLogger(getClass()).warn("Distribution cover review fallback deferred ({})", error.getClass().getSimpleName());
        }
    }

    private void checkSavedCover(String owner, String id) {
        for (int attempt = 0; attempt < 2; attempt++) {
            var candidates = db.query("SELECT " + SUMMARY + ",target_version,media_type,image_bytes,source_cover_id FROM image_moderation "
                    + "WHERE id=? AND status='PROCESSING'", (rs, index) -> candidate(rs), id);
            if (candidates.isEmpty()) return;
            var image = candidates.get(0).image();
            try {
                var result = gateway.check(Kind.DISTRIBUTION_COVER, image.bytes(), image.mediaType());
                if (!List.of(Status.APPROVED, Status.PENDING, Status.REJECTED).contains(result.status()))
                    throw new IllegalStateException("Unexpected image review result");
                finishCoverReview(owner, id, result);
                return;
            } catch (RuntimeException unavailable) {
                if (attempt == 1) finishCoverReview(owner, id, new Result(Status.PENDING, null, MANUAL_REVIEW, "UNAVAILABLE", false));
            }
        }
    }

    private void finishCoverReview(String owner, String id, Result result) {
        coverReviewTx.executeWithoutResult(transaction -> {
            lockOwner(owner);
            // A newer upload or a human decision always wins over a late cloud response.
            db.update("""
                    UPDATE image_moderation SET status=?,provider_request_id=?,provider_labels=?,error_code=?,
                        image_bytes=CASE WHEN ?='APPROVED' THEN NULL ELSE image_bytes END,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PROCESSING'
                    """, result.status().name(), limit(result.requestId(), 128), limit(result.labels(), 1000), result.errorCode(), result.status().name(), id);
        });
    }

    @PreDestroy void stopCoverReviews() { coverChecks.shutdownNow(); }

    public DistributionOrder submitDistribution(DistributionService service, String owner, String order, long revision) {
        if (!enabled) return service.submit(owner, order, revision);
        return tx.execute(transaction -> {
            lockOwner(owner);
            var application = service.get(owner, order);
            // Legacy pending candidates were not attached to the order; keep their previous approval requirement.
            if (!DistributionService.OPERATOR_ARTWORK.equals(application.draft().coverRights()) && db.queryForObject("""
                    SELECT COUNT(*) FROM image_moderation WHERE creator_id=? AND target_id=? AND kind='DISTRIBUTION_COVER'
                      AND status='PENDING' AND target_version IS NULL
                    """, Integer.class, owner, order) > 0)
                throw new DomainException("IMAGE_REVIEW_PENDING", "发行封面正在审核，审核通过后可提交发行。");
            if (!DistributionService.OPERATOR_ARTWORK.equals(application.draft().coverRights()) && application.cover() != null
                    && status(owner, order).stream().anyMatch(review ->
                    review.kind() == Kind.DISTRIBUTION_COVER && review.status() == Status.REJECTED))
                throw new DomainException("IMAGE_REVIEW_REJECTED", "发行封面未通过审核，请更换图片或选择由运营准备封面。");
            return service.submit(owner, order, revision);
        });
    }

    public List<OwnerReview> status(String owner, String target) {
        if (!enabled) return List.of();
        recoverCoverReviews(owner);
        return db.query("SELECT " + OWNER_SUMMARY + """
                 FROM image_moderation WHERE (queue_position IN (
                    SELECT MAX(queue_position) FROM image_moderation WHERE creator_id=? AND target_id=? GROUP BY kind
                ) OR (creator_id=? AND target_id=? AND status IN ('PENDING','PROCESSING'))) AND status<>'SUPERSEDED'
                ORDER BY CASE WHEN status IN ('PENDING','PROCESSING') AND generated_candidate=FALSE THEN 0 ELSE 1 END,queue_position DESC
                """, (rs, index) -> ownerReview(rs),
                owner, target == null ? owner : target, owner, target == null ? owner : target);
    }

    public List<OwnerReview> status(String owner, String target, String cover) {
        if (cover == null) return status(owner, target);
        if (!enabled) return List.of();
        return db.query("SELECT " + OWNER_SUMMARY + " FROM image_moderation WHERE creator_id=? AND target_id=? AND source_cover_id=? AND status<>'SUPERSEDED' ORDER BY queue_position DESC LIMIT 1",
                (rs,index)->ownerReview(rs),owner,target,cover);
    }

    public List<Review> pending(int limit) {
        if (!enabled) return List.of();
        return db.query("SELECT " + SUMMARY + " FROM image_moderation WHERE status IN ('PENDING','PROCESSING') AND image_bytes IS NOT NULL"
                + " ORDER BY queue_position LIMIT ?", (rs, index) -> review(rs), limit);
    }

    public Picture preview(String id) { return candidate(id).image(); }

    public void decide(String id, boolean approve, String actor, String note) {
        if (!enabled) throw missing();
        var owner = db.query("SELECT creator_id FROM image_moderation WHERE id=? AND status IN ('PENDING','PROCESSING')",
                (rs, index) -> rs.getString(1), id).stream().findFirst().orElseThrow(ImageModerationWorkflow::missing);
        var publication = tx.execute(status -> {
            lockOwner(owner);
            var candidate = candidate(id);
            var review = candidate.review();
            var song = review.kind() == Kind.SONG_COVER;
            String event = null;
            Status decision = Status.REJECTED;
            if (song) {
                String cover = approve ? candidate.coverId() != null ? candidate.coverId()
                        : covers.uploadReviewed(owner, review.target(), candidate.image().bytes()).id() : null;
                // The selection gate and the human decision commit together.
                if (approve) db.update("UPDATE image_moderation SET status='APPROVED',source_cover_id=? WHERE id=?", cover, id);
                if (candidate.coverId() == null) {
                    event = publications.resolveCover(owner, review.target(), id, cover).orElse(null);
                    if (cover != null && event == null) selectSongCover(candidate, cover);
                }
                if (approve) decision = Status.APPROVED;
            } else if (approve) {
                decision = apply(candidate);
            }
            db.update("""
                    UPDATE image_moderation SET status=?,image_bytes=NULL,reviewed_by=?,review_note=?,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, decision.name(), actor, note, id);
            return approve && event != null ? new ApprovedPublication(review.target(), event) : null;
        });
        if (publication != null) publications.afterCoverApproval(owner, publication.work(), publication.event());
    }

    private record ApprovedPublication(String work, String event) {}

    private void selectSongCover(Candidate candidate, String cover) {
        var review = candidate.review();
        try {
            covers.select(review.owner(), review.target(), cover, candidate.targetVersion());
        } catch (DomainException error) {
            if (!"COVER_VERSION_CONFLICT".equals(error.code())) throw error;
        }
    }

    private Status apply(Candidate candidate) {
        var review = candidate.review();
        switch (review.kind()) {
            case PROFILE_AVATAR, PROFILE_COVER -> profiles.applyReviewedImage(review.owner(), review.kind() == Kind.PROFILE_AVATAR,
                    candidate.image().bytes());
            case SONG_COVER -> throw new IllegalStateException("Song cover review requires publication coordination");
            case ALBUM_COVER -> {
                int changed = db.update("UPDATE listening_album SET cover_key=?,cover_jpeg=?,version=version+1,updated_at=CURRENT_TIMESTAMP WHERE id=? AND creator_id=? AND (cover_key=? OR (cover_key IS NULL AND ? IS NULL))",
                        UUID.randomUUID().toString(), candidate.image().bytes(), review.target(), review.owner(), candidate.coverId(), candidate.coverId());
                if (changed != 1) return Status.SUPERSEDED;
            }
            case DISTRIBUTION_COVER -> {
                // New asynchronous candidates have already been saved; approval must not rewrite a later draft or submission.
                if (candidate.targetVersion() != null) break;
                var service = distributions.getObject();
                var order = service.get(review.owner(), review.target());
                try {
                    applyDistribution(service, review.owner(), review.target(), order.revision(), candidate.image());
                } catch (DomainException error) {
                    if ("DISTRIBUTION_CONFLICT".equals(error.code())) return Status.SUPERSEDED;
                    throw error;
                }
            }
        }
        return Status.APPROVED;
    }

    private static DistributionOrder applyDistribution(DistributionService service, String owner, String order,
            long revision, Picture picture) {
        try {
            return service.uploadPreparedCover(owner, order, revision, stream(picture));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static ByteArrayInputStream stream(Picture picture) { return new ByteArrayInputStream(picture.bytes()); }

    private Checked check(Kind kind, Picture picture) {
        Result result;
        try { result = gateway.check(kind, picture.bytes(), picture.mediaType()); }
        catch (RuntimeException error) { result = new Result(Status.PROCESSING, null, "审核服务暂时异常", "UNAVAILABLE", true); }
        if (result.status() == Status.PROCESSING && !result.retryable())
            result = new Result(Status.PENDING, result.requestId(), MANUAL_REVIEW, result.errorCode(), false);
        return new Checked(picture, result);
    }

    private void lockOwner(String owner) {
        db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, owner);
    }

    private String record(String owner, String target, Kind kind, Long version, Checked checked) {
        supersede(owner, target, kind);
        var result = checked.result();
        byte[] pending = result.status() != Status.APPROVED ? checked.image().bytes() : null;
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO image_moderation
                    (id,creator_id,target_id,kind,status,target_version,media_type,image_bytes,provider_request_id,provider_labels,
                     error_code,attempts,next_attempt_at,retained_until)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, owner, target, kind.name(), result.status().name(), version,
                checked.image().mediaType(), pending, limit(result.requestId(), 128), limit(result.labels(), 1000),
                result.errorCode(), result.status() == Status.PROCESSING && result.errorCode() == null ? 0 : 1,
                result.status() == Status.PROCESSING ? Timestamp.from(Instant.now().plusSeconds(15)) : null,
                Timestamp.from(Instant.now().plusSeconds(7 * 86400)));
        return id;
    }

    private void supersede(String owner, String target, Kind kind) {
        db.update("""
                UPDATE image_moderation SET status='SUPERSEDED',image_bytes=NULL
                WHERE creator_id=? AND target_id=? AND kind=? AND status IN ('PENDING','PROCESSING')
                """, owner, target, kind.name());
    }

    private Candidate candidate(String id) {
        if (!enabled && !generatedEnabled) throw missing();
        return db.query("SELECT " + SUMMARY + ",target_version,media_type,image_bytes,source_cover_id FROM image_moderation "
                + "WHERE id=? AND status IN ('PENDING','PROCESSING') AND image_bytes IS NOT NULL AND (retained_until IS NULL OR retained_until>CURRENT_TIMESTAMP)", (rs, index) -> candidate(rs),
                id).stream().findFirst().orElseThrow(ImageModerationWorkflow::missing);
    }

    private static Candidate candidate(ResultSet rs) throws SQLException {
        return new Candidate(review(rs), rs.getObject("target_version", Long.class),
                new Picture(rs.getBytes("image_bytes"), rs.getString("media_type")), rs.getString("source_cover_id"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var time = rs.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }

    private static OwnerReview ownerReview(ResultSet rs) throws SQLException {
        var state = Status.valueOf(rs.getString("status"));
        String code = reason(rs.getString("provider_labels"), rs.getString("error_code"));
        boolean human = rs.getString("reviewed_by") != null;
        if (state == Status.APPROVED) code = "APPROVED";
        else if (state == Status.REJECTED && human) code = "MANUAL_REJECTION";
        boolean retained = rs.getBoolean("has_image") && (instant(rs, "retained_until") == null
                || instant(rs, "retained_until").isAfter(Instant.now()));
        boolean appealed = rs.getTimestamp("appealed_at") != null;
        String message = switch (state) {
            case APPROVED -> "图片已通过审核。";
            case PROCESSING -> rs.getString("error_code") == null ? "图片已保存，正在自动审核。当前图片继续显示。"
                    : "审核服务暂时异常，正在自动重试。当前图片继续显示。";
            case PENDING -> appealed ? "已申请人工复核，处理结果会在这里更新。当前图片继续显示。"
                    : "SERVICE_UNAVAILABLE".equals(code) ? "自动审核暂不可用，已转人工复核。当前图片继续显示。"
                    : "图片存在疑似风险，正在人工复核。当前图片继续显示。";
            case REJECTED -> human ? "人工复核未通过，请更换图片。" : description(code) + "，未通过自动审核。";
            default -> "这次图片已被更新的选择替换。";
        };
        Kind kind = Kind.valueOf(rs.getString("kind"));
        if (kind == Kind.PROFILE_AVATAR || kind == Kind.PROFILE_COVER) message = message.replace("封面疑似", "图片疑似");
        if (kind == Kind.DISTRIBUTION_COVER && (state == Status.PROCESSING || state == Status.PENDING))
            message = state == Status.PROCESSING ? "封面已保存，正在后台审核。你可以继续填写并提交资料。"
                    : "封面已保存，将由工作人员复核。你可以继续填写并提交资料。";
        if (!retained && (state == Status.PENDING || state == Status.PROCESSING))
            message = "图片复核保留期已结束，请重新上传图片。当前图片继续显示。";
        return new OwnerReview(rs.getString("id"), kind, state, code, message,
                state == Status.PROCESSING && retained && rs.getInt("attempts") < MAX_ATTEMPTS && rs.getString("error_code") != null,
                state == Status.REJECTED && !human && !appealed && retained, rs.getString("review_note"),
                instant(rs, "reviewed_at"), instant(rs, "next_attempt_at"), rs.getString("source_cover_id"),rs.getBoolean("generated_candidate"));
    }

    private static String reason(String labels, String error) {
        if (error != null || java.util.Objects.toString(labels, "").contains("自动审核暂不可用")) return "SERVICE_UNAVAILABLE";
        String text = java.util.Objects.toString(labels, "").toLowerCase(java.util.Locale.ROOT);
        if (text.contains("politic")) return "POLITICS";
        if (text.contains("porn") || text.contains("sexual")) return "SEXUAL_CONTENT";
        if (text.contains("violent") || text.contains("terror")) return "VIOLENCE";
        if (text.contains("gambl")) return "GAMBLING";
        if (text.contains("drug") || text.contains("contraband")) return "PROHIBITED_CONTENT";
        if (text.contains("ad_") || text.contains("spam")) return "ADVERTISING";
        return "CONTENT_POLICY";
    }

    private static String description(String code) {
        return switch (code) {
            case "POLITICS" -> "封面疑似涉及政治敏感元素";
            case "SEXUAL_CONTENT" -> "封面疑似含有色情或不适宜的裸露内容";
            case "VIOLENCE" -> "封面疑似含有暴力或恐怖内容";
            case "GAMBLING" -> "封面疑似涉及赌博推广";
            case "PROHIBITED_CONTENT" -> "封面疑似含有违禁内容";
            case "ADVERTISING" -> "封面疑似含有违规广告或引流内容";
            default -> "封面疑似不符合图片使用规范";
        };
    }

    public OwnerReview retry(String owner, String id) {
        return tx.execute(transaction -> {
            lockOwner(owner);
            var current = ownedLatest(owner, id);
            if (!current.canRetry()) return current;
            // Reuse the saved candidate, request and bounded attempt counter. Never re-upload or reset the budget.
            db.update("UPDATE image_moderation SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=? AND status='PROCESSING' AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)", id);
            return ownedLatest(owner, id);
        });
    }

    public OwnerReview appeal(String owner, String id) {
        return tx.execute(transaction -> {
            lockOwner(owner);
            var current = ownedLatest(owner, id);
            if (current.status() == Status.PENDING) return current;
            if (!current.canAppeal()) throw new DomainException("IMAGE_REVIEW_APPEAL_UNAVAILABLE", "这次图片无法再次复核，请重新上传图片。");
            db.update("UPDATE image_moderation SET status='PENDING',appealed_at=CURRENT_TIMESTAMP,next_attempt_at=NULL,lease_token=NULL,lease_until=NULL WHERE id=? AND status='REJECTED'", id);
            return ownedLatest(owner, id);
        });
    }

    private OwnerReview ownedLatest(String owner, String id) {
        if (!enabled) throw missing();
        return db.query("SELECT " + OWNER_SUMMARY + """
                 FROM image_moderation r WHERE r.id=? AND r.creator_id=? AND r.status<>'SUPERSEDED'
                  AND NOT EXISTS (SELECT 1 FROM image_moderation newer WHERE newer.creator_id=r.creator_id
                    AND newer.target_id=r.target_id AND newer.kind=r.kind AND newer.queue_position>r.queue_position
                    AND (r.generated_candidate=FALSE OR newer.source_cover_id=r.source_cover_id))
                """, (rs, index) -> ownerReview(rs), id, owner).stream().findFirst().orElseThrow(ImageModerationWorkflow::missing);
    }

    /** Generated images may be previewed privately but cannot be selected or automatically published before approval. */
    public String generatedStatus(String work, String coverId) {
        if (!generatedEnabled) return Status.APPROVED.name();
        var existing = db.query("SELECT status FROM image_moderation WHERE target_id=? AND source_cover_id=? ORDER BY queue_position DESC LIMIT 1",
                (rs, index) -> rs.getString(1), work, coverId);
        if (!existing.isEmpty()) return existing.get(0);
        String owner = db.queryForObject("SELECT owner_id FROM music_work WHERE id=? AND deleted_at IS NULL", String.class, work);
        var asset = covers.state(owner, work).assets().stream().filter(a -> a.id().equals(coverId)).findFirst().orElseThrow(ImageModerationWorkflow::missing);
        // Historical uploads already went through the upload gateway. Do not quarantine old published covers.
        if (asset.origin().equals("UPLOADED")) return Status.APPROVED.name();
        // Existing selections and immutable publication/share snapshots predate this gate.
        // New generated candidates have a review row before any selection is permitted.
        Integer published = db.queryForObject("""
                SELECT (SELECT COUNT(*) FROM work_cover WHERE work_id=? AND cover_id=?)
                     + (SELECT COUNT(*) FROM artist_song_release WHERE work_id=? AND cover_id=?)
                     + (SELECT COUNT(*) FROM share_link WHERE work_id=? AND cover_id=?)
                """,Integer.class,work,coverId,work,coverId,work,coverId);
        if (published != null && published > 0) return Status.APPROVED.name();
        byte[] image;
        try (var input = covers.open(owner, work, coverId).source().open()) { image = input.readNBytes(5 * 1024 * 1024 + 1); }
        catch (IOException error) { throw new UncheckedIOException(error); }
        if (image.length > 5 * 1024 * 1024) throw new DomainException("INVALID_COVER_IMAGE", "封面图片超过大小限制");
        return tx.execute(transaction -> {
            lockOwner(owner);
            var rows = db.queryForList("SELECT status FROM image_moderation WHERE target_id=? AND source_cover_id=? ORDER BY queue_position DESC LIMIT 1", String.class, work, coverId);
            if (!rows.isEmpty()) return rows.get(0);
            String id = UUID.randomUUID().toString();
            db.update("""
                    INSERT INTO image_moderation(id,creator_id,target_id,kind,status,target_version,media_type,image_bytes,generated_candidate,
                        source_cover_id,attempts,next_attempt_at,retained_until)
                    VALUES(?,?,?,'SONG_COVER','PROCESSING',?,'image/jpeg',?,TRUE,?,0,CURRENT_TIMESTAMP,?)
                    """, id, owner, work, covers.state(owner, work).version(), image, coverId,
                    Timestamp.from(Instant.now().plusSeconds(7 * 86400)));
            return Status.PROCESSING.name();
        });
    }

    /** Called by the private API recovery worker. Database leases fence both nodes and late cloud responses. */
    public void processOnce() {
        if (!enabled) return;
        var ids = db.queryForList("""
                SELECT id FROM image_moderation WHERE kind<>'DISTRIBUTION_COVER' AND status='PROCESSING'
                  AND image_bytes IS NOT NULL AND attempts<? AND next_attempt_at<=CURRENT_TIMESTAMP
                  AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP) ORDER BY queue_position LIMIT 1
                """, String.class, MAX_ATTEMPTS);
        if (ids.isEmpty()) return;
        String id = ids.get(0), token = UUID.randomUUID().toString();
        if (db.update("""
                UPDATE image_moderation SET lease_token=?,lease_until=?,attempts=attempts+1
                WHERE id=? AND status='PROCESSING' AND attempts<? AND next_attempt_at<=CURRENT_TIMESTAMP
                  AND image_bytes IS NOT NULL AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
                """, token, Timestamp.from(Instant.now().plusSeconds(120)), id, MAX_ATTEMPTS) != 1) return;
        var candidate = candidate(id);
        var checked = check(candidate.review().kind(), candidate.image());
        var publication = coverReviewTx.execute(transaction -> {
            lockOwner(candidate.review().owner());
            var attempts = db.queryForList("SELECT attempts FROM image_moderation WHERE id=? AND status='PROCESSING' AND lease_token=?", Integer.class, id, token);
            if (attempts.isEmpty()) return null;
            String event = null;
            var result = checked.result();
            boolean retry = result.status() == Status.PROCESSING && result.retryable() && attempts.get(0) < MAX_ATTEMPTS;
            Status state = result.status() == Status.PROCESSING && !retry ? Status.PENDING : result.status();
            if (db.update("""
                    UPDATE image_moderation SET status=?,provider_labels=?,provider_request_id=?,error_code=?,
                        next_attempt_at=?,lease_token=NULL,lease_until=NULL,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PROCESSING' AND lease_token=? AND lease_until>CURRENT_TIMESTAMP
                      AND (retained_until IS NULL OR retained_until>CURRENT_TIMESTAMP)
                    """, state.name(), state == Status.PENDING && result.errorCode() != null ? MANUAL_REVIEW : limit(result.labels(), 1000),
                    limit(result.requestId(), 128), result.errorCode(), retry ? Timestamp.from(Instant.now().plusSeconds(30)) : null, id, token) != 1) return null;
            if (state == Status.APPROVED) {
                if (candidate.review().kind() == Kind.SONG_COVER && candidate.coverId() == null) {
                    String cover = covers.uploadReviewed(candidate.review().owner(), candidate.review().target(), candidate.image().bytes()).id();
                    db.update("UPDATE image_moderation SET source_cover_id=? WHERE id=?", cover, id);
                    event = publications.resolveCover(candidate.review().owner(), candidate.review().target(), id, cover).orElse(null);
                    if (event == null) selectSongCover(candidate, cover);
                } else if (candidate.review().kind() != Kind.SONG_COVER) {
                    Status applied = apply(candidate);
                    if (applied != Status.APPROVED) db.update("UPDATE image_moderation SET status=? WHERE id=?", applied.name(), id);
                }
                db.update("UPDATE image_moderation SET image_bytes=NULL WHERE id=?", id);
            } else if (state == Status.REJECTED && candidate.review().kind() == Kind.SONG_COVER) {
                publications.resolveCover(candidate.review().owner(), candidate.review().target(), id, null);
            }
            return event;
        });
        if (publication != null) publications.afterCoverApproval(candidate.review().owner(), candidate.review().target(), publication);
    }

    public void expireCandidates() {
        if (!enabled) return;
        // Expiring bytes never deletes review history or changes a published cover.
        db.update("UPDATE image_moderation SET image_bytes=NULL WHERE retained_until<CURRENT_TIMESTAMP AND image_bytes IS NOT NULL");
        db.update("UPDATE image_moderation SET status='PENDING',error_code='WORKER_INTERRUPTED',lease_token=NULL,lease_until=NULL,next_attempt_at=NULL WHERE status='PROCESSING' AND attempts>=? AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)", MAX_ATTEMPTS);
    }

    private void recoverCoverReviews(String owner) {
        db.update("""
                UPDATE image_moderation SET status='PENDING',provider_labels=?,error_code='WORKER_INTERRUPTED'
                WHERE creator_id=? AND kind='DISTRIBUTION_COVER' AND status='PROCESSING' AND created_at<?
                """, MANUAL_REVIEW, owner, Timestamp.from(Instant.now().minusSeconds(120)));
    }

    private static Review review(ResultSet rs) throws SQLException {
        return new Review(rs.getString("id"), rs.getString("creator_id"), rs.getString("target_id"),
                Kind.valueOf(rs.getString("kind")), Status.valueOf(rs.getString("status")),
                rs.getTimestamp("created_at").toInstant(), rs.getString("provider_labels"));
    }

    private static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static void requireApproved(Status status) {
        if (status == Status.PENDING) throw new DomainException("IMAGE_REVIEW_PENDING", "图片正在审核，审核通过后可使用。");
        if (status == Status.PROCESSING) throw new DomainException("IMAGE_REVIEW_PROCESSING", "图片已保存，审核服务暂时异常，正在自动重试。当前图片继续显示。");
        if (status != Status.APPROVED) throw new DomainException("IMAGE_REVIEW_REJECTED", "图片未通过审核，请更换图片。");
    }

    private static DomainException missing() {
        return new DomainException("IMAGE_REVIEW_NOT_FOUND", "图片已处理或已被新的上传替换。");
    }
}
