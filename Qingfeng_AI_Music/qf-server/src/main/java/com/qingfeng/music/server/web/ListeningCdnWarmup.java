package com.qingfeng.music.server.web;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.concurrent.*;
import java.util.function.Function;

/** Best-effort body prefetch, isolated from encoding and audio registration. */
public final class ListeningCdnWarmup implements AutoCloseable {
    static final int MAX_BYTES = 1024 * 1024;
    private final MediaCdnSigner cdn;
    private final boolean enabled;
    private final Function<URI, Boolean> fetch;
    private final ConcurrentHashMap<String, Long> attempts = new ConcurrentHashMap<>();
    private final java.util.Set<String> pending = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), job -> { var t = new Thread(job, "listening-cdn-warmup"); t.setDaemon(true); return t; });

    public ListeningCdnWarmup(MediaCdnSigner cdn, boolean enabled) { this(cdn, enabled, ListeningCdnWarmup::fetch); }
    ListeningCdnWarmup(MediaCdnSigner cdn, boolean enabled, Function<URI, Boolean> fetch) {
        this.cdn = cdn; this.enabled = enabled; this.fetch = fetch;
    }
    public void warm(String digest) {
        if (!enabled || !cdn.enabled() || digest == null || !digest.matches("[a-f0-9]{64}")) return;
        long now = System.nanoTime();
        synchronized (attempts) {
            var until = attempts.get(digest);
            if (pending.contains(digest) || until != null && now < until) return;
            if (attempts.size() >= 512) attempts.entrySet().removeIf(entry -> !pending.contains(entry.getKey()) && now >= entry.getValue());
            if (attempts.size() >= 512) return;
            attempts.put(digest, now + TimeUnit.MINUTES.toNanos(1));
            pending.add(digest);
        }
        try {
            workers.execute(() -> {
                boolean ready = false;
                try { ready = Boolean.TRUE.equals(fetch.apply(cdn.listeningPreview(digest).orElseThrow())); }
                catch (RuntimeException ignored) { /* Saved audio remains valid when warming fails. */ }
                attempts.put(digest, System.nanoTime() + (ready ? TimeUnit.HOURS.toNanos(1) : TimeUnit.MINUTES.toNanos(1)));
                pending.remove(digest);
            });
        } catch (RejectedExecutionException full) { pending.remove(digest); attempts.remove(digest); }
    }
    private static boolean fetch(URI uri) {
        HttpURLConnection connection = null;
        try {
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) return false;
            connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3000); connection.setReadTimeout(5000);
            connection.setRequestProperty("Range", "bytes=0-");
            connection.setRequestProperty("Accept", "audio/mpeg");
            return read(connection);
        } catch (Exception unavailable) { return false; }
        finally { if (connection != null) connection.disconnect(); }
    }
    static boolean read(HttpURLConnection connection) throws Exception {
        int status = connection.getResponseCode(); long size = connection.getContentLengthLong();
        if ((status != 200 && status != 206) || size <= 0 || size > MAX_BYTES
            || !"audio/mpeg".equalsIgnoreCase(connection.getContentType())) return false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (InputStream input = connection.getInputStream()) {
            byte[] buffer = new byte[16 * 1024]; long received = 0;
            while (received < size && !Thread.currentThread().isInterrupted()) {
                if (System.nanoTime() >= deadline) return false;
                int count = input.read(buffer, 0, (int)Math.min(buffer.length, size - received));
                if (count < 0) return false;
                received += count;
            }
            return received == size;
        }
    }
    @Override public void close() { workers.shutdownNow(); }
}
