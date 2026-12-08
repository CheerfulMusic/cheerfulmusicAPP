package com.qingfeng.music.server.artist;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService.Release;
import com.qingfeng.music.server.artist.ArtistProfileService.ReleaseSelection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
@Profile({"mysql", "test"})
public class FinalizedSongPublication {
    private static final String TOPIC = "music.finalized.publish";
    private static final String WAITING = "WAITING_COVER";
    private static final String READY = "PUBLISH_QUEUED";
    private static final String FAILED = "PUBLISH_FAILED";
    private static final int MAX_ATTEMPTS = 6;
    private static final String REJECTED = "COVER_REJECTED";
    private static final String COVER_CHANGED = "COVER_CHANGED";
    private static final String CHANGED = "RELEASE_CHANGED";
    private static final String SENT = "SENT";
    private static final String CANCELLED = "CANCELLED";
    private static final System.Logger LOG = System.getLogger(FinalizedSongPublication.class.getName());
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MediaApi media;
    private final CoverApi covers;
    private final ArtistProfileService artists;
    private final ObjectMapper json;
    private final boolean moderationEnabled;
    @org.springframework.beans.factory.annotation.Autowired
    private com.qingfeng.music.work.api.WorkApi works;

    public FinalizedSongPublication(JdbcTemplate db, TransactionTemplate tx, MediaApi media, CoverApi covers,
            ArtistProfileService artists, ObjectMapper json, Environment env) {
        this.db = db;
        this.tx = tx;
        this.media = media;
        this.covers = covers;
        this.artists = artists;
        this.json = json;
        this.moderationEnabled = env.getProperty("qingfeng.image-review.enabled", Boolean.class, false);
    }

    public record Confirmation(String requestId, String previousAssetId, Long previousReleaseVersion, String stageName) {}
    public record Status(String requestId, String assetId, String state) {}
    public record Result(MediaApi.Asset asset, ReleaseSelection publication, Status intent) {}
    public record Renamed(MediaApi.Asset asset, com.qingfeng.music.work.api.WorkApi.Work work) {}

    public Renamed renameTitle(String owner, String work, String asset, long workVersion, String previousTitle, String title) {
        if (title == null || title.isBlank() || title.length() > 100 || title.codePoints().anyMatch(Character::isISOControl))
            throw new DomainException("INVALID_ARTIST_SONG_TITLE", "请填写 100 字以内的歌名。");
        return tx.execute(status -> {
            // Publication and privacy changes take this same lock, so a concurrent publish cannot bypass the guard.
            lock(owner);
            var recording = media.get(owner, work, asset);
            db.queryForList("SELECT id FROM media_asset WHERE id=? AND work_id=? FOR UPDATE", asset, work);
            recording = media.get(owner, work, asset);
            if (!"GENERATED".equals(recording.origin()))
                throw new DomainException("INVALID_ARTIST_AUDIO", "此音频不支持修改歌名。");
            if (recording.discoverTitleLocked())
                throw new DomainException("SONG_TITLE_LOCKED", "发布到广场后无法更改歌名。");
            if (db.queryForObject("SELECT COUNT(*) FROM artist_song_release WHERE work_id=? AND asset_id=? AND show_on_profile=TRUE AND discover_published_at IS NOT NULL", Long.class, work, asset) > 0)
                throw new DomainException("AUDIO_VERSION_PUBLISHED", "此版本已发布到广场，请先设为私密再修改歌名。");
            var current = works.get(owner, work);
            if (current.version() != workVersion || !Objects.equals(recording.finalizedTitle(), previousTitle))
                throw new DomainException("WORK_VERSION_CONFLICT", "歌曲名称已变化，请刷新后重新修改。");
            if (recording.finalizedTitle() != null) {
                rename(owner, work, asset, previousTitle, title);
            } else {
                works.update(owner, work, workVersion, new com.qingfeng.music.work.api.WorkApi.Draft(
                    current.recipient(), current.occasion(), current.story(), current.message(), current.style(), title.strip(), current.vocalGender()));
            }
            return new Renamed(media.get(owner, work, asset), works.get(owner, work));
        });
    }
    private record Intent(String asset, Confirmation confirmation, String review, long coverVersion, String cover) {}
    private record Entry(String id, String state, Intent intent) {}
    private record Review(String id, String state) {}
    private record Job(String id, String owner, String work) {}

