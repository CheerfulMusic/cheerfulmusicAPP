package com.qingfeng.music.server.sharing;

import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.SharedLoginState;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
@Profile("(mysql | test) & !sg-reader")
@ConditionalOnProperty(name = "qingfeng.sharing.youtube.enabled", havingValue = "true")
public final class YoutubePublisher {
    private static final String CALLBACK = "/api/app/youtube/callback";
    private static final Duration UPLOAD_TTL = Duration.ofDays(7);
    private static final Duration UPLOAD_DEADLINE = Duration.ofMinutes(3);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SharedLoginState state;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final YoutubeGateway google;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), task -> {
                var thread = new Thread(task, "youtube-share-upload");
                thread.setDaemon(true);
                return thread;
            });

    record Pending(String work, String asset, String verifier) {}
    record Connection(YoutubeGateway.Channel channel, YoutubeGateway.Token token) {}
    public record Account(boolean enabled, String channelId, String channelTitle) {}
    public record Upload(String state, String videoId) {}
    public record Metadata(String title, String description, String privacy, boolean madeForKids, String channelId) {}

    public YoutubePublisher(SharedLoginState state, StringRedisTemplate redis, ObjectMapper json,
            Environment environment, @Value("${qingfeng.sharing.youtube.redirect-uri}") String redirect) {
        var client = oauthClient(environment);
        URI callback = URI.create(redirect);
        boolean loopback = "http".equals(callback.getScheme()) && "localhost".equals(callback.getHost());
        if (!(loopback || "https".equals(callback.getScheme())) || callback.getHost() == null
                || !CALLBACK.equals(callback.getPath()) || callback.getQuery() != null
                || callback.getUserInfo() != null || callback.getFragment() != null)
            throw new IllegalArgumentException("Invalid YouTube OAuth callback");
        this.state = state;
        this.redis = redis;
        this.json = json;
        this.google = new YoutubeGateway(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                json, client.id(), client.secret(), redirect);
    }

    record OAuthClient(String id, String secret) {
        @Override public String toString() {
            return "OAuthClient[redacted]";
        }
    }

    static OAuthClient oauthClient(Environment environment) {
        String id = environment.getProperty("qingfeng.sharing.youtube.client-id", "").trim();
        String secret = environment.getProperty("qingfeng.sharing.youtube.client-secret", "").trim();
        if (id.isBlank() != secret.isBlank())
            throw new IllegalArgumentException("YouTube OAuth overrides must provide both client ID and client secret");
        if (!id.isBlank()) return new OAuthClient(id, secret);

        // Resolve the same settings as Google website sign-in. YouTube requests its own grants.
        id = environment.resolvePlaceholders("${qingfeng.auth.google.client-id:${GOOGLE_CLIENT_ID:}}").trim();
        secret = environment.resolvePlaceholders("${qingfeng.auth.google.client-secret:${GOOGLE_CLIENT_SECRET:}}").trim();
        if (id.isBlank() || secret.isBlank())
            throw new IllegalArgumentException("Missing configured Google OAuth client for YouTube");
        return new OAuthClient(id, secret);
    }

    public Account account(String owner) {
        var connection = connection(owner);
        return connection == null ? new Account(true, null, null)
                : new Account(true, connection.channel().id(), connection.channel().title());
    }

    public String authorize(String owner, String work, String asset) {
        String nonce = random(), verifier = random();
        state.saveYoutubeAuthorization(owner, nonce, json.writeValueAsBytes(new Pending(work, asset, verifier)));
        return google.authorization(nonce, digest(verifier));
    }

    public URI callback(String owner, String nonce, String code, boolean cancelled) {
        var payload = state.takeYoutubeAuthorization(owner, nonce);
        if (payload == null) return URI.create("/works?youtube=expired");
        var pending = json.readValue(payload, Pending.class);
        var redirect = "/works/" + pending.work() + "?youtubeAsset=" + pending.asset() + "&youtube=";
        if (cancelled || code == null || code.isBlank() || code.length() > 2048)
            return URI.create(redirect + "cancelled");
        try {
            var token = google.exchange(code, pending.verifier());
            var channel = google.channel(token.access());
            store(owner, new Connection(channel, token));
            return URI.create(redirect + "connected");
        } catch (ResponseStatusException error) {
            return URI.create(redirect + "failed");
        }
    }

    public void disconnect(String owner) {
        state.removeYoutubeConnection(owner);
    }

    public Upload uploadStatus(String owner, String work, String asset, String video, String channel) {
        return parseState(redis.opsForValue().get(uploadKey(owner, work, asset, video, channel)));
    }

    public Upload submit(String owner, String work, String asset, String id, MediaApi.Content video, Metadata metadata) {
        if (video.size() <= 0 || !"video/mp4".equals(video.contentType()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先生成有声封面。");
        String key = uploadKey(owner, work, asset, id, metadata.channelId());
        String current = redis.opsForValue().get(key);
        if (current != null) return parseState(current);
        if (metadata.title().isBlank() || metadata.title().codePointCount(0, metadata.title().length()) > 100
                || metadata.title().matches("(?s).*[<>].*") || metadata.description().matches("(?s).*[<>].*")
                || metadata.description().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 5000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查视频标题和简介。");
        var connection = activeConnection(owner, metadata.channelId());
        String pending = "PENDING:" + Instant.now().toEpochMilli();
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, pending, UPLOAD_TTL)))
            return parseState(redis.opsForValue().get(key));
        try {
            executor.execute(() -> transfer(key, connection.token().access(), video, metadata));
        } catch (RejectedExecutionException full) {
            redis.delete(key);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "YouTube 上传繁忙，请稍后重试。");
        }
        return parseState(pending);
    }

    private void transfer(String key, String access, MediaApi.Content video, Metadata metadata) {
        String result;
        try {
            var videoId = google.upload(access, video,
                    new YoutubeGateway.Details(metadata.title(), metadata.description(), metadata.privacy(), metadata.madeForKids()));
            result = "READY:" + videoId;
        } catch (YoutubeGateway.Unconfirmed error) {
            result = "UNKNOWN";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            result = "UNKNOWN";
        } catch (ResponseStatusException error) {
            result = error.getStatusCode() == HttpStatus.FORBIDDEN ? "RECONNECT" : "FAILED";
        } catch (java.io.IOException | RuntimeException error) {
            result = "UNKNOWN";
        }
        // Known rejections can be retried. A response lost after sending bytes must be checked in Studio first.
        if ("RECONNECT".equals(result) || "FAILED".equals(result))
            redis.opsForValue().set(key, result, Duration.ofSeconds(20));
        else redis.opsForValue().set(key, result, UPLOAD_TTL);
    }

    private Connection activeConnection(String owner, String channel) {
        var connection = connection(owner);
        if (connection == null) throw YoutubeGateway.authorizationRequired();
        if (!connection.channel().id().equals(channel))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "YouTube 频道已切换，请重新确认。");
        var token = connection.token();
        if (!token.expiresAt().isAfter(Instant.now().plusSeconds(120))) {
            if (token.refresh().isBlank()) throw YoutubeGateway.authorizationRequired();
            token = google.refresh(token.refresh());
            var refreshed = google.channel(token.access());
            if (!channel.equals(refreshed.id())) throw YoutubeGateway.authorizationRequired();
            return new Connection(refreshed, token);
        }
        return connection;
    }

    private Connection connection(String owner) {
        var value = state.readYoutubeConnection(owner);
        return value == null ? null : json.readValue(value, Connection.class);
    }

    private void store(String owner, Connection connection) {
        state.saveYoutubeConnection(owner, json.writeValueAsBytes(connection));
    }

    static Upload parseState(String stored) {
        if (stored == null) return new Upload("NEW", null);
        if (stored.startsWith("PENDING:")) {
            long started = Long.parseLong(stored.substring(8));
            return new Upload(Instant.ofEpochMilli(started).plus(UPLOAD_DEADLINE).isAfter(Instant.now())
                    ? "PENDING" : "UNKNOWN", null);
        }
        if (stored.startsWith("READY:")) return new Upload("READY", stored.substring(6));
        return new Upload(stored, null);
    }

    private static String uploadKey(String owner, String work, String asset, String video, String channel) {
        return "qingfeng:youtube:uploads:" + digest(String.join("\n", owner, work, asset, video, channel));
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String digest(String value) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }
}
