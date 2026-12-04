package com.qingfeng.music.server.config;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.LyricsService;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.sharing.application.SharingService;
import com.qingfeng.music.infrastructure.persistence.lyrics.*;
import com.qingfeng.music.infrastructure.persistence.media.*;
import com.qingfeng.music.infrastructure.persistence.sharing.*;
import com.qingfeng.music.infrastructure.storage.LocalMediaFileStore;
import java.nio.file.Path;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods=false)
@Profile({"mysql","test"})
public class GiftConfiguration {
 @Bean com.qingfeng.music.generation.api.GenerationApi generationApi(WorkApi works,LyricsApi lyrics,
         com.qingfeng.music.generation.application.port.MusicProvider provider,
         com.qingfeng.music.infrastructure.persistence.generation.TaskMapper mapper,
         com.qingfeng.music.generation.application.ExecutionRepository execution,
         com.qingfeng.music.usage.UsageBudget budget,com.qingfeng.music.settings.MusicSettings settings,
         com.qingfeng.music.events.DurableEvents events,
         com.qingfeng.music.generation.application.AudioReferenceClips audioReferences, MediaService archive,
         org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs> coverJobs,
         @Value("${qingfeng.generation.enabled:false}")boolean enabled){
  var service=new com.qingfeng.music.generation.application.GenerationService(works,lyrics,provider,
          new com.qingfeng.music.infrastructure.persistence.generation.MyBatisTaskRepository(mapper),execution,enabled,budget)
          .withSettings(settings).withEvents(events).withAudioReferences(audioReferences).withArchive(archive);
  coverJobs.ifAvailable(jobs->service.withAutomaticCover(jobs::enqueue));
  return service;
 }
 @Bean LyricsApi lyricsApi(WorkApi works,LyricsMapper mapper,com.qingfeng.music.agent.retrieval.SemanticIndexQueue index){return new LyricsService(works,new MyBatisLyricsRepository(mapper),index);}
 @Bean MediaService mediaApi(WorkApi works,MediaMapper mapper,com.qingfeng.music.media.application.MediaFileStore files,org.springframework.transaction.PlatformTransactionManager manager,@Value("${qingfeng.media.creator-capacity-bytes:1073741824}")long capacity,com.qingfeng.music.server.web.GuestAudioPreviews previews,org.springframework.core.env.Environment env){
  var service=new MediaService(works,new MyBatisMediaRepository(mapper,manager),files,capacity);
  if(env.getProperty("qingfeng.listening.guest-preview.enabled",Boolean.class,!env.matchesProfiles("test"))
      &&env.getProperty("qingfeng.listening.prewarm.enabled",Boolean.class,true))service.onArchived(previews::warm);
  return service;
 }
 @Bean SharingApi sharingApi(WorkApi works,LyricsApi lyrics,MediaService media,ShareMapper mapper,com.qingfeng.music.cover.api.SharedCoverAccess covers){return new SharingService(works,lyrics,media,new MyBatisShareRepository(mapper),media,covers);}
}
