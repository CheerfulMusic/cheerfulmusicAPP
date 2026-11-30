package com.qingfeng.music.lyrics.playback;

import java.util.List;

/** Submission and polling are separate so a restart never loses an accepted provider task. */
public interface AudioTranscriptionProvider {
    boolean isConfigured();
    /** Persist this identity with a job; changing vendor/model must never redirect an old task. */
    default String providerId() { return "kie"; }
    default boolean supportsAlignment() { return false; }
    /** Recognize once, then match observed timestamps to the frozen authored transcript locally. */
    default boolean usesTranscriptMatching() { return false; }
    default int resultWaitSeconds() { return 1800; }
    String submit(String audioUrl);
    Result poll(String taskId);
    default Result start(Audio audio, java.util.function.Consumer<String> accepted) {
        accepted.accept(submit(audio.url()));
        return new Result("PENDING",List.of());
    }
    record Audio(String url,String lyrics,double duration,String contentType,Source source,String language) {
        public Audio(String url,String lyrics,double duration,String contentType,Source source){this(url,lyrics,duration,contentType,source,languageFor(lyrics));}
        public static String languageFor(String original){return original!=null&&!original.isBlank()&&!original.matches("(?s).*[\\p{IsHan}].*")?"en-US":"zh-CN";}
    }
    @FunctionalInterface interface Source { java.io.InputStream open() throws java.io.IOException; }
    /** Raw candidates are private audit material and must never be returned by public endpoints. */
    record Result(String state, List<PlaybackLyrics.Word> words,String candidate,double durationSeconds) {
        public Result(String state,List<PlaybackLyrics.Word> words) { this(state,words,null,0); }
        public Result(String state,List<PlaybackLyrics.Word> words,String candidate) { this(state,words,candidate,0); }
    }
    class Rejected extends RuntimeException {
        public final String code;
        public Rejected(String code) { super("音频识别服务明确拒绝请求"); this.code = code; }
    }
}
