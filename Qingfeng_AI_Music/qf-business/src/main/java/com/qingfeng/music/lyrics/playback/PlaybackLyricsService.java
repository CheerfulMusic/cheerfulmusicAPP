package com.qingfeng.music.lyrics.playback;

import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.common.exception.DomainException;
import java.time.*;
import java.util.List;

public final class PlaybackLyricsService {
    @FunctionalInterface
    public interface Queue {
        /** True when the queue handled the request, including an existing or settled job. */
        boolean handle(String owner,PlaybackLyricsRepository.Source source,String key);
    }
    private final MediaApi media;
    private final PlaybackLyricsRepository repository;
    private final LyricsTimingProvider provider;
    private final boolean enabled;
    private final Queue queue;
    private final java.util.function.BiConsumer<String,String> adjustmentAccess;
    public PlaybackLyricsService(MediaApi media,PlaybackLyricsRepository repository,LyricsTimingProvider provider,boolean enabled){
        this(media,repository,provider,enabled,(owner,source,key)->false);
    }
    public PlaybackLyricsService(MediaApi media,PlaybackLyricsRepository repository,LyricsTimingProvider provider,boolean enabled,Queue queue){
        this(media,repository,provider,enabled,queue,(owner,work)->{});
    }
    public PlaybackLyricsService(MediaApi media,PlaybackLyricsRepository repository,LyricsTimingProvider provider,
                                 boolean enabled,Queue queue,java.util.function.BiConsumer<String,String> adjustmentAccess){
        this.media=media;this.repository=repository;this.provider=provider;this.enabled=enabled;this.queue=queue;
        this.adjustmentAccess=adjustmentAccess;
    }
    public PlaybackLyrics.Snapshot get(String owner,String work,String asset){
        media.get(owner,work,asset);
        var source=repository.source(work,asset).orElseThrow(()->new DomainException("MEDIA_NOT_FOUND","音频不存在"));
        repository.expire(asset,Instant.now().minusSeconds(PlaybackLyricsRepository.FETCH_TIMEOUT_SECONDS));
        var stored=repository.find(asset);
        String state=stored.map(PlaybackLyricsRepository.Stored::status).orElse("NOT_REQUESTED");
        var lines=stored.filter(s->s.status().equals("READY")).map(s->PlaybackLyrics.lines(s.words())).orElse(List.of());
        boolean suno=provider.supportsQueue(source.provider());
        boolean available=enabled&&provider.isConfigured()&&suno&&source.providerTaskId()!=null&&source.audioUrl()!=null;
        return new PlaybackLyrics.Snapshot(state,source.lyrics()==null?"":source.lyrics(),lines,available);
    }
    public PlaybackLyrics.Snapshot sync(String owner,String work,String asset,String key){
        adjustmentAccess.accept(owner,work);
        var snapshot=get(owner,work,asset);
        if(key==null||!key.matches("[0-9a-fA-F-]{36}"))throw new DomainException("INVALID_REQUEST_KEY","请提供有效的请求标识");
        if(snapshot.status().equals("READY"))return snapshot;
        if(!snapshot.canSync())throw new DomainException("LYRICS_TIMING_UNAVAILABLE","这首音频暂不支持获取同步歌词");
        var source=repository.source(work,asset).orElseThrow();
        if(queue.handle(owner,source,key))return get(owner,work,asset);
        if(!repository.claim(owner,source,key))return get(owner,work,asset);
        try{
            var words=provider.fetch(source.provider(),source.providerTaskId(),source.audioUrl());
            String state=PlaybackLyrics.lines(words).isEmpty()?"EMPTY":"READY";
            repository.finish(asset,key,state,words);
        }catch(LyricsTimingProvider.Rejected known){repository.finish(asset,key,"FAILED",List.of());}
        catch(RuntimeException unknown){repository.finish(asset,key,"UNKNOWN",List.of());}
        return get(owner,work,asset);
    }
}
