package com.qingfeng.music.lyrics.playback;
import java.util.List;

public interface LyricsTimingProvider {
    boolean isConfigured();
    List<PlaybackLyrics.Word> fetch(String providerTaskId,String archivedAudioUrl);
    default boolean supportsQueue(String queue) {
        return com.qingfeng.music.generation.application.MusicAccounts.isSuno(queue);
    }
    default List<PlaybackLyrics.Word> fetch(String queue,String providerTaskId,String archivedAudioUrl) {
        return fetch(providerTaskId,archivedAudioUrl);
    }
    /** 服务明确返回失败，可由用户另行发起新请求；网络超时/响应未知不能自动重试。 */
    class Rejected extends RuntimeException {public Rejected(){super("歌词同步服务暂时不可用");}}
}
