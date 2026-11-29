package com.qingfeng.music.server.config;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.infrastructure.provider.QwenLyricsWriter;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.ChatPhotoLyricsWriter;
import com.qingfeng.music.infrastructure.persistence.lyrics.*;
import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
@Configuration(proxyBeanMethods=false)
public class LyricsCompositionConfiguration {
    @Bean InspirationRewriter inspirationRewriter(Environment env){return RewriteProviderSettings.writer(env);}
    // 无数据库的 local 演示环境没有积分账本，改写降级为不计费；mysql/test 下正常计费。
    @Bean InspirationRewriteService inspirationRewriteService(InspirationRewriter writer,Environment env,org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.credits.RewriteCharges> charges){return new InspirationRewriteService(writer,env.getProperty("qingfeng.inspiration.rewrite.enabled",Boolean.class,true),env.getProperty("qingfeng.inspiration.rewrite.concurrent-global",Integer.class,4),charges.getIfAvailable(() -> com.qingfeng.music.credits.RewriteCharges.FREE));}
    @Bean @Profile({"mysql","test"})
    LyricLineRewriteService lyricLineRewriteService(WorkApi works,Environment env){
        var writer=RewriteProviderSettings.writer(env).lyricLineMode();
        var previews=new InspirationRewriteService(writer,env.getProperty("qingfeng.lyrics.line-rewrite.enabled",Boolean.class,true),
            env.getProperty("qingfeng.lyrics.line-rewrite.concurrent-global",Integer.class,4));
        return new LyricLineRewriteService(works,previews,env.getProperty("qingfeng.lyrics.line-rewrite.per-creator-per-15-minutes",Integer.class,12));
    }
    @Bean @Profile({"mysql","test"})
    LyricSelectionRewriteService lyricSelectionRewriteService(WorkApi works, Environment env, com.qingfeng.music.credits.RewriteCharges charges) {
        var writer = RewriteProviderSettings.writer(env);
        var rewriter = new InspirationRewriteService(writer, env.getProperty("qingfeng.lyrics.enabled", Boolean.class, false),
            env.getProperty("qingfeng.inspiration.rewrite.concurrent-global", Integer.class, 4), charges);
        return new LyricSelectionRewriteService(works, rewriter);
    }
    public static boolean lyricSelectionRewriteConfigured(Environment env) {
        return RewriteProviderSettings.settings(env).keyConfigured();
    }
    @Bean LyricsWriter lyricsWriter(Environment env){
        return switch(env.getProperty("qingfeng.lyrics.provider","openai").trim().toLowerCase(java.util.Locale.ROOT)){
            case "openai" -> {
                var primary = openAiWriter(env);
                if (geminiEnabled(env)) yield FallbackLyricsWriter.beforeAcceptance(primary,gemini(env));
                var backup = qwenLyricsWriter(env);
                yield env.getProperty("qingfeng.lyrics.qwen-fallback-enabled",Boolean.class,true) && backup.isConfigured()
                    ? new FallbackLyricsWriter(primary,backup,backup.hasTimeoutFallback()) : primary;
            }
            case "qwen" -> qwenLyricsWriter(env);
            default -> throw new IllegalArgumentException("Unsupported qingfeng.lyrics.provider; use openai or qwen");
        };
    }
    @Bean(defaultCandidate=false)
    LyricsWriter customLyricsWriter(Environment env){
        if (geminiEnabled(env)) return FallbackLyricsWriter.beforeAcceptance(openAiWriter(env),gemini(env));
        var backup = qwenLyricsWriter(env);
        return new FallbackLyricsWriter(openAiWriter(env),backup,backup.hasTimeoutFallback());
    }
    private static boolean geminiEnabled(Environment env) {
        return env.getProperty("qingfeng.lyrics.gemini-fallback-enabled",Boolean.class,false);
    }

