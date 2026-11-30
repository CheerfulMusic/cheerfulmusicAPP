package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@RestController
@RequestMapping("/api/public/system")
public class SystemInfoController {
    private final MusicProvider musicProvider;
    private final Environment environment;
    private final LyricsWriter lyricsWriter;
    private final LyricsWriter customLyricsWriter;
    private final LyricsWriter quickLyricsWriter;
    public SystemInfoController(MusicProvider musicProvider, Environment environment, LyricsWriter lyricsWriter,
                                @Qualifier("customLyricsWriter") LyricsWriter customLyricsWriter,
                                @Qualifier("quickLyricsWriter") LyricsWriter quickLyricsWriter) {
        this.musicProvider = musicProvider;
        this.environment = environment;
        this.lyricsWriter = lyricsWriter;
        this.customLyricsWriter = customLyricsWriter;
        this.quickLyricsWriter = quickLyricsWriter;
    }

    @GetMapping("/info")
    public SystemInfo info() {
        boolean persisted=environment.acceptsProfiles(Profiles.of("mysql","test"));
        boolean lyricsEnabled=persisted&&environment.getProperty("qingfeng.lyrics.enabled",Boolean.class,false);
        boolean writing=lyricsEnabled&&lyricsWriter.isConfigured();
        boolean customWriting=lyricsEnabled&&customLyricsWriter.isConfigured();
        boolean music=persisted&&musicProvider.isConfigured()&&environment.getProperty("qingfeng.generation.enabled",Boolean.class,false);
        boolean quick=lyricsEnabled&&quickLyricsWriter.isConfigured()&&music&&environment.getProperty("qingfeng.quick.enabled",Boolean.class,true)&&com.qingfeng.music.server.config.QuickCreationConfiguration.acceptEnabled(environment);
        boolean photo=persisted&&com.qingfeng.music.server.config.LyricsCompositionConfiguration.photoLyricsConfigured(environment);
        boolean lyricSelectionRewrite = lyricsEnabled && com.qingfeng.music.server.config.LyricsCompositionConfiguration.lyricSelectionRewriteConfigured(environment);
        return new SystemInfo("青风音乐", "0.1.0-SNAPSHOT", persisted?"LOCAL_WORKFLOW_READY":"SCAFFOLD", new Capabilities(writing,music,persisted,persisted,quick,photo,customWriting,lyricSelectionRewrite));
    }

    public record SystemInfo(String name, String version, String stage, Capabilities capabilities) {}
    public record Capabilities(boolean lyricsGeneration, boolean musicGeneration, boolean giftSharing,boolean workPersistence,
                               boolean quickCreation,boolean photoLyrics,boolean customLyricsGeneration,boolean lyricSelectionRewrite) {
        public Capabilities(boolean lyricsGeneration,boolean musicGeneration,boolean giftSharing,boolean workPersistence,
                            boolean quickCreation,boolean photoLyrics,boolean customLyricsGeneration) {
            this(lyricsGeneration,musicGeneration,giftSharing,workPersistence,quickCreation,photoLyrics,customLyricsGeneration,false);
        }
    }
}
