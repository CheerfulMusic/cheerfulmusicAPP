package com.qingfeng.music.generation.application.port;

import com.qingfeng.music.generation.domain.GenerationStatus;

/** 供应商适配实现位于 infrastructure；业务不依赖供应商DTO。 */
public interface MusicProvider {
    String name();
    boolean isConfigured();
    Submission submit(Request request, String idempotencyKey);
    default boolean supportsAudioReference() { return false; }
    default Submission submitWithReference(Request request, String idempotencyKey, java.net.URI uploadUrl, double weight) {
        throw new NotSubmitted("AUDIO_REFERENCE_UNAVAILABLE");
    }
    Result query(String providerTaskId);
    default void validate(Request request) { }
    /** 纯本地展开描述，不能发起网络调用或改变歌词。 */
    default Request prepare(Request request){return request;}
    default com.qingfeng.music.settings.MusicPromptLimits limits(){return com.qingfeng.music.settings.MusicPromptLimits.suno();}
    /** 只控制新任务准入；服务降级时仍允许查询与下载已有任务。 */
    default void checkAdmission() { }
    default boolean supportsSectionEditing(){return false;}
    default Submission replace(Request request,Replacement replacement,String requestKey){throw new Rejected();}
    /** 只读补齐旧歌曲标识，必须与已归档的音频地址匹配。 */
    default AudioInfo sourceInfo(String task,String archivedUrl){return null;}
    enum VocalAdjustment {
        HIGHER, LOWER, RISING_END, FALLING_END,
        SOFTER, STRONGER, LONGER_END, MORE_CONNECTED, SPEECH_LIKE
    }
    record Replacement(String taskId,String audioId,double start,double end,String lyrics,VocalAdjustment vocalAdjustment){
        public Replacement(String taskId,String audioId,double start,double end,String lyrics){
            this(taskId,audioId,start,end,lyrics,null);
        }
    }
    record AudioInfo(String audioId,double duration,String audioUrl){}

    /** 只有供应商明确拒绝且确定未受理才可使用；超时/断连必须视为提交结果未知。 */
    class Rejected extends RuntimeException {
        private final String code;
        public Rejected(){this("PROVIDER_REJECTED");}
        private final java.time.Duration retryAfter;
        public Rejected(String code){this(code,null);}
        public Rejected(String code,java.time.Duration retryAfter){super("供应商明确拒绝请求");this.code=code;this.retryAfter=retryAfter;}
        public java.time.Duration retryAfter(){return retryAfter;}
        public String code(){return code;}
    }
    class QueryRateLimited extends RuntimeException {
        private final java.time.Duration retryAfter;
        public QueryRateLimited(java.time.Duration retryAfter){super("供应商要求暂停查询");this.retryAfter=retryAfter;}
        public java.time.Duration retryAfter(){return retryAfter;}
    }
    /** 仅在可证明尚未发出HTTP请求时使用，不能用于超时、断连或5xx。 */
    class NotSubmitted extends RuntimeException {
        private final String code;
        public NotSubmitted(String code){super("尚未向音乐服务提交");this.code=code;}
        public String code(){return code;}
    }

    record Request(String title, String confirmedLyrics, String style,String vocalGender,String negativeTags,boolean preparedStyle) {
        public Request{negativeTags=negativeTags==null?"":negativeTags;vocalGender=com.qingfeng.music.work.api.VocalGender.normalize(vocalGender);}
        public Request(String title,String confirmedLyrics,String style,String vocalGender){this(title,confirmedLyrics,style,vocalGender,"",false);}
        public Request(String title,String confirmedLyrics,String style){this(title,confirmedLyrics,style,"AUTO");}
    }
    record Submission(String providerTaskId) {}
    record Result(String providerTaskId, GenerationStatus status, String temporaryAudioUrl,AudioInfo audioInfo,java.util.List<AudioInfo> candidates) {
        public Result {candidates=candidates==null?java.util.List.of():java.util.List.copyOf(candidates);}
        public Result(String task,GenerationStatus status,String url,AudioInfo info){this(task,status,url,info,java.util.List.of());}
        public Result(String task,GenerationStatus status,String url){this(task,status,url,null);}
    }
}