    public MediaApi.Asset rename(String owner, String work, String asset, String expectedTitle, String title) {
        if (title == null || title.isBlank() || title.length() > 100 || title.codePoints().anyMatch(Character::isISOControl))
            throw new DomainException("INVALID_SONG_FINALIZATION", "请确认歌名，最多 100 个字符。");
        String name = title.strip();
        tx.executeWithoutResult(status -> {
            lock(owner);
            var recording = media.get(owner, work, asset);
            if (recording.discoverTitleLocked())
                throw new DomainException("SONG_TITLE_LOCKED", "发布到广场后无法更改歌名。");
            if (recording.finalizedTitle() == null || !recording.finalizedTitle().equals(expectedTitle))
                throw new DomainException("SONG_FINALIZATION_CONFLICT", "歌名或版本已变化，请刷新后重试。");
            if (name.equals(expectedTitle)) return;
            int updated = db.update("""
                    UPDATE media_asset SET finalized_title=?
                    WHERE id=? AND work_id=? AND discover_title_locked=FALSE
                      AND NOT EXISTS (SELECT 1 FROM media_asset_annotation WHERE asset_id=? AND deleted_at IS NOT NULL)
                    """, name, asset, work, asset);
            if (updated != 1)
                throw new DomainException("SONG_FINALIZATION_CONFLICT", "歌名或版本已变化，请刷新后重试。");
            db.update("""
                    UPDATE artist_song_release SET title=?,version=version+1
                    WHERE creator_id=? AND work_id=? AND asset_id=? AND discover_published_at IS NULL
                    """, name, owner, work, asset);
        });
        return media.get(owner, work, asset);
    }

    public MediaApi.Asset finalizePrivately(String owner, String work, String asset, int version, long workVersion, String title) {
        return tx.execute(status -> {
            lock(owner);
            var recording = media.finalizeVersion(owner, work, asset, version, workVersion, title);
            db.query("""
                    SELECT id,state,payload FROM task_event_outbox WHERE topic=? AND event_key LIKE ? AND state IN (?,?)
                    """, entry(), TOPIC, key(owner, work, "%"), WAITING, READY).stream()
                    .filter(entry -> asset.equals(entry.intent().asset()))
                    .forEach(entry -> setState(entry.id(), CANCELLED));
            return recording;
        });
    }

