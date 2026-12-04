package com.qingfeng.music.server.sharing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.qingfeng.music.media.api.MediaApi;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class YoutubeGatewayTest {
    private static final String SESSION = "https://www.googleapis.com/upload/youtube/v3/videos?upload_id=test";

    @Test
    void uploadsTheGeneratedFileToTheAuthorizedGoogleSession() throws Exception {
        var http = mock(HttpClient.class);
        var session = response(200, "", Map.of("Location", List.of(SESSION)));
        var complete = response(201, "{\"id\":\"aBc123_-XyZ\"}", Map.of());
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(session, complete);
        var gateway = new YoutubeGateway(http, new ObjectMapper(), "client", "secret", "https://example.test/callback");
        var video = new MediaApi.Content(3, "video/mp4", "song.mp4", () -> new ByteArrayInputStream(new byte[3]));

        assertEquals("aBc123_-XyZ", gateway.upload("access", video,
                new YoutubeGateway.Details("Song", "Full song", "private", false)));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(2)).send(requests.capture(), any(HttpResponse.BodyHandler.class));
        assertEquals("POST", requests.getAllValues().get(0).method());
        var upload = requests.getAllValues().get(1);
        assertEquals("PUT", upload.method());
        assertEquals(URI.create(SESSION), upload.uri());
        assertEquals(3, upload.bodyPublisher().orElseThrow().contentLength());
    }

    @Test
    void neverSendsAnAccessTokenOrVideoToAnUntrustedUploadLocation() {
        assertThrows(ResponseStatusException.class,
                () -> YoutubeGateway.uploadLocation("https://www.googleapis.com.evil.test/upload/youtube/v3/videos"));
        assertThrows(ResponseStatusException.class,
                () -> YoutubeGateway.uploadLocation("http://www.googleapis.com/upload/youtube/v3/videos"));
        assertEquals(URI.create(SESSION), YoutubeGateway.uploadLocation(SESSION));
    }

    @Test
    void staleInFlightUploadMustBeCheckedInStudioInsteadOfAutomaticallyRetried() {
        assertEquals("UNKNOWN", YoutubePublisher.parseState(
                "PENDING:" + Instant.now().minusSeconds(190).toEpochMilli()).state());
        assertEquals("PENDING", YoutubePublisher.parseState("PENDING:" + Instant.now().toEpochMilli()).state());
        assertEquals("aBc123_-XyZ", YoutubePublisher.parseState("READY:aBc123_-XyZ").videoId());
    }

    @Test
    void usesTheConfiguredGoogleLoginClientWhenYoutubeOverridesAreBlank() {
        var env = new MockEnvironment()
                .withProperty("qingfeng.sharing.youtube.client-id", " ")
                .withProperty("qingfeng.sharing.youtube.client-secret", "")
                .withProperty("qingfeng.auth.google.client-id", "login-id")
                .withProperty("qingfeng.auth.google.client-secret", "login-secret")
                .withProperty("GOOGLE_CLIENT_ID", "env-id")
                .withProperty("GOOGLE_CLIENT_SECRET", "env-secret");

        var client = YoutubePublisher.oauthClient(env);
        assertEquals("login-id", client.id());
        assertEquals("login-secret", client.secret());
        assertFalse(client.toString().contains("login-secret"));
    }

    @Test
    void supportsTheSameEnvironmentFallbackAsGoogleLogin() {
        var env = new MockEnvironment()
                .withProperty("GOOGLE_CLIENT_ID", "env-id")
                .withProperty("GOOGLE_CLIENT_SECRET", "env-secret");
        assertEquals(new YoutubePublisher.OAuthClient("env-id", "env-secret"), YoutubePublisher.oauthClient(env));
    }

    @Test
    void retainsCompleteYoutubeOverridesAndRejectsMixedOrMissingCredentials() {
        var env = new MockEnvironment()
                .withProperty("qingfeng.auth.google.client-id", "login-id")
                .withProperty("qingfeng.auth.google.client-secret", "login-secret")
                .withProperty("qingfeng.sharing.youtube.client-id", "youtube-id");

        assertThrows(IllegalArgumentException.class, () -> YoutubePublisher.oauthClient(env));
        env.setProperty("qingfeng.sharing.youtube.client-secret", "youtube-secret");
        assertEquals(new YoutubePublisher.OAuthClient("youtube-id", "youtube-secret"), YoutubePublisher.oauthClient(env));
        assertThrows(IllegalArgumentException.class, () -> YoutubePublisher.oauthClient(new MockEnvironment()));
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body, Map<String, List<String>> headers) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        return response;
    }
}
