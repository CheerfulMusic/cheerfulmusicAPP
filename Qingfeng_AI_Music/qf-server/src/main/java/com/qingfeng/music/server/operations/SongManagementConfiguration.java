package com.qingfeng.music.server.operations;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.web.RecommendationOssRedirect;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.context.ApplicationListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled",havingValue="true")
class SongManagementConfiguration {
    @Bean SongManagementCatalog songManagementCatalog(JdbcTemplate db,MediaApi media,MediaFileStore files,CoverApi covers,CoverFileStore coverFiles,PlaybackLyricsRepository timelines,RecommendationOssRedirect samples) {
        return new SongManagementCatalog(db,media,files,covers,coverFiles,timelines,samples);
    }
    @Bean SongAudioJobs songAudioJobs(JdbcTemplate db,PlatformTransactionManager manager){return new SongAudioJobs(db,new TransactionTemplate(manager),Clock.systemUTC());}
    @Bean SongAudioProcessor songAudioProcessor(SongManagementCatalog catalog,MediaFileStore files,SongAudioJobs jobs,AudioTranscriptionProvider transcription,Environment env) {
        return new SongAudioProcessor(catalog,files,jobs,transcription,Path.of(env.getProperty("qingfeng.media.staging-directory","./data/staging")).resolve("song-management"),
                env.getProperty("qingfeng.video.ffmpeg","ffmpeg"),env.getProperty("qingfeng.video.ffprobe","ffprobe"),
                env.getProperty("qingfeng.operations.songs.demucs-executable",""),env.getProperty("qingfeng.operations.songs.processing-enabled",Boolean.class,false),
                env.getProperty("qingfeng.operations.songs.separation-enabled",Boolean.class,false));
    }
    @Bean(destroyMethod="close") @Profile("!sg-reader")
    @ConditionalOnProperty(name={"qingfeng.operations.songs.worker-enabled","qingfeng.scheduling.enabled"},havingValue="true")
    SongWorker songWorker(SongAudioProcessor processor){return new SongWorker(processor);}
    @Bean ApplicationListener<ApplicationReadyEvent> startSongWorker(ObjectProvider<SongWorker> worker){return event->worker.ifAvailable(SongWorker::start);}
    static final class SongWorker implements AutoCloseable {
        private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"operations-song-worker");t.setDaemon(true);return t;});
        private final SongAudioProcessor processor;
        SongWorker(SongAudioProcessor processor){this.processor=processor;}
        void start(){executor.scheduleWithFixedDelay(()->{try{processor.processOnce();}catch(RuntimeException e){System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"song_worker_scan_failed type="+e.getClass().getSimpleName());}},2,2,TimeUnit.SECONDS);}
        @Override public void close(){executor.shutdownNow();}
    }
}
