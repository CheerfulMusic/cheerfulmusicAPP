package com.qingfeng.music.server.sharing;

import com.qingfeng.music.media.api.MediaApi.Content;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Reads media from the canonical public song grant for the loopback renderer. */
public final class PublicSongRenderMedia {
    private static final String BASE = "https://cheerfulmusic.com/api/songs/";
    private static final String MEDIA_HOST = "media.cheerfulmusic.com";
    private static final Pattern SONG_ID = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Duration DEADLINE = Duration.ofSeconds(30);
    private static final long MAX_AUDIO_BYTES = 128L * 1024 * 1024;
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final Set<String> AUDIO_TYPES = Set.of("audio/mpeg", "audio/wav", "audio/x-wav");
    private static final Set<String> COVER_TYPES = Set.of("image/jpeg", "image/png");
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1).build();

    public Content audio(String id, Path directory) throws IOException {
        return read(id, "audio", directory.resolve("public-audio"), AUDIO_TYPES, MAX_AUDIO_BYTES);
    }

    public Content cover(String id, Path directory) throws IOException {
        return read(id, "cover", directory.resolve("public-cover"), COVER_TYPES, MAX_COVER_BYTES);
    }

    private Content read(String id, String route, Path destination, Set<String> allowedTypes, long maxBytes)
            throws IOException {
        if (id == null || !SONG_ID.matcher(id).matches()) throw new IOException("Invalid public song grant ID");
        URI source = URI.create(BASE + id + "/" + route);
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        var response = download(source, destination, allowedTypes, maxBytes, deadline, true);
        if (response.statusCode() == 302) {
            URI target = mediaRedirect(response.headers().firstValue("Location").orElse(""));
            response = download(target, destination, allowedTypes, maxBytes, deadline, false);
        }
        long size = Files.size(destination);
        if (size != length(response.headers())) throw new IOException("Public song media size changed");
        return new Content(size, type(response.headers()), destination.getFileName().toString(),
                () -> Files.newInputStream(destination));
    }

    static URI mediaRedirect(String location) throws IOException {
        URI target;
        try {
            target = URI.create(location);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid public song media redirect", invalid);
        }
        if (!"https".equalsIgnoreCase(target.getScheme()) || !MEDIA_HOST.equalsIgnoreCase(target.getHost())
                || target.getUserInfo() != null || target.getFragment() != null
                || (target.getPort() != -1 && target.getPort() != 443)) {
            throw new IOException("Public song media redirect was rejected");
        }
        return target;
    }

    private HttpResponse<Path> download(URI source, Path destination, Set<String> allowedTypes, long maxBytes,
                                        long deadline, boolean allowRedirect) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("Public song media download timed out");
        var request = HttpRequest.newBuilder(source).timeout(Duration.ofNanos(remaining)).GET().build();
        var pending = client.sendAsync(request, info -> {
            if (allowRedirect && info.statusCode() == 302) return HttpResponse.BodySubscribers.replacing(null);
            // A fixed-length HTTP/1.1 body keeps the file subscriber bounded even as the response streams.
            long length = length(info.headers());
            org.slf4j.LoggerFactory.getLogger(getClass()).info(
                    "share_video_material host={} status={} bytes={} contentType={}",
                    source.getHost(),info.statusCode(),length,type(info.headers()));
            if (info.statusCode() != 200 || length <= 0 || length > maxBytes
                    || info.headers().firstValue("Transfer-Encoding").isPresent()
                    || info.headers().firstValue("Content-Encoding").isPresent()
                    || !allowedTypes.contains(type(info.headers()))) {
                throw new UncheckedIOException(new IOException("Public song media response was rejected"));
            }
            return HttpResponse.BodySubscribers.ofFile(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        });
        try {
            return pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Public song media download was interrupted", interrupted);
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new IOException("Public song media download timed out", timeout);
        } catch (ExecutionException failure) {
            throw new IOException("Public song media download failed", ShareVideoDiagnostics.safe(failure.getCause()));
        }
    }

    private static long length(java.net.http.HttpHeaders headers) {
        try { return headers.firstValueAsLong("Content-Length").orElse(-1); }
        catch (NumberFormatException invalid) { return -1; }
    }

    private static String type(java.net.http.HttpHeaders headers) {
        return headers.firstValue("Content-Type").orElse("").split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }
}
