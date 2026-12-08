package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.work.api.WorkApi;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** ModelArk Chat API with the shared writing brief, refinement, quota and wire-journal contracts. */
public final class BytePlusLyricsWriter implements LyricsWriter {
    public static final String DEFAULT_MODEL = "seed-2-0-pro-260328";
    static final URI CHAT_ENDPOINT = URI.create("https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions");
    private static final System.Logger LOG = System.getLogger(BytePlusLyricsWriter.class.getName());
    private final String key, model;
    private final URI endpoint;
    private final HttpClient client;
    private final ObjectMapper json = new ObjectMapper();

    public BytePlusLyricsWriter(String key, String model) {
        this(key, model, "");
    }

    public BytePlusLyricsWriter(String key, String model, String proxyUrl) {
        this(key, model, CHAT_ENDPOINT, newClient(proxyUrl));
    }

    private static HttpClient newClient(String proxyUrl) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER);
        return LyricsHttpTransport.configureProxy(builder, proxyUrl == null ? "" : proxyUrl, "BytePlus").build();
    }

    // Injection is for offline protocol verification; application configuration uses the official endpoint.
    public BytePlusLyricsWriter(String key, String model, URI endpoint, HttpClient client) {
        this.key = key == null ? "" : key.trim();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.trim();
        this.endpoint = Objects.requireNonNull(endpoint);
        this.client = Objects.requireNonNull(client);
    }

    @Override public boolean isConfigured() { return !key.isBlank(); }
    @Override public String source() { return "BYTEPLUS"; }
    @Override public Draft write(WorkApi.Work work, String language) {
        return write(work, language, "", "");
    }
    @Override public Draft write(WorkApi.Work work, String language, String instructions, String previousLyrics) {
        return write(work, language, instructions, previousLyrics, "");
    }
    @Override public Draft write(WorkApi.Work work, String language, String instructions,
                                 String previousLyrics, String musicDirection) {
        return write(work, language, instructions, previousLyrics, new Direction(musicDirection, "", work.vocalGender()));
    }

    @Override public Draft write(WorkApi.Work work, String language, String instructions,
                                 String previousLyrics, Direction direction) {
        requireConfigured();
        boolean fullNew = previousLyrics.isBlank();
        long deadline = LyricsQualityReview.deadline();
        var material = new LinkedHashMap<String, Object>();
        material.putAll(Map.of("recipient", work.recipient(), "occasion", work.occasion(),
            "story", work.story(), "message", work.message(), "style", work.style(),
            "preferredTitle", work.title(), "revisionInstructions", instructions, "previousLyrics", previousLyrics));
        material.put("musicDirection", direction.style());
        material.put("musicExclusions", direction.exclusions());
        material.put("vocalGender", direction.vocalGender());
        material.put("lyricsLanguage", language);
        String body = request(LyricsWritingPrompt.system(language), json.writeValueAsString(material),
            8000, "song_lyrics", OpenAiLyricsWriter.schema(false));
        try {
            var response = LyricsHttpTransport.post(client, endpoint, key, body,
                LyricsQualityReview.remaining(deadline, fullNew ? LyricsQualityReview.GENERATION_TIMEOUT : Duration.ofSeconds(90)));
            if (response.statusCode() != 200) {
                // Never log provider bodies, user material, authentication or exception messages.
                LOG.log(System.Logger.Level.WARNING, "BytePlus lyrics HTTP failure: work={0}, status={1}", work.id(), response.statusCode());
                throw providerFailure(response.statusCode());
            }
            var song = LyricsWritingPrompt.jsonObject(outputText(response.body()));
            validate(song, json.valueToTree(OpenAiLyricsWriter.schema(false)));
            var draft = OpenAiLyricsWriter.parseSong(song, false, source(), direction.vocalGender());
            // Explicit revisions retain their preservation contract and do not trigger a new full-song rewrite.
            return fullNew ? review(draft, language, material, work.id(), deadline) : draft;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DomainException("LYRICS_REQUEST_INTERRUPTED", "歌词请求已中断，结果尚未确认，请先查看原请求进度。");
        } catch (HttpTimeoutException timeout) {
            throw LyricsSectionRepair.timedOut();
        } catch (IOException network) {
            throw LyricsSectionRepair.unknownConnection();
        } catch (tools.jackson.core.JacksonException invalid) {
            throw LyricsWritingPrompt.invalidFormat();
        } catch (DomainException stopped) {
            if ("AGENT_DEADLINE_EXCEEDED".equals(stopped.code())) throw LyricsSectionRepair.timedOut();
            throw stopped;
        }
    }

    private Draft review(Draft draft, String language, Map<String, Object> material, String workId, long deadline)
            throws IOException, InterruptedException {
        String body = request(LyricsWritingPrompt.refinement(language),
            json.writeValueAsString(Map.of("originalMaterial", material, "candidate", LyricsQualityReview.candidate(draft))),
            8000, null, null);
        try {
            var response = LyricsHttpTransport.post(client, endpoint, key, body, LyricsQualityReview.remaining(deadline));
            if (response.statusCode() == 408 || response.statusCode() == 504)
                throw new HttpTimeoutException("Lyrics refinement timed out");
            if (response.statusCode() != 200) {
                LOG.log(System.Logger.Level.WARNING, "Lyrics refinement incomplete: work={0}, status={1}", workId, response.statusCode());
                throw LyricsQualityReview.unverified();
            }
            return LyricsWritingPrompt.refined(draft, outputText(response.body()));
        } catch (DomainException | tools.jackson.core.JacksonException invalid) {
            // Failed refinement cannot deliver the first draft or start a new generation.
            throw LyricsQualityReview.unverified();
        }
    }

    @Override public Map<Integer, String> repairSections(SectionRepair repair) {
        requireConfigured();
        var fields = new LinkedHashMap<String, Object>();
        repair.missing().keySet().forEach(index -> fields.put(index.toString(), Map.of("type", "string", "maxLength", 5000)));
        var schema = Map.<String, Object>of("type", "object", "properties", fields,
            "required", List.copyOf(fields.keySet()), "additionalProperties", false);
        String body = request(LyricsSectionRepair.instructions(repair.language()),
            json.writeValueAsString(LyricsSectionRepair.material(repair)), 4000, "missing_lyric_sections", schema);
        return LyricsSectionRepair.post(client, endpoint, key, body, repair, response -> {
            String content = outputText(response);
            validate(LyricsWritingPrompt.jsonObject(content), json.valueToTree(schema));
            return content;
        });
    }

    @Override public String correctMixedLanguage(SectionRepair repair) {
        String body = request(LyricsLanguageRepair.instructions(),
            json.writeValueAsString(LyricsLanguageRepair.material(repair)), 8000, null, null);
        return LyricsLanguageRepair.post(client, endpoint, key, body, repair, this::outputText);
    }

    private String request(String system, String material, int maxTokens, String schemaName, Map<String, Object> schema) {
        // Plain Chat plus local validation avoids depending on optional structured-output capabilities.
        if (schema != null) system += "\n\nReturn a single JSON object matching this output contract (" + schemaName + ").\nJSON Schema:\n"
            + json.writeValueAsString(schema);
        var body = new LinkedHashMap<String, Object>();
        body.put("model", model);
        body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", material)));
        body.put("thinking", Map.of("type", "disabled"));
        body.put("max_tokens", maxTokens);
        body.put("stream", false);
        return json.writeValueAsString(body);
    }

    /** Validates the object/string subset used by both shared song and missing-section schemas. */
    private static void validate(JsonNode value, JsonNode schema) {
        switch (schema.path("type").asText()) {
            case "object" -> {
                if (!value.isObject()) throw invalidResponse();
                var properties = schema.path("properties");
                for (var required : schema.path("required"))
                    if (!value.has(required.asText())) throw invalidResponse();
                for (var field : value.properties()) {
                    if (!properties.has(field.getKey())) throw invalidResponse();
                    validate(field.getValue(), properties.path(field.getKey()));
                }
            }
            case "string" -> {
                if (!value.isString() || value.asText().length() > schema.path("maxLength").asInt(Integer.MAX_VALUE))
                    throw invalidResponse();
                if (schema.has("enum")) {
                    boolean allowed = false;
                    for (var option : schema.path("enum")) if (option.equals(value)) allowed = true;
                    if (!allowed) throw invalidResponse();
                }
            }
            default -> throw new IllegalArgumentException("Unsupported lyrics output contract");
        }
    }

    private String outputText(String body) {
        var response = LyricsWritingPrompt.jsonObject(body);
        if (response.hasNonNull("error")) throw invalidResponse();
        var choice = response.path("choices").path(0);
        String finish = choice.path("finish_reason").asText("");
        var message = choice.path("message");
        var refusal = message.path("refusal");
        if ("content_filter".equals(finish) || !refusal.isMissingNode() && !refusal.isNull()
                && (!refusal.isString() || !refusal.asText().isBlank()))
            throw new DomainException("LYRICS_CONTENT_REJECTED", "这次内容暂时无法编写，请调整创作描述后再试；已有内容仍会保留。");
        if ("length".equals(finish)) throw LyricsWritingPrompt.truncated();
        if (!"stop".equals(finish) || !"assistant".equals(message.path("role").asText())
                || !message.path("content").isString() || message.path("content").asText().isBlank())
            throw invalidResponse();
        // reasoning_content and tool calls are never lyric text.
        return message.path("content").asText();
    }

    private void requireConfigured() {
        if (!isConfigured()) throw new DomainException("LYRICS_PROVIDER_UNAVAILABLE", "歌词生成暂不可用，请稍后再试或手动填写");
    }

    private static DomainException providerFailure(int status) {
        if (status == 401 || status == 403 || status == 404 || status == 429)
            return new DomainException("LYRICS_PROVIDER_REJECTED", "歌词服务暂时无法接受请求，请稍后再试；已有内容仍会保留。");
        if (status == 408 || status == 504) return LyricsSectionRepair.timedOut();
        if (status >= 500) return LyricsSectionRepair.unknownConnection();
        return new DomainException("LYRICS_PROVIDER_UNAVAILABLE", "歌词生成服务暂时不可用，请稍后再试；已有内容仍会保留。");
    }

    private static DomainException invalidResponse() {
        return new DomainException("LYRICS_RESPONSE_INVALID", "歌词生成结果不完整，请稍后重新发起；已有内容仍会保留。");
    }
}
