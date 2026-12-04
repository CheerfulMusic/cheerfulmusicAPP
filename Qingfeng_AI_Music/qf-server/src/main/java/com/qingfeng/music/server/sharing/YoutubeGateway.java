package com.qingfeng.music.server.sharing;

import com.qingfeng.music.media.api.MediaApi;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class YoutubeGateway {
    private static final String UPLOAD_SCOPE = "https://www.googleapis.com/auth/youtube.upload";
    private static final String READ_SCOPE = "https://www.googleapis.com/auth/youtube.readonly";
    private static final URI TOKEN = URI.create("https://oauth2.googleapis.com/token");
    private static final URI CHANNELS = URI.create("https://www.googleapis.com/youtube/v3/channels?part=snippet&mine=true&maxResults=2");
    private static final URI UPLOAD = URI.create("https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private final HttpClient http;
    private final ObjectMapper json;
    private final String clientId;
    private final String secret;
    private final String redirect;

    record Token(String access, String refresh, Instant expiresAt) {}
    record Channel(String id, String title) {}
    record Details(String title, String description, String privacy, boolean madeForKids) {}
    static final class Unconfirmed extends IOException {}

    YoutubeGateway(HttpClient http, ObjectMapper json, String clientId, String secret, String redirect) {
        this.http = http;
        this.json = json;
        this.clientId = clientId;
        this.secret = secret;
        this.redirect = redirect;
    }

    String authorization(String state, String challenge) {
        return "https://accounts.google.com/o/oauth2/v2/auth?" + form(Map.of(
                "client_id", clientId, "redirect_uri", redirect, "response_type", "code",
                "scope", UPLOAD_SCOPE + " " + READ_SCOPE, "state", state,
                "code_challenge", challenge, "code_challenge_method", "S256",
                "access_type", "offline", "prompt", "select_account consent"));
    }

    Token exchange(String code, String verifier) {
        return token(Map.of("code", code, "code_verifier", verifier,
                "redirect_uri", redirect, "grant_type", "authorization_code"), "");
    }

    Token refresh(String refresh) {
        return token(Map.of("refresh_token", refresh, "grant_type", "refresh_token"), refresh);
    }

    private Token token(Map<String, String> fields, String previousRefresh) {
        var body = new java.util.HashMap<>(fields);
        body.put("client_id", clientId);
        body.put("client_secret", secret);
        var request = HttpRequest.newBuilder(TOKEN).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(body))).build();
        var response = exchange(request);
        if (response.statusCode() == 400 || response.statusCode() == 401) throw authorizationRequired();
        if (response.statusCode() != 200) throw upstreamUnavailable();
        var payload = json.readTree(response.body());
        var access = payload.path("access_token").asString("");
        long expiresIn = payload.path("expires_in").asLong(0);
        var scope = payload.path("scope").asString("");
        if (access.isBlank() || expiresIn < 60 || (!scope.isBlank()
                && !Arrays.asList(scope.split("\\s+")).containsAll(List.of(UPLOAD_SCOPE, READ_SCOPE)))) {
            throw authorizationRequired();
        }
        return new Token(access, payload.path("refresh_token").asString(previousRefresh),
                Instant.now().plusSeconds(Math.min(expiresIn, 3600)));
    }

    Channel channel(String access) {
        var response = exchange(authorized(CHANNELS, access).GET().build());
        if (response.statusCode() == 401 || response.statusCode() == 403) throw authorizationRequired();
        if (response.statusCode() != 200) throw upstreamUnavailable();
        var rows = json.readTree(response.body()).path("items");
        var row = rows.path(0);
        String id = row.path("id").asString(""), title = row.path("snippet").path("title").asString("");
        if (rows.size() != 1 || !id.matches("[A-Za-z0-9_-]{24}") || title.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请选择一个已创建频道的 YouTube 账号。");
        }
        return new Channel(id, title);
    }

    String upload(String access, MediaApi.Content video, Details details) throws IOException, InterruptedException {
        var metadata = json.writeValueAsString(Map.of(
                "snippet", Map.of("title", details.title(), "description", details.description(), "categoryId", "10"),
                "status", Map.of("privacyStatus", details.privacy(), "selfDeclaredMadeForKids", details.madeForKids())));
        var start = exchange(authorized(UPLOAD, access)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("X-Upload-Content-Type", "video/mp4")
                .header("X-Upload-Content-Length", Long.toString(video.size()))
                .POST(HttpRequest.BodyPublishers.ofString(metadata)).build());
        if (start.statusCode() == 401) throw authorizationRequired();
        if (start.statusCode() < 200 || start.statusCode() >= 300) throw upstreamUnavailable();
        URI session = uploadLocation(start.headers().firstValue("Location").orElse(""));
        var source = HttpRequest.BodyPublishers.ofInputStream(() -> {
            try {
                return video.source().open();
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        });
        var request = authorized(session, access).timeout(Duration.ofSeconds(70))
                .header("Content-Type", "video/mp4")
                .PUT(HttpRequest.BodyPublishers.fromPublisher(source, video.size())).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | UncheckedIOException error) {
            return completedUpload(session, access, video.size());
        }
        if (response.statusCode() == 200 || response.statusCode() == 201) return uploadedId(response.body());
        if (response.statusCode() == 401) throw authorizationRequired();
        if (response.statusCode() == 308 || response.statusCode() >= 500)
            return completedUpload(session, access, video.size());
        throw upstreamUnavailable();
    }

    private String completedUpload(URI session, String access, long size) throws InterruptedException, Unconfirmed {
        try {
            var response = http.send(authorized(session, access)
                    .header("Content-Range", "bytes */" + size)
                    .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 || response.statusCode() == 201) return uploadedId(response.body());
        } catch (IOException error) {
            throw new Unconfirmed();
        }
        throw new Unconfirmed();
    }

    static URI uploadLocation(String location) {
        try {
            var address = URI.create(location);
            if ("https".equals(address.getScheme()) && "www.googleapis.com".equals(address.getHost())
                    && address.getPort() == -1 && address.getUserInfo() == null && address.getFragment() == null
                    && "/upload/youtube/v3/videos".equals(address.getRawPath())) return address;
        } catch (IllegalArgumentException ignored) {
            // Only a Google upload session can receive the video and access token.
        }
        throw upstreamUnavailable();
    }

    private String uploadedId(String body) throws Unconfirmed {
        try {
            var id = json.readTree(body).path("id").asString("");
            if (VIDEO_ID.matcher(id).matches()) return id;
        } catch (RuntimeException error) {
            throw new Unconfirmed();
        }
        throw new Unconfirmed();
    }

    private HttpResponse<String> exchange(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw upstreamUnavailable();
        } catch (IOException error) {
            throw upstreamUnavailable();
        }
    }

    private static HttpRequest.Builder authorized(URI address, String access) {
        return HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(12)).header("Authorization", "Bearer " + access);
    }

    private static String form(Map<String, String> values) {
        return values.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining("&"));
    }

    static ResponseStatusException authorizationRequired() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "请重新连接具有上传权限的 YouTube 频道。");
    }

    static ResponseStatusException upstreamUnavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "YouTube 暂时未接受请求。");
    }
}
