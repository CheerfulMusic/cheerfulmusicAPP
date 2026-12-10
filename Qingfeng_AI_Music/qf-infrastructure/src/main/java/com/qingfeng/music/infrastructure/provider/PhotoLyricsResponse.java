package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.lyrics.application.LyricsFormatting;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A single photo-model reply; diagnostics contain metadata, never the reply or parser message. */
final class PhotoLyricsResponse {
    private static final System.Logger LOG = System.getLogger(PhotoLyricsResponse.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final tools.jackson.databind.ObjectReader READER = JSON.reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Set<String> FINISH_REASONS = Set.of("stop", "length", "content_filter", "tool_calls", "function_call");
    private final String provider, model, work, stage;
    private final LyricsWireJournal.Reply reply;
    private String receipt, finish = "UNKNOWN", part = "ENVELOPE", value;

    PhotoLyricsResponse(String provider, String model, String work, String stage, LyricsWireJournal.Reply reply) {
        this.provider = provider;
        this.model = model;
        this.work = work;
        this.stage = stage;
        this.reply = reply;
        this.receipt = reply.receipt();
        this.value = reply.body();
    }

    <T> T read(Function<PhotoLyricsResponse, T> decode) {
        try {
            return decode.apply(this);
        } catch (JacksonException invalid) {
            var location = invalid.getLocation();
            report("LYRICS_RESPONSE_FORMAT", invalid.getClass().getSimpleName(),
                location.getCharOffset(), location.getLineNr(), location.getColumnNr());
            throw LyricsWritingPrompt.invalidFormat();
        } catch (DomainException invalid) {
            report(invalid.code(), "CONTRACT", -1, -1, -1);
            throw invalid;
        }
    }

    String text() {
        var envelope = object(reply.body());
        if (receipt == null || receipt.isBlank()) receipt = envelope.path("id").asText("");
        var choice = envelope.path("choices").path(0);
        String reason = choice.path("finish_reason").asText("");
        finish = FINISH_REASONS.contains(reason) ? reason : "UNKNOWN";
        var message = choice.path("message");
        if ("content_filter".equals(reason)
                || message.path("refusal").isString() && !message.path("refusal").asText().isBlank())
            throw new DomainException("LYRICS_PROVIDER_UNAVAILABLE", "这次照片素材暂时无法用于写词，请调整后再试。");
        if ("length".equals(reason)) throw LyricsWritingPrompt.truncated();
        if (!"stop".equals(reason) || !message.path("content").isString()) throw incomplete();
        value = message.path("content").asText();
        part = "CONTENT";
        return value;
    }

    JsonNode contentObject(String content, Map<String, Object> schema) {
        part = "CONTENT";
        value = content;
        var parsed = object(LyricsFormatting.unwrap(content));
        if (schema != null) validate(parsed, JSON.valueToTree(schema));
        return parsed;
    }

    private static JsonNode object(String text) {
        var parsed = READER.readTree(text);
        if (parsed == null || !parsed.isObject()) throw LyricsWritingPrompt.invalidFormat();
        return parsed;
    }

    static Map<String, Object> strictFormat(String name, Map<String, Object> schema) {
        return Map.of("type", "json_schema", "json_schema", Map.of(
            "name", name, "strict", true, "schema", structuralSchema(schema)));
    }

    private static Map<String, Object> structuralSchema(Map<?, ?> schema) {
        // Send the provider's structural subset; existing size limits are enforced locally below.
        var result = new LinkedHashMap<String, Object>();
        schema.forEach((key, value) -> {
            if (!"maxLength".equals(key)) result.put(key.toString(),
                value instanceof Map<?, ?> nested ? structuralSchema(nested) : value);
        });
        return result;
    }

    private static void validate(JsonNode value, JsonNode schema) {
        if ("object".equals(schema.path("type").asText())) {
            var properties = schema.path("properties");
            if (!value.isObject() || value.size() != properties.size()) throw incomplete();
            for (var field : properties.properties()) {
                if (!value.has(field.getKey())) throw incomplete();
                validate(value.path(field.getKey()), field.getValue());
            }
        } else if ("string".equals(schema.path("type").asText())) {
            if (!value.isString() || value.asText().length() > schema.path("maxLength").asInt(Integer.MAX_VALUE))
                throw incomplete();
            if (schema.has("enum")) {
                boolean allowed = false;
                for (var option : schema.path("enum")) if (option.equals(value)) allowed = true;
                if (!allowed) throw incomplete();
            }
        } else throw new IllegalArgumentException("Unsupported photo lyrics schema");
    }

    private void report(String code, String type, long offset, int line, int column) {
        LOG.log(System.Logger.Level.WARNING,
            "Photo lyrics response rejected: provider={0}, model={1}, work={2}, stage={3}, part={4}, status={5}, receipt={6}, finish={7}, code={8}, type={9}, offset={10}, line={11}, column={12}, chars={13}, sha256={14}",
            safe(provider), safe(model), safe(work), stage, part, reply.statusCode(), safe(receipt), finish,
            code, type, offset, line, column, value.length(), sha256(value));
    }

    private static String safe(String text) {
        return text != null && text.matches("[A-Za-z0-9_.:-]{1,160}") ? text : "UNKNOWN";
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static DomainException incomplete() {
        return new DomainException("LYRICS_RESPONSE_INVALID", "照片歌词结果不完整，请稍后重新生成。");
    }
}
