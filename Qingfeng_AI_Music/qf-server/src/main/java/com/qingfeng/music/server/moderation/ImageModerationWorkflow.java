package com.qingfeng.music.server.moderation;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionOrder.FileKind;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.infrastructure.storage.CoverImageStore;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.ArtistProfileService.MyProfile;
import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Kind;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Result;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
@Profile({"mysql", "test"})
public class ImageModerationWorkflow {
    private static final String JPEG = "image/jpeg";
    private static final String PNG = "image/png";
    private static final int MAX_BYTES = 5 * 1024 * 1024;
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
        if (!enabled) try (var input = file.getInputStream()) { return service.upload(owner, order, revision, FileKind.COVER, input); }
        service.requireEditable(owner, order, revision);
        var checked = check(Kind.DISTRIBUTION_COVER, prepareDistributionCover(file));
        var result = tx.execute(status -> {
            lockOwner(owner);
            service.requireEditable(owner, order, revision);
            record(owner, order, Kind.DISTRIBUTION_COVER, null, checked);
            return checked.approved() == null ? null : applyDistribution(service, owner, order, revision, checked.image());
        });
        requireApproved(checked.result().status());
        return result;
    }

    public DistributionOrder submitDistribution(DistributionService service, String owner, String order, long revision) {
        if (!enabled) return service.submit(owner, order, revision);
        return tx.execute(transaction -> {
            lockOwner(owner);
            if (status(owner, order).stream().anyMatch(review ->
                    review.kind() == Kind.DISTRIBUTION_COVER && review.status() == Status.PENDING))
                throw new DomainException("IMAGE_REVIEW_PENDING", "发行封面正在审核，审核通过后可提交发行。");
            return service.submit(owner, order, revision);
        });
    }

    private static Picture prepareDistributionCover(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > MAX_BYTES) throw invalidImage();
        try (var in = new MemoryCacheImageInputStream(file.getInputStream())) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!"JPEG".equals(format) && !"png".equalsIgnoreCase(format)) throw invalidImage();
                reader.setInput(in, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 8192 || height > 8192 || (long) width * height > 20_000_000)
                    throw invalidImage();
                var decoded = reader.read(0);
                if (decoded == null) throw invalidImage();
                try {
                    if ("JPEG".equals(format)) return new Picture(file.getBytes(), JPEG);
                    var encoded = new ByteArrayOutputStream();
                    if (!ImageIO.write(decoded, "png", encoded) || encoded.size() > MAX_BYTES) throw invalidImage();
                    return new Picture(encoded.toByteArray(), PNG);
                } finally {
                    decoded.flush();
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException error) {
            throw invalidImage();
        }
    }

    private static DomainException invalidImage() {
        return new DomainException("INVALID_DISTRIBUTION_COVER", "请选择 5 MB 以内、可以读取的 JPG 或 PNG 封面。");
    }

    public List<OwnerReview> status(String owner, String target) {
        if (!enabled) return List.of();
        return db.query("""
                SELECT kind,status FROM image_moderation WHERE queue_position IN (
                    SELECT MAX(queue_position) FROM image_moderation WHERE creator_id=? AND target_id=? GROUP BY kind
                ) AND status<>'SUPERSEDED'
                """, (rs, index) -> new OwnerReview(Kind.valueOf(rs.getString(1)), Status.valueOf(rs.getString(2))),
                owner, target == null ? owner : target);
    }

    public List<Review> pending(int limit) {
        if (!enabled) return List.of();
        return db.query("SELECT " + SUMMARY + " FROM image_moderation WHERE status='PENDING'"
                + " ORDER BY queue_position LIMIT ?", (rs, index) -> review(rs), limit);
    }

    public Picture preview(String id) { return candidate(id).image(); }

    public void decide(String id, boolean approve, String actor, String note) {
        if (!enabled) throw missing();
        var owner = db.query("SELECT creator_id FROM image_moderation WHERE id=? AND status='PENDING'",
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
                    WHERE id=? AND status='PENDING'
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
            return service.upload(owner, order, revision, FileKind.COVER, stream(picture));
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

    private void record(String owner, String target, Kind kind, Long version, Checked checked) {
        supersede(owner, target, kind);
        var result = checked.result();
        byte[] pending = result.status() == Status.PENDING ? checked.image().bytes() : null;
        db.update("""
                INSERT INTO image_moderation
                    (id,creator_id,target_id,kind,status,target_version,media_type,image_bytes,provider_request_id,provider_labels)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), owner, target, kind.name(), result.status().name(), version,
                checked.image().mediaType(), pending, limit(result.requestId(), 128), limit(result.labels(), 1000));
    }

    private void supersede(String owner, String target, Kind kind) {
        db.update("""
                UPDATE image_moderation SET status='SUPERSEDED',image_bytes=NULL
                WHERE creator_id=? AND target_id=? AND kind=? AND status='PENDING'
                """, owner, target, kind.name());
    }

    private Candidate candidate(String id) {
        if (!enabled) throw missing();
        return db.query("SELECT " + SUMMARY + ",target_version,media_type,image_bytes FROM image_moderation "
                + "WHERE id=? AND status='PENDING'", (rs, index) -> new Candidate(review(rs),
                rs.getObject("target_version", Long.class), new Picture(rs.getBytes("image_bytes"), rs.getString("media_type"))),
                id).stream().findFirst().orElseThrow(ImageModerationWorkflow::missing);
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