    public Result confirm(String owner, String work, String asset, int version, long workVersion,
            String title, Confirmation confirmation) {
        artists.reviewPublicationName(owner, work, asset, confirmation.stageName());
        var finalized = tx.execute(status -> {
            lock(owner);
            if (!artists.hasAccount(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先登录音乐账号。");
            var prior = request(owner, work, confirmation.requestId());
            if (prior.isPresent()) {
                var recorded = media.get(owner, work, asset);
                if (!prior.get().intent().asset().equals(asset) || !prior.get().intent().confirmation().equals(confirmation)
                        || !Objects.equals(recorded.versionNumber(), version) || !Objects.equals(recorded.finalizedTitle(), title.strip()))
                    throw new DomainException("SONG_PUBLICATION_CONFLICT", "发布请求已变化，请刷新后重新确认。");
                return recorded;
            }
            var release = artists.selection(owner, work);
            if (!matches(release, confirmation))
                throw new DomainException("ARTIST_RELEASE_CHANGED", "广场展示的版本已变化，请核对后再次确认。");
            if (!release.profileReady() && (confirmation.stageName() == null || confirmation.stageName().isBlank()))
                throw new DomainException("INVALID_ARTIST_NAME", "请先填写艺名。");
            var recording = media.finalizeVersion(owner, work, asset, version, workVersion, title);
            var cover = covers.state(owner, work);
            var review = latestReview(owner, work);
            String next = review != null && java.util.Set.of("PENDING","PROCESSING").contains(review.state()) ? WAITING
                    : review != null && "REJECTED".equals(review.state()) ? REJECTED : READY;
            var intent = new Intent(asset, confirmation, WAITING.equals(next) ? review.id() : null,
                    cover.version(), cover.currentCoverId());
            cancelOutstanding(db, owner, work);
            db.update("""
                    INSERT INTO task_event_outbox(id,topic,event_key,payload,state,next_attempt_at,created_at)
                    VALUES(?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """, confirmation.requestId(), TOPIC, key(owner, work, confirmation.requestId()), json.writeValueAsString(intent), next);
            return recording;
        });
        attempt(new Job(confirmation.requestId(), owner, work));
        return new Result(finalized, artists.selection(owner, work), status(owner, work));
    }

    public Status status(String owner, String work) {
        return db.query("""
                SELECT e.id,e.state,e.payload FROM task_event_outbox e JOIN music_work w ON w.id=?
                WHERE w.owner_id=? AND w.deleted_at IS NULL AND e.topic=? AND e.event_key LIKE ?
                AND e.state NOT IN ('CANCELLED','SENT') ORDER BY e.created_at DESC,e.id DESC LIMIT 1
                """, entry(), work, owner, TOPIC, key(owner, work, "%"))
                .stream().findFirst().map(e -> new Status(e.id(), e.intent().asset(), e.state())).orElse(null);
    }

    public void cancel(String owner, String work, String id) {
        tx.executeWithoutResult(status -> {
            lock(owner);
            if (db.queryForList("SELECT id FROM music_work WHERE id=? AND owner_id=? AND deleted_at IS NULL", work, owner).isEmpty())
                return;
            db.update("UPDATE task_event_outbox SET state=? WHERE topic=? AND event_key=? AND state IN (?,?)",
                    CANCELLED, TOPIC, key(owner, work, id), WAITING, READY);
        });
    }

    static void cancelOutstanding(JdbcTemplate db, String owner, String work) {
        if (work != null && work.length() != 36) return;
        String scope = work == null ? owner + ":%" : key(owner, work, "%");
        db.update("UPDATE task_event_outbox SET state=? WHERE topic=? AND event_key LIKE ? AND state NOT IN ('CANCELLED','SENT')",
                CANCELLED, TOPIC, scope);
    }

    static void requireCoverReady(JdbcTemplate db, String owner, String work) {
        if (!db.queryForList("SELECT id FROM task_event_outbox WHERE topic=? AND event_key LIKE ? AND state=?",
                TOPIC, key(owner, work, "%"), WAITING).isEmpty())
            throw new DomainException("IMAGE_REVIEW_PENDING", "封面正在审核，审核通过后再发布。");
    }

    // Cover upload and review call these while holding the same creator lock as publication.
    public void coverSuperseded(String owner, String work) {
        db.update("UPDATE task_event_outbox SET state=? WHERE topic=? AND event_key LIKE ? AND state=?",
                COVER_CHANGED, TOPIC, key(owner, work, "%"), WAITING);
    }

    public Optional<String> resolveCover(String owner, String work, String review, String approvedCover) {
        var waiting = db.query("""
                SELECT id,state,payload FROM task_event_outbox WHERE topic=? AND event_key LIKE ? AND state=?
                """, entry(), TOPIC, key(owner, work, "%"), WAITING).stream()
                .filter(e -> review.equals(e.intent().review())).findFirst();
        waiting.ifPresent(e -> {
            var intent = e.intent();
            var updated = new Intent(intent.asset(), intent.confirmation(), review, intent.coverVersion(), approvedCover);
            db.update("UPDATE task_event_outbox SET state=?,payload=?,next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",
                    approvedCover == null ? REJECTED : READY, json.writeValueAsString(updated), e.id());
        });
        return waiting.map(Entry::id);
    }

    public void afterCoverApproval(String owner, String work, String id) {
        attempt(new Job(id, owner, work));
    }

    void processReady() {
        List<Job> jobs = db.query("""
                SELECT id,event_key FROM task_event_outbox WHERE topic=? AND state=? AND next_attempt_at<=CURRENT_TIMESTAMP
                ORDER BY next_attempt_at,id LIMIT 16
                """, (row, index) -> {
            var key = row.getString(2).split(":");
            return new Job(row.getString(1), key[0], key[1]);
        }, TOPIC, READY);
        jobs.forEach(this::attempt);
    }

    private void attempt(Job job) {
        try {
            tx.executeWithoutResult(status -> publish(job));
        } catch (RuntimeException error) {
            String state = FAILED;
            boolean retry = true;
            if (error instanceof DomainException domain) {
                state = "COVER_VERSION_CONFLICT".equals(domain.code()) ? COVER_CHANGED : FAILED;
                retry = "MEDIA_STORAGE_UNAVAILABLE".equals(domain.code());
            } else if (error instanceof ResponseStatusException response) {
                retry = response.getStatusCode().is5xxServerError();
            }
            db.update("""
                    UPDATE task_event_outbox SET
                        state=CASE WHEN ? AND attempts+1<? THEN ? ELSE ? END,
                        next_attempt_at=TIMESTAMPADD(SECOND,15*(attempts+1),CURRENT_TIMESTAMP),
                        attempts=attempts+1,last_error='PUBLICATION_FAILED'
                    WHERE topic=? AND id=? AND state=? AND next_attempt_at<=CURRENT_TIMESTAMP
                    """, retry, MAX_ATTEMPTS, READY, state, TOPIC, job.id(), READY);
            LOG.log(System.Logger.Level.WARNING, "Finalized song could not be published for event {0}: {1}", job.id(), error.getClass().getSimpleName());
        }
    }

    private void publish(Job job) {
        lock(job.owner());
        var entry = db.query("""
                SELECT id,state,payload FROM task_event_outbox
                WHERE topic=? AND event_key=? AND state=? AND next_attempt_at<=CURRENT_TIMESTAMP
                """, entry(), TOPIC, key(job.owner(), job.work(), job.id()), READY).stream().findFirst();
        if (entry.isEmpty()) return;
        var intent = entry.get().intent();
        if (!artists.hasAccount(job.owner()) || !matches(artists.selection(job.owner(), job.work()), intent.confirmation())) {
            setState(job.id(), CHANGED);
            return;
        }
        var current = covers.state(job.owner(), job.work());
        if (current.version() != intent.coverVersion()
                || intent.review() != null && !Objects.equals(latestReview(job.owner(), job.work()), new Review(intent.review(), "APPROVED"))) {
            setState(job.id(), COVER_CHANGED);
            return;
        }
        if (intent.review() != null) covers.select(job.owner(), job.work(), intent.cover(), intent.coverVersion());
        var asset = media.get(job.owner(), job.work(), intent.asset());
        artists.publishConfirmedVersion(job.owner(), job.work(), asset.id(), intent.cover(),
                asset.finalizedTitle(), intent.confirmation().stageName());
        db.update("UPDATE task_event_outbox SET state=?,published_at=CURRENT_TIMESTAMP,last_error=NULL WHERE id=?", SENT, job.id());
    }

    private Review latestReview(String owner, String work) {
        if (!moderationEnabled) return null;
        return db.query("""
                SELECT id,status FROM image_moderation WHERE creator_id=? AND target_id=? AND kind='SONG_COVER' AND generated_candidate=FALSE
                ORDER BY queue_position DESC LIMIT 1
                """, (row, index) -> new Review(row.getString(1), row.getString(2)), owner, work).stream().findFirst().orElse(null);
    }

    private Optional<Entry> request(String owner, String work, String id) {
        return db.query("SELECT id,state,payload FROM task_event_outbox WHERE topic=? AND event_key=?",
                entry(), TOPIC, key(owner, work, id)).stream().findFirst();
    }

    private RowMapper<Entry> entry() {
        return (row, index) -> new Entry(row.getString(1), row.getString(2), json.readValue(row.getString(3), Intent.class));
    }

    private void setState(String id, String state) {
        db.update("UPDATE task_event_outbox SET state=? WHERE id=?", state, id);
    }

    private void lock(String owner) {
        db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, owner);
    }

    private static String key(String owner, String work, String id) { return owner + ":" + work + ":" + id; }

    private static boolean matches(ReleaseSelection selection, Confirmation confirmation) {
        Release current = selection.published() && selection.song() != null && selection.song().onDiscover() ? selection.song() : null;
        return current == null ? confirmation.previousAssetId() == null && confirmation.previousReleaseVersion() == null
                : current.assetId().equals(confirmation.previousAssetId()) && Objects.equals(current.version(), confirmation.previousReleaseVersion());
    }
}
