package com.qingfeng.music.server.web;

import com.aliyun.oss.OSS;
import com.aliyun.oss.HttpMethod;
import java.net.URI;
import java.time.Clock;
import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Only the built-in public samples may leave the application via this route. */
public final class RecommendationOssRedirect {
    public static final String PREFIX = "qingfeng/recommendation-samples/v1/";
    public static final String PREVIEW_PREFIX = "qingfeng/recommendation-samples/preview-128-v1/";
    private static final Set<String> SAMPLES = Set.of(
        "sample-love-v2.mp3", "sample-family-v2.mp3", "sample-ocean-travel-v2.mp3",
        "sample-red-guofeng-v1.mp3", "sample-rain-disco-v1.mp3", "sample-tomorrow-rock-v1.mp3",
        "sample-scenery-folk-v1.mp3", "sample-hometown-electronic-v1.mp3", "sample-river-instrumental-v1.mp3",
        "sample-love-v2-preview-128.mp3", "sample-family-v2-preview-128.mp3", "sample-ocean-travel-v2-preview-128.mp3", "sample-red-guofeng-v1-preview-128.mp3", "sample-rain-disco-v1-preview-128.mp3", "sample-tomorrow-rock-v1-preview-128.mp3", "sample-scenery-folk-v1-preview-128.mp3", "sample-hometown-electronic-v1-preview-128.mp3", "sample-river-instrumental-v1-preview-128.mp3");
    // Bounded and daemonized: a slow OSS endpoint must not exhaust request threads.
    private static final ThreadPoolExecutor CHECKS = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(8), task -> { var thread = new Thread(task, "recommendation-oss-check"); thread.setDaemon(true); return thread; });
    private record Availability(boolean available, long untilNanos) {}
    private final ConcurrentHashMap<String, Availability> availability = new ConcurrentHashMap<>();
    private record SampleSize(long size, long untilNanos) {}
    private final ConcurrentHashMap<String, SampleSize> sizes = new ConcurrentHashMap<>();
    private final OSS client;
    private final String bucket;
    private final boolean enabled;
    private final Clock clock;
    private final MediaCdnSigner cdn;

    public RecommendationOssRedirect(OSS client, String bucket, boolean enabled, Clock clock) {
        this(client, bucket, enabled, clock, null);
    }

    public RecommendationOssRedirect(OSS client, String bucket, boolean enabled, Clock clock, MediaCdnSigner cdn) {
        this.client = client; this.bucket = bucket; this.enabled = enabled; this.clock = clock;
        this.cdn = cdn;
    }

    private boolean exists(String key) {
        long now = System.nanoTime();
        var cached = availability.get(key);
        if (cached != null && now < cached.untilNanos()) return cached.available();
        boolean result = false;
        java.util.concurrent.Future<Boolean> check = null;
        try {
            check = CHECKS.submit(() -> client.doesObjectExist(bucket, key));
            result = check.get(1, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException ignored) {
            // The original file remains available if OSS is slow or unreachable.
        } finally {
            if (check != null && !check.isDone()) check.cancel(true);
        }
        availability.put(key, new Availability(result, System.nanoTime() + TimeUnit.SECONDS.toNanos(result ? 60 : 10)));
        return result;
    }

    public static boolean isSamplePath(String path) {
        return path != null && path.startsWith("/media/") && objectKey(path.substring("/media/".length())).isPresent();
    }

    public static boolean isSummitMediaPath(String path) {
        return path != null && path.startsWith("/media/recommendations/nyc-summit-") && isSamplePath(path);
    }

    static Optional<String> objectKey(String name) {
        if (name == null) return Optional.empty();
        var curated = com.qingfeng.music.server.hotsong.RecommendationSamples.objectKey(name);
        if (curated.isPresent()) return curated;
        if (!SAMPLES.contains(name)) return Optional.empty();
        return Optional.of((name.endsWith("-preview-128.mp3") ? PREVIEW_PREFIX : PREFIX) + name);
    }

    public Optional<URI> destination(String path, String method, boolean reauth) {
        if (!("GET".equals(method) || "HEAD".equals(method)) || !isSamplePath(path)) return Optional.empty();
        String name = path.substring("/media/".length());
        String key = objectKey(name).orElseThrow();
        if (cdn != null && cdn.enabled()) return cdn.recommendation(name);
        if (isSummitMediaPath(path)) return Optional.empty();
        if (!enabled || client == null || bucket == null || bucket.isBlank() || reauth) return Optional.empty();
        try {
            if (!exists(key)) return Optional.empty();
            var expires = Date.from(clock.instant().plusSeconds(3600));
            var signed = client.generatePresignedUrl(bucket, key, expires, "HEAD".equals(method) ? HttpMethod.HEAD : HttpMethod.GET);
            URI result = signed.toURI();
            String host = result.getHost();
            if (!"https".equalsIgnoreCase(result.getScheme()) || host == null) return Optional.empty();
            host = host.toLowerCase(java.util.Locale.ROOT);
            if (!host.matches("[a-z0-9-]+\\.oss-[a-z0-9-]+\\.aliyuncs\\.com") || host.contains("-internal.")) return Optional.empty();
            return Optional.of(result);
        } catch (Exception ignored) {
            // Missing objects, network failures and signing failures keep the original static route usable.
            return Optional.empty();
        }
    }

    public com.qingfeng.music.media.api.MediaApi.Content source(String path) throws java.io.IOException {
        return content(path,"audio/mpeg");
    }
    /** Same fixed catalog allowlist as audio; no caller-provided URL or arbitrary OSS object. */
    public com.qingfeng.music.media.api.MediaApi.Content image(String path) throws java.io.IOException {
        if(path==null||!path.matches("/media/[a-zA-Z0-9/_-]+\\.(?:jpg|jpeg|png|webp)"))throw new java.io.IOException("Unknown sample cover");
        String type=path.endsWith(".png")?"image/png":path.endsWith(".webp")?"image/webp":"image/jpeg";
        var result=content(path,type);
        if(result.size()<=0||result.size()>5L*1024*1024)throw new java.io.IOException("Invalid sample cover size");
        return result;
    }
    private com.qingfeng.music.media.api.MediaApi.Content content(String path,String contentType) throws java.io.IOException {
        String key = objectKey(path.substring("/media/".length())).orElseThrow(() -> new java.io.IOException("Unknown sample"));
        if (client != null && bucket != null && !bucket.isBlank()) {
            try {
                var cached = sizes.get(key);
                long now = System.nanoTime();
                long size = cached != null && now < cached.untilNanos() ? cached.size() : client.getObjectMetadata(bucket, key).getContentLength();
                if (cached == null || now >= cached.untilNanos()) {
                    if (sizes.size() >= 512) sizes.clear();
                    sizes.put(key, new SampleSize(size, now + TimeUnit.MINUTES.toNanos(1)));
                }
                return new com.qingfeng.music.media.api.MediaApi.Content(size, contentType, path.substring(path.lastIndexOf('/')+1), new com.qingfeng.music.media.api.MediaApi.Source() {
                    public java.io.InputStream open() { return openObject(key, false); }
                    public java.io.InputStream openForPreview() { return openObject(key, true); }
                });
            } catch (com.aliyun.oss.OSSException missing) {
                if (!"NoSuchKey".equals(missing.getErrorCode())) throw missing;
            }
        }
        var resource = new org.springframework.core.io.ClassPathResource("static" + path);
        return new com.qingfeng.music.media.api.MediaApi.Content(resource.contentLength(), contentType, path.substring(path.lastIndexOf('/')+1), resource::getInputStream);
    }

    private java.io.InputStream openObject(String key, boolean preview) {
        var request = new com.aliyun.oss.model.GetObjectRequest(bucket, key);
        if (preview) request.setRange(0, -1);
        var object = preview ? client.getObject(request) : client.getObject(bucket, key);
        return new java.io.FilterInputStream(object.getObjectContent()) {
            private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
            @Override public void close() throws java.io.IOException {
                if (closed.compareAndSet(false, true)) { if (preview) object.forcedClose(); else object.close(); }
            }
        };
    }
}
