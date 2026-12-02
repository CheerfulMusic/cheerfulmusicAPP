package com.qingfeng.music.server.operations;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.server.web.MediaCdnSigner;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.multipart.MultipartFile;

final class EditorialUploads {
    private static final int MAX_AUDIO_MB = 80;
    private static final long MAX_AUDIO_BYTES = MAX_AUDIO_MB * 1024L * 1024;
    private static final int PAGE_SIZE = 30;
    private static final String COLUMNS = "id,title,artist,lyrics,storage_key,uploaded_by,uploaded_at,";
    private static final RowMapper<Song> MAPPER = (result, row) -> new Song(
            UUID.fromString(result.getString("id")), result.getString("title"), result.getString("artist"),
            result.getString("lyrics"), result.getString("storage_key"), result.getString("uploaded_by"),
            result.getTimestamp("uploaded_at").toInstant(), result.getString("cover_key"), result.getLong("media_revision"));
    private static final System.Logger LOG = System.getLogger(EditorialUploads.class.getName());
    private final JdbcTemplate jdbc;
    private final MediaFileStore files;
    private final MediaCdnSigner cdn;
    private final CoverFileStore covers;
    private volatile Boolean libraryReady;
    private final Path staging;
    private final String ffmpeg;

    static final class Failure extends RuntimeException {
        final int status;
        private Failure(int status, String message) { super(message); this.status = status; }
        static Failure bad(String message) { return new Failure(422, message); }
        static Failure unavailable(String message) { return new Failure(503, message); }
        static Failure notFound() { return new Failure(404, "找不到这首运营素材"); }
        static Failure conflict() { return new Failure(409, "素材已被更新，请重新读取后再保存"); }
    }

    EditorialUploads(JdbcTemplate jdbc, MediaFileStore files, CoverFileStore covers, MediaCdnSigner cdn,
                     Path staging, String ffmpeg) {
        this.jdbc = jdbc;
        this.files = files;
        this.covers = covers;
        this.cdn = cdn;
        this.staging = staging.toAbsolutePath();
        this.ffmpeg = ffmpeg;
    }

    record Song(UUID id, String title, String artist, String lyrics, String storageKey, String uploader,
                Instant uploadedAt, String coverKey, long revision) {
        EditorialCatalog.Track track() {
            var ref = new EditorialCatalog.TrackRef(EditorialCatalog.Source.UPLOADED, id.toString(), 0);
            return new EditorialCatalog.Track(ref, title, artist, "/api/public/editorial/uploads/" + id + "/audio",
                    coverKey == null ? "/media/brand-cover-light.svg" : "/api/public/editorial/uploads/" + id + "/cover?v=" + revision,
                    null, coverKey == null ? null : Long.toString(revision), null, lyrics);
        }
    }

    static EditorialCatalog.Track forAdmin(EditorialCatalog.Track track) {
        if (track.ref().source() != EditorialCatalog.Source.UPLOADED) return track;
        var path = "/api/admin/catalog/uploads/" + track.ref().id();
        var cover = track.coverVersion() == null ? track.cover() : path + "/cover?v=" + track.coverVersion();
        return new EditorialCatalog.Track(track.ref(), track.title(), track.artist(), path + "/audio", cover,
                track.artistId(), track.coverVersion(), track.genre(), track.lyrics());
    }

    private boolean libraryAvailable() {
        if (libraryReady == null) {
            try {
                jdbc.queryForList("SELECT cover_key,media_revision FROM ops_uploaded_track WHERE 1=0");
                libraryReady = true;
            } catch (BadSqlGrammarException missingColumns) {
                // The existing upload and playback paths also run against databases still on V5.
                libraryReady = false;
            }
        }
        return libraryReady;
    }

    private String select() {
        return "SELECT " + COLUMNS + (libraryAvailable() ? "cover_key,media_revision"
                : "NULL AS cover_key,0 AS media_revision") + " FROM ops_uploaded_track";
    }

    Optional<Song> find(String id) {
        return jdbc.query(select() + " WHERE id=?", MAPPER, id).stream().findFirst();
    }

    Song require(UUID id) {
        return find(id.toString()).orElseThrow(Failure::notFound);
    }

    List<EditorialCatalog.Track> search(String keyword) {
        return searchSongs(keyword, 60, 0).stream().map(Song::track).toList();
    }

    record LibraryPage(List<EditorialCatalog.Track> tracks, boolean hasMore, boolean editable) {}

    LibraryPage library(String keyword, int page) {
        var rows = searchSongs(keyword.strip().toLowerCase(Locale.ROOT), PAGE_SIZE + 1, page * PAGE_SIZE);
        return new LibraryPage(rows.stream().limit(PAGE_SIZE).map(Song::track).map(EditorialUploads::forAdmin).toList(),
                rows.size() > PAGE_SIZE, libraryAvailable());
    }

