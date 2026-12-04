package com.qingfeng.music.server.web;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.CannedAccessControlList;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.PutObjectRequest;
import com.qingfeng.music.media.api.MediaApi.Content;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Independent, immutable 30-second derivatives. Never falls back to the original for guests. */
public final class GuestAudioPreviews implements AutoCloseable {
    public static final String PREFIX = "qingfeng/listening-previews/v1/";
    private final Path root;
    private final String ffmpeg;
    private final OSS oss;
    private final String bucket;
    private final MediaCdnSigner cdn;
    private final ListeningCdnWarmup cdnWarmup;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> { var t = new Thread(task, "guest-audio-preview"); t.setDaemon(true); return t; });
    private final ConcurrentHashMap<String, CompletableFuture<Path>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> remoteReady = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedSize> sizes = new ConcurrentHashMap<>();
    private record CachedSize(long size, long until) {}

    public GuestAudioPreviews(Path root, String ffmpeg, OSS oss, String bucket, MediaCdnSigner cdn) {
        this(root, ffmpeg, oss, bucket, cdn, null);
    }
    public GuestAudioPreviews(Path root, String ffmpeg, OSS oss, String bucket, MediaCdnSigner cdn, ListeningCdnWarmup cdnWarmup) {
        this.root = root.toAbsolutePath().normalize(); this.ffmpeg = ffmpeg;
        this.oss = oss; this.bucket = bucket; this.cdn = cdn; this.cdnWarmup = cdnWarmup;
    }

    public Content storedAudio(String storageKey) {
        if (oss == null) throw unavailable();
        String key = cdn.audio(storageKey).orElseThrow(GuestAudioPreviews::unavailable).getPath().substring(1);
        long now = System.nanoTime();
        var cached = sizes.get(key);
        long size = cached != null && now < cached.until() ? cached.size() : oss.getObjectMetadata(bucket, key).getContentLength();
        if (cached == null || now >= cached.until()) {
            if (sizes.size() >= 512) sizes.clear();
            sizes.put(key, new CachedSize(size, now + TimeUnit.MINUTES.toNanos(1)));
        }
        return new Content(size, "audio/mpeg", "upload.mp3", new com.qingfeng.music.media.api.MediaApi.Source() {
            public java.io.InputStream open() { return openObject(key, false); }
            public java.io.InputStream openForPreview() { return openObject(key, true); }
        });
    }

    private java.io.InputStream openObject(String key, boolean preview) {
        var request = new com.aliyun.oss.model.GetObjectRequest(bucket, key);
        if (preview) request.setRange(0, -1);
        var object = preview ? oss.getObject(request) : oss.getObject(bucket, key);
        return new java.io.FilterInputStream(object.getObjectContent()) {
            private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
            @Override public void close() throws IOException {
                if (closed.compareAndSet(false, true)) { if (preview) object.forcedClose(); else object.close(); }
            }
        };
    }

    public ResponseEntity<Resource> response(String identity, Content original, String range) {
        String key = cacheKey(identity, original);
        // Every caller has already revalidated publication/share visibility, even for a cached clip.
        try {
            if (remoteReady(key))
                return AudioResponse.redirect(cdn.listeningPreview(key).orElseThrow());
            Path ready = root.resolve(key + ".mp3");
            if (!Files.isRegularFile(ready) || oss != null && cdn.enabled()) {
                var future = prepare(key, original);
                try { ready = future.get(12, TimeUnit.SECONDS); }
                finally { if (future.isDone()) pending.remove(key, future); }
            }
            if (oss != null && cdn.enabled()) {
                return AudioResponse.redirect(cdn.listeningPreview(key).orElseThrow());
            }
            final Path file = ready;
            var result = AudioResponse.clip(new Content(Files.size(file), "audio/mpeg", "preview.mp3", () -> Files.newInputStream(file)), range);
            return ResponseEntity.status(result.getStatusCode()).headers(result.getHeaders()).header("X-QF-Audio-Preview", "30").body(result.getBody());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw unavailable();
        } catch (Exception failed) { throw unavailable(); }
    }

    /** Enqueue only: audio registration and its transaction never wait for encoding or OSS. */
    public void warm(Content original) {
        String key = cacheKey("archived", original);
        prepare(key, original).thenAccept(ignored -> { if (cdnWarmup != null && oss != null) cdnWarmup.warm(key); });
    }

    private String cacheKey(String identity, Content original) {
        String stable = original.filename().matches("[0-9a-fA-F-]{36}\\.(?:mp3|wav)") ? original.filename() : identity;
        return digest(stable + ":" + original.size() + ":" + original.contentType());
    }

    private CompletableFuture<Path> prepare(String key, Content original) {
        var future = pending.computeIfAbsent(key, ignored -> {
            var job = new CompletableFuture<Path>();
            try {
                workers.execute(() -> {
                    try {
                        Path file = root.resolve(key + ".mp3");
                        if (remoteReady(key)) { job.complete(file); return; }
                        if (!Files.isRegularFile(file)) file = render(key, original);
                        if (oss != null && cdn.enabled()) upload(key, file);
                        job.complete(file);
                    } catch (Exception failed) {
                        System.getLogger(GuestAudioPreviews.class.getName()).log(System.Logger.Level.WARNING, "guest_preview_preparation_failed");
                        job.completeExceptionally(failed);
                    } finally { pending.remove(key, job); }
                });
            } catch (RejectedExecutionException full) { job.completeExceptionally(full); }
            return job;
        });
        if (future.isCompletedExceptionally()) pending.remove(key, future);
        return future;
    }

    private void upload(String key, Path ready) throws IOException {
        if (!oss.doesObjectExist(bucket, PREFIX + key + ".mp3")) {
            var metadata = new ObjectMetadata(); metadata.setContentType("audio/mpeg");
            metadata.setCacheControl("public, max-age=31536000, immutable");
            metadata.setContentLength(Files.size(ready)); metadata.setObjectAcl(CannedAccessControlList.Private);
            try (var input = Files.newInputStream(ready)) {
                oss.putObject(new PutObjectRequest(bucket, PREFIX + key + ".mp3", input, metadata));
            }
        }
        rememberReady(key);
    }

    private boolean remoteReady(String key) {
        if (oss == null || !cdn.enabled()) return false;
        var until = remoteReady.get(key);
        if (until != null && System.nanoTime() < until) return true;
        if (!oss.doesObjectExist(bucket, PREFIX + key + ".mp3")) return false;
        rememberReady(key); return true;
    }

    private void rememberReady(String key) {
        // Immutable clips only: publication/share access is still rechecked on every request.
        if (remoteReady.size() >= 512) remoteReady.clear();
        remoteReady.put(key, System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
    }

    private Path render(String key, Content original) throws Exception {
        if (original.size() <= 0 || original.size() > 160L * 1024 * 1024) throw new IOException("Invalid audio size");
        Files.createDirectories(root);
        Path directory = Files.createTempDirectory(root, "preparing-");
        Path output = directory.resolve("clip.mp3");
        Process process = null;
        java.io.InputStream source = null;
        Thread feeder = null;
        var readingFailure = new java.util.concurrent.atomic.AtomicReference<Exception>();
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            // Leave room for MP3 encoder padding so even decoders ignoring gapless metadata stay below 30s.
            // Pipe only as much input as the decoder needs. Large WAV originals must not delay first play.
            source = original.source().openForPreview();
            process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-y", "-i", "pipe:0",
                    "-t", "29.9", "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-ar", "44100",
                    "-ac", "2", "-c:a", "libmp3lame", "-b:a", "128k", output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            final var input = source;
            final var encoding = process;
            feeder = new Thread(() -> {
                try (var pipe = encoding.getOutputStream()) {
                    byte[] buffer = new byte[16 * 1024]; long total = 0;
                    while (!finished.get()) {
                        final int count;
                        try { count = input.read(buffer); }
                        catch (IOException failed) { if (!finished.get()) readingFailure.set(failed); break; }
                        if (count == -1) {
                            if (total != original.size()) readingFailure.set(new IOException("Incomplete audio"));
                            break;
                        }
                        if ((total += count) > original.size()) { readingFailure.set(new IOException("Oversized audio")); break; }
                        try { pipe.write(buffer, 0, count); }
                        catch (IOException decoderFinished) { break; }
                    }
                } catch (IOException failed) { /* The decoder closes its pipe after the bounded clip. */ }
            }, "guest-preview-input");
            feeder.setDaemon(true); feeder.start();
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0)
                throw new IOException("Audio preview failed");
            finished.set(true);
            if (readingFailure.get() != null) throw readingFailure.get();
            Path ready = root.resolve(key + ".mp3");
            Files.move(output, ready, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            prune(ready);
            return ready;
        } finally {
            finished.set(true);
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS); // Windows must release the output before deleting it.
            }
            if (source != null) try { source.close(); } catch (IOException ignored) { /* Release remote stream. */ }
            if (feeder != null) feeder.join(1000);
            Files.deleteIfExists(output); Files.deleteIfExists(directory);
        }
    }

    static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private synchronized void prune(Path keep) throws IOException {
        try (var entries = Files.list(root)) {
            var files = entries.filter(path -> path.toString().endsWith(".mp3")).sorted(java.util.Comparator.comparingLong(path -> path.toFile().lastModified())).toList();
            long total = 0;
            for (Path file : files) total += Files.size(file);
            for (Path file : files) {
                if (total <= 512L * 1024 * 1024) break;
                if (!file.equals(keep) && !pending.containsKey(file.getFileName().toString().replace(".mp3", ""))) {
                    long size = Files.size(file);
                    try { if (Files.deleteIfExists(file)) total -= size; } catch (IOException activeRead) { /* Retry eviction after the next render. */ }
                }
            }
        }
    }
    private static ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "试听片段正在准备，请稍后重试。"); }
    @Override public void close() { workers.shutdownNow(); }
}
