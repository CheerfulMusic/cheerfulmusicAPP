package com.qingfeng.music.server.config;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.usage.UsageBudget;
import com.qingfeng.music.infrastructure.persistence.lyrics.JdbcPlaybackLyricsRepository;
import com.qingfeng.music.infrastructure.provider.KieLyricsTimingProvider;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"})
public class PlaybackLyricsConfiguration {
    @Bean LyricsTimingProvider lyricsTimingProvider(Environment env,KieMusicAccounts accounts) {
        String mode=env.getProperty("qingfeng.providers.kie.lyrics-timing-mode","compatible");
        var clients=new java.util.LinkedHashMap<String,LyricsTimingProvider>();
        for (var account:accounts.all()) {
            clients.put(account.queue(),new KieLyricsTimingProvider(account.key(),mode)
                .withRequestLimits(account.limiter()::beforeCreate,account.limiter()::beforeRead));
        }
        return new LyricsTimingProvider() {
            public boolean isConfigured(){return clients.get("kie-suno").isConfigured();}
            public boolean supportsQueue(String queue){
                return clients.containsKey(com.qingfeng.music.generation.application.MusicAccounts.musicQueue(queue));
            }
            public java.util.List<PlaybackLyrics.Word> fetch(String task,String audio){
                return clients.get("kie-suno").fetch(task,audio);
            }
            public java.util.List<PlaybackLyrics.Word> fetch(String queue,String task,String audio){
                var client=clients.get(com.qingfeng.music.generation.application.MusicAccounts.musicQueue(queue));
                if(client==null)throw new IllegalStateException("原曲账号未配置");
                return client.fetch(task,audio);
            }
        };
    }
    @Bean PlaybackLyricsRepository playbackLyricsRepository(JdbcTemplate jdbc,PlatformTransactionManager manager,UsageBudget budget){var tx=new TransactionTemplate(manager);tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);return new JdbcPlaybackLyricsRepository(jdbc,tx,budget);}
    @Bean PlaybackLyricsService playbackLyricsService(MediaApi media,PlaybackLyricsRepository repository,LyricsTimingProvider provider,
            Environment env,com.qingfeng.music.server.lyrics.LyricsPreparation preparation,UsageBudget budget, com.qingfeng.music.server.download.MusicMembershipAccess access){
        boolean writable=!env.acceptsProfiles(org.springframework.core.env.Profiles.of("sg-reader"));
        boolean useQueue=writable&&env.getProperty("qingfeng.lyrics.preparation.enabled",Boolean.class,false);
        return new PlaybackLyricsService(media,repository,provider,writable&&env.getProperty("qingfeng.lyrics.timing.enabled",Boolean.class,true),
            (owner,source,key)->useQueue&&preparation.enqueueInteractive(owner,source,key,budget),access::requireAdjustmentAccess);
    }
}
