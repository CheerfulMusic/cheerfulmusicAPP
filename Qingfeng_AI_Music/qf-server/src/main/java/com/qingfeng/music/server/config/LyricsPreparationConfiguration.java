package com.qingfeng.music.server.config;

import com.qingfeng.music.infrastructure.provider.KieAudioTranscriptionProvider;
import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import com.qingfeng.music.infrastructure.provider.ArkAudioLyricsProvider;
import com.qingfeng.music.infrastructure.provider.DoubaoRecordingLyricsProvider;
import com.qingfeng.music.infrastructure.provider.DoubaoSubtitleProvider;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@Profile({"mysql","test"})
public class LyricsPreparationConfiguration {
    @Bean AudioTranscriptionProvider audioTranscriptionProvider(Environment env,KieRequestLimiter limiter) {
        return switch(env.getProperty("qingfeng.lyrics.preparation.fallback-provider","kie")) {
            case "kie" -> kie(env,limiter);
            case "doubao-asr" -> recording(env);
            case "doubao-subtitle" -> subtitle(env);
            case "ark" -> ark(env);
            default -> throw new IllegalArgumentException("未知的歌词自动兜底通道");
        };
    }
    private static AudioTranscriptionProvider kie(Environment env,KieRequestLimiter limiter) {
        return new KieAudioTranscriptionProvider(env.getProperty("qingfeng.lyrics.preparation.transcription-api-key",
                env.getProperty("qingfeng.providers.kie.api-key","")),limiter::beforeCreate,limiter::beforeRead);
    }
    private static AudioTranscriptionProvider recording(Environment env) {
        if(!DoubaoRecordingLyricsProvider.RESOURCE.equals(env.getProperty("qingfeng.lyrics.preparation.doubao.resource-id",DoubaoRecordingLyricsProvider.RESOURCE)))
            throw new IllegalArgumentException("歌词兜底目前只支持录音识别 2.0 标准版");
        return new DoubaoRecordingLyricsProvider(env.getProperty("qingfeng.lyrics.preparation.doubao.api-key",""));
    }
    private static AudioTranscriptionProvider subtitle(Environment env) {
        return new DoubaoSubtitleProvider(env.getProperty("qingfeng.lyrics.preparation.doubao.app-id",""),
                env.getProperty("qingfeng.lyrics.preparation.doubao.access-token",""));
    }
    private static AudioTranscriptionProvider ark(Environment env) {
        return new ArkAudioLyricsProvider(env.getProperty("qingfeng.providers.ark.api-key",""),
                env.getProperty("qingfeng.lyrics.preparation.ark.model","doubao-seed-2-1-lite-260915"));
    }
    @Bean LyricsPreparation lyricsPreparation(JdbcTemplate db,PlatformTransactionManager manager,
            PlaybackLyricsRepository timelines,LyricsTimingProvider original,AudioTranscriptionProvider transcription,
            Environment env,MediaApi media,KieRequestLimiter limiter) {
        var tx=new TransactionTemplate(manager);tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return new LyricsPreparation(db,tx,timelines,original,transcription,
                // Count/audio budgets apply to fallback submissions, not native timestamp reads.
                env.getProperty("qingfeng.lyrics.preparation.daily-limit",Integer.class,40),
                env.getProperty("qingfeng.lyrics.preparation.transcription-fallback-enabled",Boolean.class,true))
                .withDailySeconds(env.getProperty("qingfeng.lyrics.preparation.daily-audio-seconds",Double.class,7200D))
                .withFallbackProviders(java.util.List.of(kie(env,limiter),recording(env),subtitle(env),ark(env)))
                .withArchivedAudio((work,asset)->media.open(ownerOf(db,work),work,asset))
                .withArchivedAudioUrl((work,asset)->media.temporaryReadUrl(ownerOf(db,work),work,asset,java.time.Instant.now().plusSeconds(21500))
                        .orElseThrow(()->new AudioTranscriptionProvider.Rejected("ARCHIVED_CLOUD_AUDIO_REQUIRED")));
    }
    private static String ownerOf(JdbcTemplate db,String work){
        return db.queryForObject("SELECT owner_id FROM music_work WHERE id=? AND deleted_at IS NULL",String.class,work);
    }
    @Bean
    @Profile("!sg-reader")
    @ConditionalOnProperty(name={"qingfeng.lyrics.preparation.enabled","qingfeng.lyrics.preparation.scheduler-enabled"},havingValue="true")
    PreparationScheduler lyricsPreparationScheduler(LyricsPreparation preparation,Environment env) {
        return new PreparationScheduler(preparation,
                env.getProperty("qingfeng.lyrics.preparation.delay-ms",Long.class,5000L),
                env.getProperty("qingfeng.lyrics.preparation.initial-delay-ms",Long.class,30000L),
                env.getProperty("qingfeng.lyrics.preparation.backfill-published",Boolean.class,true),
                env.getProperty("qingfeng.lyrics.timing.enabled",Boolean.class,true));
    }
    /** A private executor avoids becoming the default scheduler of music/payment workers. */
    static final class PreparationScheduler implements org.springframework.context.SmartLifecycle {
        private final LyricsPreparation worker;
        private final long delay,initialDelay;
        private final boolean backfillPublished,enabled;
        private java.util.concurrent.ScheduledExecutorService executor;
        private volatile boolean running;
        PreparationScheduler(LyricsPreparation worker,long delay,long initialDelay,boolean backfillPublished,boolean enabled){
            this.worker=worker;this.delay=Math.max(1000,delay);this.initialDelay=Math.max(1000,initialDelay);
            this.backfillPublished=backfillPublished;this.enabled=enabled;
        }
        public synchronized void start(){
            if(running)return;
            executor=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{var thread=new Thread(r,"lyrics-preparation");thread.setDaemon(true);return thread;});
            running=true;
            executor.scheduleWithFixedDelay(()->{
                try{if(enabled&&worker.schemaAvailable()){worker.enqueueNew(25,backfillPublished);worker.processOnce();}}
                catch(RuntimeException error){org.slf4j.LoggerFactory.getLogger(PreparationScheduler.class).warn("Lyrics preparation scan failed: {}",error.getClass().getSimpleName());}
            },initialDelay,delay,java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        public synchronized void stop(){running=false;if(executor!=null)executor.shutdownNow();}
        public boolean isRunning(){return running;}
    }
}