    private List<Song> searchSongs(String keyword, int limit, int offset) {
        var pattern = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        return jdbc.query(select() + " WHERE LOWER(title) LIKE ? ESCAPE '!' OR LOWER(artist) LIKE ? ESCAPE '!'"
                        + " ORDER BY uploaded_at DESC,id DESC LIMIT ? OFFSET ?", MAPPER, pattern, pattern, limit, offset);
    }

    Optional<URI> cover(UUID id) {
        return find(id.toString()).map(Song::coverKey).flatMap(cdn::cover);
    }

    enum OssState { AVAILABLE, MISSING, NOT_CONFIGURED, UNAVAILABLE }
    enum CdnState { SIGNABLE, NOT_CONFIGURED, INVALID_PATH }
    record AssetStatus(OssState oss, CdnState cdn) {}
    record StorageStatus(AssetStatus audio, AssetStatus cover, Instant checkedAt) {}

    StorageStatus storage(UUID id) {
        var song = require(id);
        var audio = new AssetStatus(audioStorage(song), signing(cdn.audio(song.storageKey())));
        var cover = song.coverKey() == null ? null
                : new AssetStatus(coverStorage(song), signing(cdn.cover(song.coverKey())));
        return new StorageStatus(audio, cover, Instant.now());
    }

    private OssState audioStorage(Song song) {
        if (!files.ossAvailable()) return OssState.NOT_CONFIGURED;
        try {
            return files.exists(song.storageKey()) ? OssState.AVAILABLE : OssState.MISSING;
        } catch (RuntimeException unavailable) {
            return OssState.UNAVAILABLE;
        }
    }

    private OssState coverStorage(Song song) {
        try {
            return covers.existsOnOss(song.coverKey()) ? OssState.AVAILABLE : OssState.MISSING;
        } catch (IOException | RuntimeException unavailable) {
            return OssState.UNAVAILABLE;
        }
    }

    private CdnState signing(Optional<URI> url) {
        if (!cdn.enabled()) return CdnState.NOT_CONFIGURED;
        return url.isPresent() ? CdnState.SIGNABLE : CdnState.INVALID_PATH;
    }

    Song update(UUID id, long expectedRevision, String lyrics, MultipartFile cover) {
        if (!libraryAvailable()) throw Failure.unavailable("请先同步歌曲素材库表结构，再重启后端");
        var before = require(id);
        if (before.revision() != expectedRevision) throw Failure.conflict();
        var text = normalizedLyrics(lyrics);
        if (cover == null && before.lyrics().equals(text)) return before;
        String newKey = cover == null ? before.coverKey() : saveCover(cover);
        var next = new Song(id, before.title(), before.artist(), text, before.storageKey(), before.uploader(),
                before.uploadedAt(), newKey, expectedRevision + 1);
        int changed;
        try {
            changed = jdbc.update("""
                    UPDATE ops_uploaded_track SET lyrics=?,cover_key=?,media_revision=?
                    WHERE id=? AND media_revision=?
                    """, text, newKey, next.revision(), id.toString(), expectedRevision);
        } catch (DataAccessException uncertain) {
            var actual = find(id.toString()).orElse(null);
            if (actual == null || !java.util.Objects.equals(actual.coverKey(), newKey)) {
                if (cover != null) discardCover(newKey);
            } else if (next.revision() == actual.revision() && text.equals(actual.lyrics())) {
                if (cover != null) discardCover(before.coverKey());
                return actual;
            }
            throw uncertain;
        }
        if (changed != 1) {
            if (cover != null) discardCover(newKey);
            throw Failure.conflict();
        }
        if (cover != null) discardCover(before.coverKey());
        return next;
    }

    private String saveCover(MultipartFile cover) {
        if (cover.isEmpty() || cover.getSize() > 5L * 1024 * 1024)
            throw Failure.bad("请选择 5 MB 以内的 JPG 或 PNG 封面");
        if (!cdn.enabled()) throw Failure.unavailable("封面上传需要配置 OSS 和媒体 CDN");
        String key;
        try (var input = cover.getInputStream()) {
            key = covers.saveToOss(input).key();
        } catch (DomainException invalid) {
            if ("INVALID_COVER_IMAGE".equals(invalid.code())) throw Failure.bad(invalid.getMessage());
            throw Failure.unavailable("封面未保存到 OSS，请稍后重试");
        } catch (IOException | RuntimeException unavailable) {
            throw Failure.unavailable("封面未保存到 OSS，请稍后重试");
        }
        if (cdn.cover(key).isEmpty()) {
            discardCover(key);
            throw Failure.unavailable("封面存储路径与媒体 CDN 配置不匹配");
        }
        return key;
    }

    private void discardCover(String key) {
        if (key == null) return;
        try { covers.discard(key); }
        catch (IOException | RuntimeException cleanup) { LOG.log(System.Logger.Level.WARNING, "editorial_cover_cleanup_failed"); }
    }

    Optional<URI> playback(UUID id) {
        return find(id.toString()).map(Song::storageKey).flatMap(cdn::audio);
    }

