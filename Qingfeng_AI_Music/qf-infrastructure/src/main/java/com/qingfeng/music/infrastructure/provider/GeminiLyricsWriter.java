package com.qingfeng.music.infrastructure.provider;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Uses Google's Chat Completions endpoint with the same lyric structure and review contracts. */
public final class GeminiLyricsWriter extends ChatLyricsWriter {
    public static final String PRIMARY_MODEL = "gemini-4-hydrogen";
    static final URI CHAT_ENDPOINT = URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");

    private static final ObjectMapper JSON = new ObjectMapper();

    static boolean refusedForHighDemand(int status, String body) {
        if (status != 503) return false;
        try {
            var response = JSON.readTree(body);
            // Gemini's OpenAI-compatible endpoint may wrap a single error in an array.
            if (response.isArray() && response.size() == 1) response = response.path(0);
            var error = response.path("error");
            return "UNAVAILABLE".equals(error.path("status").asText())
                && error.path("message").asText().startsWith("This model is currently experiencing high demand.");
        } catch (JacksonException invalid) {
            return false;
        }
    }

    public GeminiLyricsWriter(String key,String model) {
        this(key, model, "");
    }

    public GeminiLyricsWriter(String key, String model, String proxyUrl) {
        this(key, model, proxyUrl, false);
    }

    public GeminiLyricsWriter(String key, String model, String proxyUrl, boolean lowReasoning) {
        super(key, model, CHAT_ENDPOINT, client(proxyUrl), null, Duration.ofSeconds(90), "GEMINI", lowReasoning);
        if (model.isBlank()) throw new IllegalArgumentException("Gemini model is required");
    }

    static HttpClient client(String proxyUrl) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER);
        return LyricsHttpTransport.configureProxy(builder, proxyUrl, "Gemini").build();
    }
}