    @Bean @Profile({"mysql","test"})
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="qingfeng.ai.capacity.text.staged-enabled",havingValue="true")
    com.qingfeng.music.server.ai.SummitLyrics summitLyrics(JdbcTemplate db,
            org.springframework.transaction.PlatformTransactionManager manager, Environment env,
            com.qingfeng.music.server.ai.AiTextQuota quota) {
        if (!"openai".equalsIgnoreCase(env.getProperty("qingfeng.lyrics.provider","openai")))
            throw new IllegalArgumentException("Staged lyrics requires the OpenAI primary route");
        var primary=stagedRoute(env,"openai",openAiWriter(env),OpenAiLyricsWriter.DEFAULT_MODEL,
            "https://api.openai.com/v1/responses");
        var backup=geminiEnabled(env) ? stagedRoute(env,"gemini",gemini(env),"gemini-3.8-flash",
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions") : null;
        return new com.qingfeng.music.server.ai.SummitLyrics(db,manager,quota,primary,backup,
            env.getProperty("qingfeng.ai.capacity.text.gemini-share-percent",Integer.class,0),
            env.getProperty("qingfeng.ai.capacity.text.max-stage-attempts",Integer.class,3),
            env.getProperty("qingfeng.ai.capacity.text.accept-new",Boolean.class,true));
    }

    private static com.qingfeng.music.server.ai.SummitLyrics.Route stagedRoute(Environment env,String name,
            LyricsWriter writer,String standardModel,String endpoint) {
        if (!writer.isConfigured()) throw new IllegalArgumentException("Missing credentials for staged lyric route " + name);
        String prefix="qingfeng.ai.capacity.text."+name+".";
        return new com.qingfeng.music.server.ai.SummitLyrics.Route(name,
            env.getProperty("qingfeng.providers."+name+".model",standardModel),URI.create(endpoint),writer,
            env.getProperty(prefix+"song-reserve",Long.class,48000L),
            env.getProperty(prefix+"review-reserve",Long.class,20000L));
    }

    private static LyricsWriter gemini(Environment env) {
        if (!env.getProperty("qingfeng.ai.capacity.enabled",Boolean.class,false))
            throw new IllegalArgumentException("Gemini fallback requires durable lyrics admission and quota accounting");
        for (String dimension:java.util.List.of("rpm","tpm","daily-requests")) {
            if (env.getProperty("qingfeng.ai.capacity.text.gemini."+dimension,Long.class,0L)<1)
                throw new IllegalArgumentException("Missing project-specific Gemini quota: "+dimension);
        }
        String key=env.getProperty("qingfeng.providers.gemini.api-key",env.getProperty("GEMINI_API_KEY",""));
        if(key.isBlank())throw new IllegalArgumentException("Gemini fallback needs a configured API key");
        return new com.qingfeng.music.infrastructure.provider.GeminiLyricsWriter(key,
            env.getProperty("qingfeng.providers.gemini.model","gemini-3.8-flash"));
    }

    private static String openAiKey(Environment env){
        return env.getProperty("qingfeng.providers.openai.api-key",env.getProperty("OPENAI_API_KEY",""));
    }
    private static OpenAiLyricsWriter openAiWriter(Environment env){
        return new OpenAiLyricsWriter(openAiKey(env),
            env.getProperty("qingfeng.providers.openai.model",OpenAiLyricsWriter.DEFAULT_MODEL),
            env.getProperty("qingfeng.providers.openai.proxy-url",""));
    }
    public static boolean photoLyricsConfigured(Environment env){
        return env.getProperty("qingfeng.lyrics.photo.enabled",Boolean.class,false)
            && (!arkPhotoKey(env).isBlank() || !qwenPhotoKey(env).isBlank());
    }
    @Bean @Profile({"mysql","test"})
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="qingfeng.lyrics.photo.enabled",havingValue="true")
    PhotoLyricsWriter photoLyricsWriter(Environment env){
        String arkKey = arkPhotoKey(env);
        String qwenKey = qwenPhotoKey(env);
        var doubao = arkKey.isBlank() ? null : ChatPhotoLyricsWriter.doubao(arkKey,
            env.getProperty("qingfeng.lyrics.photo.doubao-model", ChatPhotoLyricsWriter.DOUBAO_MODEL));
        String qwenEndpoint = env.getProperty("qingfeng.lyrics.photo.qwen-endpoint", RewriteProviderSettings.endpoint(env));
        var qwen = qwenKey.isBlank() ? null : ChatPhotoLyricsWriter.qwen(qwenKey,
            env.getProperty("qingfeng.lyrics.photo.qwen-model", ChatPhotoLyricsWriter.QWEN_MODEL), URI.create(qwenEndpoint));
        if (doubao == null) return qwen;
        return qwen == null ? doubao : new FallbackPhotoLyricsWriter(doubao, qwen);
    }
    private static String arkPhotoKey(Environment env) {
        return env.getProperty("qingfeng.providers.ark.api-key", env.getProperty("ARK_API_KEY", "")).trim();
    }
    private static String qwenPhotoKey(Environment env) {
        String key = env.getProperty("qingfeng.lyrics.photo.qwen-api-key");
        if (key != null) return key.trim();
        return env.containsProperty("qingfeng.lyrics.photo.qwen-endpoint") ? "" : RewriteProviderSettings.key(env);
    }
    private QwenLyricsWriter qwenLyricsWriter(Environment env){
        String key = RewriteProviderSettings.key(env);
        String model = RewriteProviderSettings.model(env);
        URI endpoint = URI.create(RewriteProviderSettings.endpoint(env));
        var fallback = key.isBlank() ? null : ArkTextFallbackSettings.configured(env);
        return fallback == null ? new QwenLyricsWriter(key, model, endpoint)
            : new QwenLyricsWriter(key, model, endpoint, fallback,
                Duration.ofMillis(env.getProperty("qingfeng.lyrics.qwen-timeout-ms", Long.class, 25_000L)));
    }
    @Bean @Profile({"mysql","test"}) CompositionRequests compositionRequests(JdbcTemplate jdbc,com.qingfeng.music.usage.UsageBudget budget,org.springframework.transaction.PlatformTransactionManager manager,com.qingfeng.music.credits.CreditsLedger credits,com.qingfeng.music.credits.CreditConsumptions consumptions,com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance){return new JdbcCompositionRequests(jdbc,budget,new org.springframework.transaction.support.TransactionTemplate(manager),credits,consumptions,lyricFreeAllowance);}
    @Bean @Profile({"mysql","test"}) LyricsCompositionService lyricsCompositionService(WorkApi works,LyricsApi lyrics,LyricsMapper mapper,LyricsWriter writer,
            @Qualifier("customLyricsWriter") LyricsWriter customWriter,CompositionRequests requests,Environment env,
            com.qingfeng.music.settings.MusicSettings settings,com.qingfeng.music.settings.CreativePlan.Repository plans,
            org.springframework.beans.factory.ObjectProvider<PhotoLyricsWriter> photos,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.ai.LyricsCapacityHandler> queue){
        var service = new LyricsCompositionService(works,lyrics,new MyBatisLyricsRepository(mapper),writer,customWriter,requests,env.getProperty("qingfeng.lyrics.enabled",Boolean.class,false))
            .withCreativePlans(settings,plans).withPhotoWriter(photos.getIfAvailable());
        if (env.getProperty("qingfeng.ai.capacity.enabled", Boolean.class, false)) {
            service.withQueue((owner, work, key, command, images) -> queue.getObject().compose(owner, work, key, command, images));
            service.withWorkflowSubmission((owner, work, key, command) -> queue.getObject().submit(owner, work, key, command, java.util.List.of()));
        }
        return service;
    }
}
