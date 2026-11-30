package com.qingfeng.music.server.sharing;

import com.qingfeng.music.cover.api.SharedCoverAccess;
import com.qingfeng.music.media.api.MediaApi;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class SongShareVideos {
    public record Song(String title, String artist, String cover) {}
    public record Status(String id, String state) {}
    private static final Duration RETAIN_JOB = Duration.ofMinutes(5);
    private static final int RECENT_JOBS_LIMIT = 96;
    private static final String TEMPLATE = "sound-cover-v1";
    private enum State { PENDING, READY, FAILED, MISSING }

    private static final class Job {
        final Instant created = Instant.now();
        volatile State state = State.PENDING;
    }

    private final SongShareVideoStore store;
    private final SongShareVideoRenderer renderer;
    private final MediaApi media;
    private final SharedCoverAccess covers;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                var thread = new Thread(task, "song-share-video");
                thread.setDaemon(true);
                return thread;
            });

    public SongShareVideos(SongShareVideoStore store, MediaApi media, SharedCoverAccess covers, String ffmpeg) {
        this.store = store;
        this.renderer = new SongShareVideoRenderer(ffmpeg);
        this.media = media;
        this.covers = covers;
    }

    public synchronized Status submit(String owner, String work, MediaApi.Asset asset, Song song, int startMillis) {
        var title = display(song.title(), 100, "Cheerful Music");
        var artist = display(song.artist(), 100, "Cheerful Music");
        var id = hash(TEMPLATE, asset.sha256(), title, artist, song.cover(), Integer.toString(startMillis));
        var key = key(owner, work, asset.id(), id);

        var cutoff = Instant.now().minus(RETAIN_JOB);
        jobs.entrySet().removeIf(entry -> entry.getValue().state != State.PENDING
                && (jobs.size() >= RECENT_JOBS_LIMIT || entry.getValue().created.isBefore(cutoff)));
        var previous = jobs.get(key);
        if (previous != null && previous.state != State.FAILED) return new Status(id, previous.state.name());

        var job = new Job();
        jobs.put(key, job);
        try {
            executor.execute(() -> render(job, key, owner, work, asset.id(), song.cover(), title, artist, startMillis));
        } catch (RejectedExecutionException full) {
            jobs.remove(key, job);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Share video queue is full");
        }
        return new Status(id, job.state.name());
    }

    public Status status(String owner, String work, String asset, String id) {
        var key = key(owner, work, asset, id);
        var job = jobs.get(key);
        var state = job != null ? job.state : store.ready(key) ? State.READY : State.MISSING;
        return new Status(id, state.name());
    }

    public MediaApi.Content open(String owner, String work, String asset, String id, boolean audio) throws IOException {
        return store.file(key(owner, work, asset, id), audio);
    }

    private void render(Job job, String key, String owner, String work, String asset, String cover,
                        String title, String artist, int startMillis) {
        Path directory = null;
        try {
            if (!store.ready(key)) {
                var audio = media.open(owner, work, asset);
                var artwork = cover == null ? null : covers.content(work, cover);
                directory = store.temporary();
                renderer.render(directory, audio, artwork, title, artist, startMillis);
                store.save(key, directory.resolve("video.mp4"), directory.resolve("audio.m4a"));
            }
            job.state = State.READY;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            job.state = State.FAILED;
        } catch (IOException | RuntimeException failed) {
            job.state = State.FAILED;
            LoggerFactory.getLogger(SongShareVideos.class).warn("song_share_video_failed ({})", failed.getClass().getSimpleName());
        } finally {
            if (directory != null) clean(directory);
        }
    }

    private static void clean(Path directory) {
        try {
            java.util.List<Path> files;
            try (var entries = Files.list(directory)) {
                files = entries.toList();
            }
            for (Path entry : files) Files.deleteIfExists(entry);
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            LoggerFactory.getLogger(SongShareVideos.class).warn("song_share_video_temp_cleanup_failed");
        }
    }

    private static String display(String text, int limit, String fallback) {
        if (text == null) return fallback;
        var clean = text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Z}]+", " ").strip();
        if (clean.isEmpty()) return fallback;
        return clean.substring(0, clean.offsetByCodePoints(0, Math.min(limit, clean.codePointCount(0, clean.length()))));
    }

    private static String key(String owner, String work, String asset, String id) {
        if (!id.matches("[a-f0-9]{64}")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return hash(owner, work, asset) + "/" + id;
    }

    private static String hash(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                if (field != null) digest.update(field.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @PreDestroy void stop() { executor.shutdownNow(); }
}