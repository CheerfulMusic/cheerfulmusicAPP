package com.qingfeng.music.server.operations;

import com.qingfeng.music.common.exception.DomainException;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.multipart.MultipartFile;

final class EditorialUploads {
    static final long MAX_AUDIO_BYTES = 20L * 1024 * 1024;
    private static final String COLUMNS = "id,title,artist,lyrics,storage_key,uploaded_by FROM ops_uploaded_track";
    private static final RowMapper<Song> MAPPER = (result, row) -> new Song(
            UUID.fromString(result.getString("id")), result.getString("title"), result.getString("artist"),
            result.getString("lyrics"), result.getString("storage_key"), result.getString("uploaded_by"));
    private static final System.Logger LOG = System.getLogger(EditorialUploads.class.getName());
    private final JdbcTemplate jdbc;
    private final MediaFileStore files;
    private final MediaCdnSigner cdn;
    private final Path staging;
    private final String ffmpeg;

    static final class Failure extends RuntimeException {
        final int status;
        private Failure(int status, String message) { super(message); this.status = status; }
        static Failure bad(String message) { return new Failure(422, message); }
        static Failure unavailable(String message) { return new Failure(503, message); }
    }

    EditorialUploads(JdbcTemplate jdbc, MediaFileStore files, MediaCdnSigner cdn, Path staging, String ffmpeg) {
        this.jdbc = jdbc;
        this.files = files;
        this.cdn = cdn;
        this.staging = staging.toAbsolutePath();
        this.ffmpeg = ffmpeg;
    }

    record Song(UUID id, String title, String artist, String lyrics, String storageKey, String uploader) {
        EditorialCatalog.Track track() {
            var ref = new EditorialCatalog.TrackRef(EditorialCatalog.Source.UPLOADED, id.toString(), 0);
            return new EditorialCatalog.Track(ref, title, artist, "/api/public/editorial/uploads/" + id + "/audio",
                    "/media/brand-cover-light.svg", null, null, null, lyrics);
        }
    }

    static EditorialCatalog.Track forAdmin(EditorialCatalog.Track track) {
        if (track.ref().source() != EditorialCatalog.Source.UPLOADED) return track;
        return new EditorialCatalog.Track(track.ref(), track.title(), track.artist(),
                "/api/admin/catalog/uploads/" + track.ref().id() + "/audio", track.cover(),
                track.artistId(), track.coverVersion(), track.genre(), track.lyrics());
    }

    Optional<Song> find(String id) {
        return jdbc.query("SELECT " + COLUMNS + " WHERE id=?", MAPPER, id).stream().findFirst();
    }

    List<EditorialCatalog.Track> search(String keyword) {
        var pattern = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        return jdbc.query("SELECT " + COLUMNS
                        + " WHERE LOWER(title) LIKE ? ESCAPE '!' OR LOWER(artist) LIKE ? ESCAPE '!'"
                        + " ORDER BY uploaded_at DESC,id DESC LIMIT 60", MAPPER, pattern, pattern)
                .stream().map(Song::track).toList();
    }

    Optional<URI> playback(UUID id) {
        return find(id.toString()).map(Song::storageKey).flatMap(cdn::audio);
    }

    Song upload(UUID id, String actor, String title, String artist, String lyrics, MultipartFile file) throws IOException {
        title = text(title, 120, "请输入 120 字以内的歌名");
        artist = text(artist, 120, "请输入 120 字以内的艺人名称");
        lyrics = lyrics.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (lyrics.length() > 10_000 || lyrics.indexOf('\0') >= 0)
            throw Failure.bad("歌词最多 10000 字，请使用纯文本");
        String name = file.getOriginalFilename();
        String extension = name == null || !name.contains(".") ? "" : name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!List.of("mp3", "mp4", "wav").contains(extension) || file.isEmpty() || file.getSize() > MAX_AUDIO_BYTES)
            throw Failure.bad("请选择 20 MB 以内的 MP3、MP4 或 WAV 文件");
        if (!files.ossAvailable() || !cdn.enabled())
            throw Failure.unavailable("歌曲上传需要配置 OSS 和媒体 CDN");
        var existing = find(id.toString());
        if (existing.isPresent()) return existingUpload(existing.get(), actor);
        var saved = store(file, extension);
        if (cdn.audio(saved.key()).isEmpty()) {
            discard(saved.key());
            throw Failure.unavailable("音频存储路径与媒体 CDN 配置不匹配");
        }
        var song = new Song(id, title, artist, lyrics, saved.key(), actor);
        try {
            jdbc.update("""
                    INSERT INTO ops_uploaded_track (id,title,artist,lyrics,storage_key,uploaded_by,uploaded_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id.toString(), title, artist, lyrics, saved.key(), actor, Timestamp.from(Instant.now()));
            return song;
        } catch (DataAccessException failure) {
            // Resolve an uncertain insert before discarding an object that may be registered.
            var persisted = find(id.toString());
            if (persisted.isEmpty() || !persisted.get().storageKey().equals(saved.key())) discard(saved.key());
            if (persisted.isPresent()) return existingUpload(persisted.get(), actor);
            throw failure;
        }
    }

    private MediaFileStore.Saved store(MultipartFile file, String extension) throws IOException {
        try {
            if (!extension.equals("mp4")) {
                try (var input = file.getInputStream()) { return files.saveToOss(input); }
            }
            Files.createDirectories(staging);
            Path source = Files.createTempFile(staging, "editorial-", ".mp4");
            try {
                Path output = Files.createTempFile(staging, "editorial-", ".mp3");
                try {
                    file.transferTo(source);
                    extractAudio(source, output);
                    try (var input = Files.newInputStream(output)) { return files.saveToOss(input); }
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
                    "-fs", Long.toString(MAX_AUDIO_BYTES), "-f", "mp3", output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException missing) {
            throw Failure.unavailable("MP4 音轨提取暂不可用，请确认已配置 FFmpeg");
        }
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(output) <= 128)
                throw Failure.bad("MP4 没有可用音轨或文件已损坏");
            if (Files.size(output) >= MAX_AUDIO_BYTES) throw Failure.bad("提取后的音频超过 20 MB");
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
