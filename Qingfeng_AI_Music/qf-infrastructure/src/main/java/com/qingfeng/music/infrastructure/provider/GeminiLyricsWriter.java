package com.qingfeng.music.infrastructure.provider;

import java.net.URI;
import java.time.Duration;

/** Uses Google's Chat Completions endpoint with the same lyric structure and review contracts. */
public final class GeminiLyricsWriter extends ChatLyricsWriter {
    public GeminiLyricsWriter(String key,String model) {
        super(key,model,URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"),
            client(),null,Duration.ofSeconds(90),"GEMINI");
        if (model.isBlank()) throw new IllegalArgumentException("Gemini model is required");
    }
}
