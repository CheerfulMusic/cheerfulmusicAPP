package com.qingfeng.music.server.sharing;

import com.qingfeng.music.cover.api.SharedCoverAccess;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.media.api.MediaApi;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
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
    public record Song(String title, String artist, String cover, String publicId, String shortCode) {}
    public record Status(String id, String state, String phase) {
        public Status(String id,String state) { this(id,state,""); }
    }
    private static final Duration RETAIN_JOB = Duration.ofMinutes(5);
    private static final int RECENT_JOBS_LIMIT = 96;
    private static final String TEMPLATE = "sound-cover-v2";
    private enum State { PENDING, READY, FAILED, MISSING }

    private static final class Job {
        final Instant created = Instant.now();
        volatile State state = State.PENDING;
        volatile String phase = "prepare";
        SongShareVideoJobs.Claim claim;
    }

    public record RenderRequest(String owner, String work, String asset, Song song, String title,
                                String artist, String shareUrl, int startMillis, boolean full, byte[] png) {}
    private SongShareVideoJobs durable;
    private com.qingfeng.music.server.web.MediaCdnSigner cdn;
    public SongShareVideos withCdn(com.qingfeng.music.server.web.MediaCdnSigner signer) { this.cdn=signer; return this; }
    public java.util.Optional<URI> cdnUrl(String owner,String work,String asset,String id) {
        String key=key(owner,work,asset,id);
        return cdn!=null && store.ready(key) ? cdn.shareVideo(key) : java.util.Optional.empty();
    }
    private final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();
    private final java.util.concurrent.atomic.AtomicBoolean draining = new java.util.concurrent.atomic.AtomicBoolean();
    public SongShareVideos withJobs(SongShareVideoJobs jobs) { this.durable=jobs; return this; }
    private final SongShareVideoStore store;
    private final SongShareVideoRenderer renderer;
    private final MediaApi media;
    private final SharedCoverAccess covers;
    private final PublicSongRenderMedia publicMedia;
    private final URI publicOrigin;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                var thread = new Thread(task, "song-share-video");
                thread.setDaemon(true);
                return thread;
            });

    public SongShareVideos(SongShareVideoStore store, MediaApi media, SharedCoverAccess covers,
                           String ffmpeg, PublicSongRenderMedia publicMedia, String publicOrigin) {
        this.store = store;
        this.renderer = new SongShareVideoRenderer(ffmpeg);
        this.media = media;
        this.covers = covers;
        this.publicMedia = publicMedia;
        this.publicOrigin = URI.create(publicOrigin);
    }

    public Status submit(String owner, String work, MediaApi.Asset asset, Song song, int startMillis) {
        return submit(owner, work, asset, song, startMillis, false);
    }

    public Status submit(String owner, String work, MediaApi.Asset asset, Song song, int startMillis, boolean full) {
        return submit(owner, work, asset, song, startMillis, full, null);
    }

    public Status submitCard(String owner, String work, MediaApi.Asset asset, Song song, int startMillis, byte[] png) throws IOException {
        SongShareVideoRenderer.checkCard(png);
        return submit(owner, work, asset, song, startMillis, false, png);
    }

    private synchronized Status submit(String owner, String work, MediaApi.Asset asset, Song song,
                                       int startMillis, boolean full, byte[] png) {
        var title = display(song.title(), 100, "Cheerful Music");
        var artist = display(song.artist(), 100, "Cheerful Music");
        String shareUrl = full || png != null ? null : listeningUrl(song);
        var id = videoId(asset, song, title, artist, startMillis, full, png, shareUrl);
        var key = key(owner, work, asset.id(), id);

        if (store.ready(key)) return new Status(id, "READY");
        if (durable != null) {
            durable.submit(key,json.writeValueAsString(new RenderRequest(owner,work,asset.id(),song,title,artist,
                    shareUrl,startMillis,full,png)));
            return new Status(id, publicState(durable.state(key)),durable.phase(key));
        }

        var cutoff = Instant.now().minus(RETAIN_JOB);
        jobs.entrySet().removeIf(entry -> entry.getValue().state != State.PENDING
                && (jobs.size() >= RECENT_JOBS_LIMIT || entry.getValue().created.isBefore(cutoff)));
        var previous = jobs.get(key);
        if (previous != null && previous.state != State.FAILED) return new Status(id, previous.state.name());

        var job = new Job();
        jobs.put(key, job);
        try {
            executor.execute(() -> render(job, key, owner, work, asset.id(), song, title, artist, shareUrl, startMillis, full, png));
        } catch (RejectedExecutionException queueFull) {
            jobs.remove(key, job);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Share video queue is full");
        }
        return new Status(id, job.state.name());
    }

    private static String videoId(MediaApi.Asset asset, Song song, String title, String artist, int startMillis,
                                  boolean full, byte[] png, String shareUrl) {
        if (full) return hash("youtube-full-v1", asset.sha256(), title, artist, song.cover(), "0");
        String start = Integer.toString(startMillis);
        if (png != null) return hash("share-card-video-v1", asset.sha256(), title, artist, start,
                HexFormat.of().formatHex(sha256().digest(png)));
        return hash(TEMPLATE, asset.sha256(), title, artist, song.cover(), start, shareUrl);
    }

    private String listeningUrl(Song song) {
        String code = song.shortCode();
        String path = code != null && code.matches("[A-Za-z0-9_-]{22}") && song.publicId().startsWith(code)
                ? "/s/" + code : "/song/" + song.publicId();
        return publicOrigin.resolve(path).toASCIIString();
    }

    public Status status(String owner, String work, String asset, String id) {
        var key = key(owner, work, asset, id);
        if (durable != null) {
            if (store.ready(key)) return new Status(id,"READY");
            return new Status(id,publicState(durable.state(key)),durable.phase(key));
        }
        var job = jobs.get(key);
        var state = job != null ? job.state : store.ready(key) ? State.READY : State.MISSING;
        return new Status(id, state.name());
    }

    private static String publicState(String state) { return "RUNNING".equals(state) ? "PENDING" : state; }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=1000)
    public void recover() {
        if (durable == null || !draining.compareAndSet(false,true)) return;
        try {
            executor.execute(() -> {
                try {
                    var claim = durable.claim();
                    if (claim == null) return;
                    RenderRequest request;
                    try { request=json.readValue(claim.payload(),RenderRequest.class); }
                    catch (RuntimeException invalid) { durable.finish(claim,false,"input"); return; }
                    var job=new Job();
                    job.claim=claim;
                    render(job,claim.key(),request.owner(),request.work(),request.asset(),request.song(),
                            request.title(),request.artist(),request.shareUrl(),request.startMillis(),request.full(),request.png());
                    durable.finish(claim,job.state==State.READY,job.phase);
                } catch (RuntimeException failed) {
                    LoggerFactory.getLogger(getClass()).warn("share_video_worker_failed",ShareVideoDiagnostics.safe(failed));
                } finally { draining.set(false); }
            });
        } catch (RejectedExecutionException stopped) { draining.set(false); }
    }

    public MediaApi.Content open(String owner, String work, String asset, String id, boolean audio) throws IOException {
        return store.file(key(owner, work, asset, id), audio);
    }

    private void phase(Job job,String phase) {
        job.phase=phase;
        if (durable!=null && job.claim!=null) durable.phase(job.claim,phase);
    }

    private void render(Job job, String key, String owner, String work, String asset, Song song,
                        String title, String artist, String shareUrl, int startMillis, boolean full, byte[] png) {
        Path directory = null;
        long started=System.nanoTime();
        long phaseStarted=started;
        try {
            if (!store.ready(key)) {
                directory = store.temporary();
                // The local main-database profile does not mount the live media volume.
                phase(job,"download");
                phaseStarted=System.nanoTime();
                var audio = publicMedia == null ? media.open(owner, work, asset) : publicMedia.audio(song.publicId(), directory);
                audio=SongShareVideoRenderer.materialize(directory,audio);
                LoggerFactory.getLogger(getClass()).info("share_video_stage key={} phase={} elapsedMs={} bytes={}",
                        key,job.phase,(System.nanoTime()-phaseStarted)/1_000_000,audio.size());
                phase(job,"encode");
                phaseStarted=System.nanoTime();
                if (png == null) {
                    renderer.render(directory, audio, artwork(work, song, directory), title, artist, shareUrl, startMillis, full);
                } else {
                    renderer.renderCard(directory, audio, png, title, artist, startMillis);
                }
                LoggerFactory.getLogger(getClass()).info("share_video_stage key={} phase={} elapsedMs={}",
                        key,job.phase,(System.nanoTime()-phaseStarted)/1_000_000);
                phase(job,"upload");
                phaseStarted=System.nanoTime();
                store.save(key, directory.resolve("video.mp4"), directory.resolve("audio.m4a"));
            }
            job.state = State.READY;
            LoggerFactory.getLogger(getClass()).info("share_video_ready key={} elapsedMs={}",key,(System.nanoTime()-started)/1_000_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            job.state = State.FAILED;
        } catch (IOException | RuntimeException failed) {
            job.state = State.FAILED;
            var reason = failed instanceof DomainException domain ? domain.code() : failed.getClass().getSimpleName();
            LoggerFactory.getLogger(SongShareVideos.class).warn(
                    "song_share_video_failed key={} phase={} elapsedMs={} reason={}", key,job.phase,
                    (System.nanoTime()-started)/1_000_000,reason,ShareVideoDiagnostics.safe(failed));
        } finally {
            if (directory != null) clean(directory);
        }
    }

    private MediaApi.Content artwork(String work, Song song, Path directory) {
        if (song.cover() == null) return null;
        if (publicMedia == null) return covers.content(work, song.cover());
        try {
            return publicMedia.cover(song.publicId(), directory);
        } catch (IOException unavailable) {
            return null;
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
        var digest = sha256();
        for (String field : fields) {
            if (field != null) digest.update(field.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @PreDestroy void stop() { executor.shutdownNow(); }
}
