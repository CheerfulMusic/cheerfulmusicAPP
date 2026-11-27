package com.qingfeng.music.infrastructure.provider;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

public final class QwenLyricsWriter extends ChatLyricsWriter {
    public QwenLyricsWriter(String key,String model){this(key,model,URI.create(QwenInspirationRewriter.QWEN_ENDPOINT));}
    public QwenLyricsWriter(String key,String model,URI endpoint){this(key,model,endpoint,client());}
    public QwenLyricsWriter(String key,String model,URI endpoint,HttpClient client){
        super(key,modelName(model),endpoint,client,null,Duration.ofSeconds(90),"QWEN");
    }
    public QwenLyricsWriter(String key,String model,URI endpoint,ArkTextFallback fallback,Duration timeout){
        super(key,modelName(model),endpoint,client(),fallback,timeout,"QWEN");
    }
    private static String modelName(String model){
        return model==null || model.isBlank() ? QwenInspirationRewriter.QWEN_MODEL : model;
    }
}
