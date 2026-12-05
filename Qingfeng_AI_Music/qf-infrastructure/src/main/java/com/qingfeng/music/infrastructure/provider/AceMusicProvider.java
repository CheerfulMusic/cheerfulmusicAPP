package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class AceMusicProvider implements MusicProvider {
    public static final String NAME = com.qingfeng.music.generation.application.MusicAccounts.ACE;
    private static final URI TASKS = URI.create("https://api.acemusic.ai/v1/tasks");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final URI tasks;
    private final String key;
    private final ProviderAudioUrls urls;

    public AceMusicProvider(String key, ProviderAudioUrls urls) {
        this(key,urls,TASKS);
    }

    AceMusicProvider(String key, ProviderAudioUrls urls, URI tasks) {
        this.tasks=tasks;
        this.key = key == null ? "" : key.trim();
        this.urls = urls;
    }

    public String name() { return NAME; }
    public boolean isConfigured() { return !key.isEmpty(); }

    private String caption(Request request) {
        String style = request.style() == null || request.style().isBlank() ? "Melodic pop" : request.style().trim();
        if (!"AUTO".equals(request.vocalGender())) style += ". " + request.vocalGender().toLowerCase(java.util.Locale.ROOT) + " vocal";
        if (!request.negativeTags().isBlank()) style += ". Avoid: " + request.negativeTags();
        return style;
    }

    public void validate(Request request) {
        String lyrics = request.confirmedLyrics() == null ? "" : request.confirmedLyrics().strip();
        String style = caption(request);
        if (lyrics.codePointCount(0, lyrics.length()) > 5000 || style.codePointCount(0, style.length()) > 2000)
            throw new DomainException("PROVIDER_INPUT_REJECTED", "歌词或风格描述超出 ACE 音乐生成长度限制。");
    }

    public Submission submit(Request request, String idempotencyKey) {
        try { LimitedSupplierSpend.unlisted(); }
        catch (DomainException paused) { throw new Rejected(paused.code()); }
        validate(request);
        var params = Map.of("model", "acemusic1.0", "caption", caption(request),
            "lyrics", request.confirmedLyrics() == null ? "" : request.confirmedLyrics(), "formats", List.of("mp3"));
        var body = json.writeValueAsString(Map.of("capability", "song_generate", "params", params));
        var response = send(request(tasks).header("Content-Type", "application/json")
            .header("Idempotency-Key", idempotencyKey).POST(HttpRequest.BodyPublishers.ofString(body)).build());
        switch (response.statusCode()) {
            case 400, 413, 422 -> throw new Rejected("PROVIDER_INPUT_REJECTED");
            case 401, 403 -> throw new Rejected("PROVIDER_AUTH_FAILED");
            case 402 -> throw new Rejected("PROVIDER_BALANCE_LOW");
            case 429 -> throw new Rejected("PROVIDER_RATE_LIMITED",retryAfter(response));
            case 202 -> { }
            default -> throw new IllegalStateException("ACE submission unconfirmed, HTTP " + response.statusCode());
        }
        String id = json.readTree(response.body()).path("task_id").asString("");
        if (!validId(id)) throw new IllegalStateException("Missing ACE task ID");
        return new Submission(id);
    }

    private static boolean validId(String id) { return id != null && id.matches("t_[0-9a-f]{32}"); }

    public Result query(String id) {
        if (!validId(id)) throw new IllegalArgumentException("Invalid ACE task ID");
        var response = send(request(URI.create(tasks + "/" + id)).GET().build());
        if(response.statusCode()==429)throw new QueryRateLimited(retryAfter(response));
        if (response.statusCode() != 200) throw new IllegalStateException("ACE query HTTP " + response.statusCode());
        JsonNode task = json.readTree(response.body());
        if (!id.equals(task.path("task_id").asString(""))) throw new IllegalStateException("ACE task mismatch");
        return switch (task.path("status").asString("")) {
            case "queued", "running" -> new Result(id, GenerationStatus.RUNNING, null);
            case "failed" -> new Result(id, GenerationStatus.FAILED, null);
            case "succeeded" -> {
                var song = task.path("result").path("songs").path(0);
                String url = song.path("audio_url").asString("");
                if (!ProviderAudioUrls.isAceDownload(URI.create(url))) throw new IllegalStateException("Invalid ACE audio URL");
                urls.approve(url);
                var track = new AudioInfo(id, song.path("duration_sec").asDouble(0), url);
                yield new Result(id, GenerationStatus.SAVING, url, track, List.of(track));
            }
            default -> throw new IllegalStateException("Unknown ACE task status");
        };
    }

    private Duration retryAfter(HttpResponse<String> response) {
        Duration header=RetryAfter.parse(response.headers().firstValue("Retry-After").orElse(null),java.time.Instant.now());
        try {
            var value=json.readTree(response.body()).path("error").path("retry_after_sec");
            if(!value.isNumber()||value.decimalValue().signum()<0)return header;
            // Above the automatic window the account requires manual review.
            var seconds=value.decimalValue().min(java.math.BigDecimal.valueOf(Duration.ofDays(31).toSeconds()));
            Duration body=Duration.ofSeconds(seconds.setScale(0,java.math.RoundingMode.CEILING).longValueExact());
            return header!=null&&header.compareTo(body)>0?header:body;
        } catch(RuntimeException invalidBody) {return header;}
    }

    private HttpRequest.Builder request(URI uri) {
        if (!isConfigured()) throw new NotSubmitted("PROVIDER_AUTH_FAILED");
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(120)).header("Authorization", "Bearer " + key);
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ACE request interrupted");
        } catch (IOException e) {
            throw new IllegalStateException("ACE connection unavailable");
        }
    }
}