    Song upload(UUID id, String actor, String title, String artist, String lyrics, MultipartFile file) throws IOException {
        title = text(title, 120, "请输入 120 字以内的歌名");
        artist = text(artist, 120, "请输入 120 字以内的艺人名称");
        lyrics = normalizedLyrics(lyrics);
        String name = file.getOriginalFilename();
        String extension = name == null || !name.contains(".") ? "" : name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!List.of("mp3", "mp4", "wav").contains(extension) || file.isEmpty() || file.getSize() > MAX_AUDIO_BYTES)
            throw Failure.bad("请选择 " + MAX_AUDIO_MB + " MB 以内的 MP3、MP4 或 WAV 文件");
        if (!files.ossAvailable() || !cdn.enabled())
            throw Failure.unavailable("歌曲上传需要配置 OSS 和媒体 CDN");
        var existing = find(id.toString());
        if (existing.isPresent()) return existingUpload(existing.get(), actor);
        var saved = store(file, extension);
        if (cdn.audio(saved.key()).isEmpty()) {
            discard(saved.key());
            throw Failure.unavailable("音频存储路径与媒体 CDN 配置不匹配");
        }
        var song = new Song(id, title, artist, lyrics, saved.key(), actor, Instant.now(), null, 0);
        try {
            jdbc.update("""
                    INSERT INTO ops_uploaded_track (id,title,artist,lyrics,storage_key,uploaded_by,uploaded_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id.toString(), title, artist, lyrics, saved.key(), actor, Timestamp.from(song.uploadedAt()));
            return song;
        } catch (DataAccessException failure) {
            Optional<Song> persisted;
            try { persisted = find(id.toString()); }
            catch (DataAccessException unavailable) {
                if (failure != unavailable) failure.addSuppressed(unavailable);
                throw failure;
            }
            if (persisted.isPresent()) {
                var winner=persisted.get();
                if (!winner.storageKey().equals(saved.key())) discard(saved.key());
                return existingUpload(winner,actor);
            }
            // A lost acknowledgement can precede commit visibility. A constraint rejection is definitive.
            if (failure instanceof DataIntegrityViolationException) discard(saved.key());
            throw failure;
        }
    }

    private MediaFileStore.Saved store(MultipartFile file, String extension) throws IOException {
        try {
            if (!extension.equals("mp4")) {
                try (var input = file.getInputStream()) { return files.saveImportedToOss(input, MAX_AUDIO_BYTES); }
            }
            Files.createDirectories(staging);
            Path source = Files.createTempFile(staging, "editorial-", ".mp4");
            try {
                Path output = Files.createTempFile(staging, "editorial-", ".mp3");
                try {
                    file.transferTo(source);
                    extractAudio(source, output);
                    try (var input = Files.newInputStream(output)) { return files.saveImportedToOss(input, MAX_AUDIO_BYTES); }
                } finally { Files.deleteIfExists(output); }
            } finally { Files.deleteIfExists(source); }
        } catch (DomainException invalid) {
            if (!"INVALID_AUDIO".equals(invalid.code())) throw invalid;
            throw Failure.bad(invalid.getMessage());
        } catch (MediaFileStore.UploadFailure failure) {
            throw Failure.unavailable("音频未保存到 OSS，请稍后重试");
        }
    }

    private void extractAudio(Path source, Path output) throws IOException {
        Process process;
        try {
            process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-xerror", "-y",
                    "-protocol_whitelist", "file", "-f", "mov", "-i", source.toString(),
                    "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-c:a", "libmp3lame", "-q:a", "2",
                    "-fs", Long.toString(MAX_AUDIO_BYTES + 1), "-f", "mp3", output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException missing) {
            throw Failure.unavailable("MP4 音轨提取暂不可用，请确认已配置 FFmpeg");
        }
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(output) <= 128)
                throw Failure.bad("MP4 没有可用音轨或文件已损坏");
            if (Files.size(output) > MAX_AUDIO_BYTES) throw Failure.bad("提取后的音频超过 " + MAX_AUDIO_MB + " MB");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("MP4 audio extraction interrupted", interrupted);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static Song existingUpload(Song song, String actor) {
        if (!song.uploader().equals(actor)) throw Failure.bad("上传编号已被使用，请重新选择文件");
        return song;
    }

    private static String normalizedLyrics(String value) {
        var lyrics = value.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (lyrics.length() > 10_000 || lyrics.indexOf('\0') >= 0)
            throw Failure.bad("歌词最多 10000 字，请使用纯文本");
        return lyrics;
    }

    private static String text(String value, int limit, String message) {
        var trimmed = value.strip();
        if (trimmed.isEmpty() || trimmed.length() > limit || trimmed.chars().anyMatch(Character::isISOControl))
            throw Failure.bad(message);
        return trimmed;
    }

    private void discard(String key) {
        try { files.discard(key); }
        catch (IOException | RuntimeException cleanup) { LOG.log(System.Logger.Level.WARNING, "editorial_audio_cleanup_failed"); }
    }
}
