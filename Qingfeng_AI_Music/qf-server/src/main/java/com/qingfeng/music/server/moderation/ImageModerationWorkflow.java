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
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ArtistProfileService profiles;
    private final CoverApi covers;
    private final ObjectProvider<DistributionService> distributions;
    private final ImageModerationGateway gateway;
    private final FinalizedSongPublication publications;
    private final boolean enabled;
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
    }

    public record OwnerReview(Kind kind, Status status) {}
    public record Review(String id, String owner, String target, Kind kind, Status status, Instant createdAt, String labels) {}
    public record Picture(byte[] bytes, String mediaType) {}
    private record Checked(Picture image, Result result) {
        byte[] approved() { return result.status() == Status.APPROVED ? image.bytes() : null; }
    }
    private record Candidate(Review review, Long targetVersion, Picture image) {}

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
            record(owner, work, Kind.SONG_COVER, version, checked);
            return checked.approved() == null ? null : covers.uploadReviewed(owner, work, checked.approved());
        });
        requireApproved(checked.result().status());
        return asset;
    }

    private static byte[] prepareSongCover(MultipartFile file) throws IOException {
        try (var stream = file.getInputStream()) {
            return CoverImageStore.prepareUpload(stream);
        }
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
        try { finishCoverReview(owner, id, new Result(Status.PENDING, null, MANUAL_REVIEW)); }
        catch (RuntimeException error) {
            LoggerFactory.getLogger(getClass()).warn("Distribution cover review fallback deferred ({})", error.getClass().getSimpleName());
        }
    }

    private void checkSavedCover(String owner, String id) {
        for (int attempt = 0; attempt < 2; attempt++) {
            var candidates = db.query("SELECT " + SUMMARY + ",target_version,media_type,image_bytes FROM image_moderation "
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
                if (attempt == 1) finishCoverReview(owner, id, new Result(Status.PENDING, null, MANUAL_REVIEW));
            }
        }
    }

    private void finishCoverReview(String owner, String id, Result result) {
        coverReviewTx.executeWithoutResult(transaction -> {
            lockOwner(owner);
            // A newer upload or a human decision always wins over a late cloud response.
            db.update("""
                    UPDATE image_moderation SET status=?,provider_request_id=?,provider_labels=?,
                        image_bytes=CASE WHEN ?='PENDING' THEN image_bytes ELSE NULL END,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PROCESSING'
                    """, result.status().name(), limit(result.requestId(), 128), limit(result.labels(), 1000), result.status().name(), id);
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
        return db.query("""
                SELECT kind,status FROM image_moderation WHERE queue_position IN (
                    SELECT MAX(queue_position) FROM image_moderation WHERE creator_id=? AND target_id=? GROUP BY kind
                ) AND status<>'SUPERSEDED'
                """, (rs, index) -> new OwnerReview(Kind.valueOf(rs.getString(1)), Status.valueOf(rs.getString(2))),
                owner, target == null ? owner : target);
    }

    public List<Review> pending(int limit) {
        if (!enabled) return List.of();
        return db.query("SELECT " + SUMMARY + " FROM image_moderation WHERE status IN ('PENDING','PROCESSING')"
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
                var cover = approve ? covers.uploadReviewed(owner, review.target(), candidate.image().bytes()) : null;
                event = publications.resolveCover(owner, review.target(), id, cover == null ? null : cover.id()).orElse(null);
                if (cover != null && event == null) selectSongCover(candidate, cover.id());
                if (approve) decision = Status.APPROVED;
            } else if (approve) {
                decision = apply(candidate);
            }
            db.update("""
                    UPDATE image_moderation SET status=?,image_bytes=NULL,reviewed_by=?,review_note=?,reviewed_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status IN ('PENDING','PROCESSING')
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
        return new Checked(picture, gateway.check(kind, picture.bytes(), picture.mediaType()));
    }

    private void lockOwner(String owner) {
        db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, owner);
    }

    private String record(String owner, String target, Kind kind, Long version, Checked checked) {
        supersede(owner, target, kind);
        var result = checked.result();
        byte[] pending = result.status() == Status.PENDING || result.status() == Status.PROCESSING ? checked.image().bytes() : null;
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO image_moderation
                    (id,creator_id,target_id,kind,status,target_version,media_type,image_bytes,provider_request_id,provider_labels)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id, owner, target, kind.name(), result.status().name(), version,
                checked.image().mediaType(), pending, limit(result.requestId(), 128), limit(result.labels(), 1000));
        return id;
    }

    private void supersede(String owner, String target, Kind kind) {
        db.update("""
                UPDATE image_moderation SET status='SUPERSEDED',image_bytes=NULL
                WHERE creator_id=? AND target_id=? AND kind=? AND status IN ('PENDING','PROCESSING')
                """, owner, target, kind.name());
    }

    private Candidate candidate(String id) {
        if (!enabled) throw missing();
        return db.query("SELECT " + SUMMARY + ",target_version,media_type,image_bytes FROM image_moderation "
                + "WHERE id=? AND status IN ('PENDING','PROCESSING')", (rs, index) -> candidate(rs),
                id).stream().findFirst().orElseThrow(ImageModerationWorkflow::missing);
    }

    private static Candidate candidate(ResultSet rs) throws SQLException {
        return new Candidate(review(rs), rs.getObject("target_version", Long.class),
                new Picture(rs.getBytes("image_bytes"), rs.getString("media_type")));
    }

    private void recoverCoverReviews(String owner) {
        db.update("""
                UPDATE image_moderation SET status='PENDING',provider_labels=?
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
        if (status != Status.APPROVED) throw new DomainException("IMAGE_REVIEW_REJECTED", "图片未通过审核，请更换图片。");
    }

    private static DomainException missing() {
        return new DomainException("IMAGE_REVIEW_NOT_FOUND", "图片已处理或已被新的上传替换。");
    }
}
