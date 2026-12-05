package com.qingfeng.music.server.config;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.infrastructure.provider.QwenLyricsWriter;
import com.qingfeng.music.infrastructure.provider.GeminiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.AiModelUsage;
import com.qingfeng.music.server.ai.AiTextQuota;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.BytePlusLyricsWriter;
import com.qingfeng.music.infrastructure.provider.ChatPhotoLyricsWriter;
import com.qingfeng.music.infrastructure.persistence.lyrics.*;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
@Configuration(proxyBeanMethods=false)
public class LyricsCompositionConfiguration {
    private static final String OPENAI_ENDPOINT = "https://api.openai.com/v1/responses";
    private static final String BYTEPLUS_ENDPOINT = "https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions";
    private static final String GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String PREVIOUS_OPENAI_MODEL = "gpt-6.1-sol";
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
        if (seedFallbackEnabled(env)) {
            if (!"openai".equalsIgnoreCase(env.getProperty("qingfeng.lyrics.provider","openai").trim()))
                throw new IllegalArgumentException("Seed lyric fallback requires the OpenAI primary route");
            var primary=openAiWriter(env);
            if (!primary.isConfigured()) throw new IllegalArgumentException("Seed lyric fallback requires an OpenAI API key");
            return FallbackLyricsWriter.onProviderCapacity(primary,bytePlusWriter(env),seedPrimaryTimeout(env));
        }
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
    LyricsWriter quickLyricsWriter(Environment env, LyricsWriter lyricsWriter) {
        return !seedFallbackEnabled(env) && geminiPrimaryEnabled(env, "quick") ? geminiPrimaryWriter(env) : lyricsWriter;
    }

    @Bean(defaultCandidate=false)
    LyricsWriter customLyricsWriter(Environment env, LyricsWriter lyricsWriter){
        if (seedFallbackEnabled(env)) return lyricsWriter;
        if (geminiPrimaryEnabled(env, "custom")) return geminiPrimaryWriter(env);
        if (geminiEnabled(env)) return FallbackLyricsWriter.beforeAcceptance(openAiWriter(env),gemini(env));
        if (env.getProperty("qingfeng.singer.limited",Boolean.class,false)) return openAiWriter(env);
        var backup = qwenLyricsWriter(env);
        return new FallbackLyricsWriter(openAiWriter(env),backup,backup.hasTimeoutFallback());
    }
    private static boolean geminiEnabled(Environment env) {
        return env.getProperty("qingfeng.lyrics.gemini-fallback-enabled",Boolean.class,false);
    }

    @Bean @Profile({"mysql","test"})
    @org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "${qingfeng.ai.capacity.text.staged-enabled:false} || (${qingfeng.ai.capacity.enabled:false} && ${qingfeng.lyrics.seed-fallback-enabled:false})")
    com.qingfeng.music.server.ai.SummitLyrics summitLyrics(JdbcTemplate db,
            org.springframework.transaction.PlatformTransactionManager manager, Environment env,
            com.qingfeng.music.server.ai.AiTextQuota quota) {
        if (!"openai".equalsIgnoreCase(env.getProperty("qingfeng.lyrics.provider","openai").trim()))
            throw new IllegalArgumentException("Staged lyrics requires the OpenAI primary route");
        var primary=stagedRoute(env,"openai",openAiWriter(env),openAiModel(env),OPENAI_ENDPOINT);
        var gemini=geminiEnabled(env) ? stagedRoute(env,"gemini",gemini(env),
            env.getProperty("qingfeng.providers.gemini.model","gemini-3.8-flash"),GEMINI_ENDPOINT) : null;
        boolean seed=seedFallbackEnabled(env);
        var backup=seed ? stagedRoute(env,"byteplus",bytePlusWriter(env),bytePlusModel(env),BYTEPLUS_ENDPOINT) : gemini;
        var draining=new ArrayList<com.qingfeng.music.server.ai.SummitLyrics.Route>();
        if (!PREVIOUS_OPENAI_MODEL.equals(primary.model())) {
            var previous=new OpenAiLyricsWriter(openAiKey(env),PREVIOUS_OPENAI_MODEL,openAiProxy(env));
            draining.add(stagedRoute(env,"openai",previous,PREVIOUS_OPENAI_MODEL,OPENAI_ENDPOINT));
        }
        if (seed && gemini!=null) draining.add(gemini);
        if (!seed && !bytePlusKey(env).isBlank())
            draining.add(stagedRoute(env,"byteplus",bytePlusWriter(env),bytePlusModel(env),BYTEPLUS_ENDPOINT));
        return new com.qingfeng.music.server.ai.SummitLyrics(db,manager,quota,primary,backup,
            seed ? 0 : env.getProperty("qingfeng.ai.capacity.text.gemini-share-percent",Integer.class,0),
            env.getProperty("qingfeng.ai.capacity.text.max-stage-attempts",Integer.class,3),
            env.getProperty("qingfeng.ai.capacity.text.accept-new",Boolean.class,true),
            seed ? seedPrimaryTimeout(env) : null,draining);
    }

    private static com.qingfeng.music.server.ai.SummitLyrics.Route stagedRoute(Environment env,String name,
            LyricsWriter writer,String model,String endpoint) {
        if (!writer.isConfigured()) throw new IllegalArgumentException("Missing credentials for staged lyric route " + name);
        String prefix="qingfeng.ai.capacity.text."+name+".";
        return new com.qingfeng.music.server.ai.SummitLyrics.Route(name,
            model.trim(),URI.create(endpoint),writer,
            env.getProperty(prefix+"song-reserve",Long.class,48000L),
            env.getProperty(prefix+"review-reserve",Long.class,20000L));
    }

    private static boolean geminiPrimaryEnabled(Environment env, String entry) {
        return env.getProperty("qingfeng.lyrics." + entry + ".gemini-primary-enabled", Boolean.class, false);
    }

    private static LyricsWriter geminiPrimaryWriter(Environment env) {
        var backup = new QwenLyricsWriter(RewriteProviderSettings.key(env), RewriteProviderSettings.model(env),
            URI.create(RewriteProviderSettings.endpoint(env)));
        var textBackups = FallbackLyricsWriter.beforeAcceptance(openAiWriter(env), backup);
        return FallbackLyricsWriter.beforeAcceptance(
            new GeminiLyricsWriter(geminiKey(env), geminiPrimaryModel(env), geminiProxy(env), geminiLowReasoning(env)), textBackups);
    }

    private static boolean geminiLowReasoning(Environment env) {
        return env.getProperty("qingfeng.providers.gemini.low-reasoning-enabled", Boolean.class, false);
    }

    private static String geminiPrimaryModel(Environment env) {
        return env.getProperty("qingfeng.providers.gemini.primary-model", GeminiLyricsWriter.PRIMARY_MODEL).trim();
    }

    private static LyricsWriter gemini(Environment env) {
        return new GeminiLyricsWriter(geminiKey(env),
            env.getProperty("qingfeng.providers.gemini.model","gemini-3.8-flash"), geminiProxy(env));
    }

    private static String geminiProxy(Environment env) {
        return env.getProperty("qingfeng.providers.gemini.proxy-url", "");
    }

    private static boolean localLyricsExecution(Environment env) {
        if (!env.getProperty("qingfeng.lyrics.local-execution-enabled", Boolean.class, false)) return false;
        if (!"127.0.0.1".equals(env.getProperty("server.address")))
            throw new IllegalArgumentException("Local lyrics execution requires 127.0.0.1");
        if (env.getProperty("qingfeng.ai.capacity.enabled", Boolean.class, false)
                || QuickCreationConfiguration.schedulerEnabled(env)
                || env.getProperty("qingfeng.agent.legacy-pending.enabled", Boolean.class, false))
            throw new IllegalArgumentException("Local lyrics execution requires shared AI capacity and shared creation workers to be disabled");
        return true;
    }

    private static String geminiKey(Environment env) {
        if (!localLyricsExecution(env) && !env.getProperty("qingfeng.ai.capacity.enabled", Boolean.class, false))
            throw new IllegalArgumentException("Gemini requires shared AI capacity or local lyrics execution with quota accounting");
        for (String dimension:java.util.List.of("rpm","tpm","daily-requests")) {
            if (env.getProperty("qingfeng.ai.capacity.text.gemini."+dimension,Long.class,0L)<1)
                throw new IllegalArgumentException("Missing project-specific Gemini quota: "+dimension);
        }
        String key=env.getProperty("qingfeng.providers.gemini.api-key",env.getProperty("GEMINI_API_KEY","")).trim();
        if(key.isBlank())throw new IllegalArgumentException("Gemini needs a configured API key");
        return key;
    }

    private static String openAiKey(Environment env){
        return env.getProperty("qingfeng.providers.openai.api-key",env.getProperty("OPENAI_API_KEY",""));
    }
    private static String openAiProxy(Environment env) {
        return env.getProperty("qingfeng.providers.openai.proxy-url","");
    }
    private static String openAiModel(Environment env) {
        String model=env.getProperty("qingfeng.lyrics.openai.model",seedFallbackEnabled(env) ? OpenAiLyricsWriter.DEFAULT_MODEL
            : env.getProperty("qingfeng.providers.openai.model",OpenAiLyricsWriter.DEFAULT_MODEL)).trim();
        return model.isBlank() ? OpenAiLyricsWriter.DEFAULT_MODEL : model;
    }
    private static OpenAiLyricsWriter openAiWriter(Environment env){
        return new OpenAiLyricsWriter(openAiKey(env),openAiModel(env),openAiProxy(env),seedFallbackEnabled(env));
    }
    private static boolean seedFallbackEnabled(Environment env) {
        return env.getProperty("qingfeng.lyrics.seed-fallback-enabled",Boolean.class,false);
    }
    private static Duration seedPrimaryTimeout(Environment env) {
        return Duration.ofMillis(env.getProperty("qingfeng.lyrics.seed-primary-timeout-ms",Long.class,30_000L));
    }
    private static String bytePlusKey(Environment env) {
        return env.getProperty("qingfeng.providers.byteplus.api-key",env.getProperty("BYTEPLUS_API_KEY","")).trim();
    }
    private static String bytePlusModel(Environment env) {
        String model=env.getProperty("qingfeng.providers.byteplus.model",BytePlusLyricsWriter.DEFAULT_MODEL).trim();
        return model.isBlank() ? BytePlusLyricsWriter.DEFAULT_MODEL : model;
    }
    private static LyricsWriter bytePlusWriter(Environment env) {
        String key=bytePlusKey(env);
        if (key.isBlank()) throw new IllegalArgumentException("Seed lyric fallback requires a BytePlus API key");
        return new BytePlusLyricsWriter(key,bytePlusModel(env),env.getProperty("qingfeng.providers.byteplus.proxy-url",""));
    }
    public static boolean photoLyricsConfigured(Environment env){
        return env.getProperty("qingfeng.lyrics.photo.enabled",Boolean.class,false)
            && (geminiPrimaryEnabled(env, "photo") || !arkPhotoKey(env).isBlank() || !qwenPhotoKey(env).isBlank());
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
        if (geminiPrimaryEnabled(env, "photo")) {
            var gemini = ChatPhotoLyricsWriter.gemini(geminiKey(env), geminiPrimaryModel(env), geminiProxy(env), geminiLowReasoning(env));
            var backup = doubao == null ? qwen : qwen == null ? doubao : FallbackPhotoLyricsWriter.beforeAcceptance(doubao, qwen);
            return backup == null ? gemini : FallbackPhotoLyricsWriter.beforeAcceptance(gemini, backup);
        }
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
    @Bean
    @Profile("mysql & !sg-reader")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "qingfeng.generation.scheduler-enabled", havingValue = "true")
    LyricsRequestRecovery lyricsRequestRecovery(JdbcCompositionRequests requests) {
        return new LyricsRequestRecovery(requests);
    }

    record LyricsRequestRecovery(JdbcCompositionRequests requests) {
        @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
        void recover() {
            requests.recoverExpired();
        }
    }

    @Bean @Profile({"mysql","test"}) JdbcCompositionRequests compositionRequests(JdbcTemplate jdbc,com.qingfeng.music.usage.UsageBudget budget,org.springframework.transaction.PlatformTransactionManager manager,com.qingfeng.music.credits.CreditsLedger credits,com.qingfeng.music.credits.CreditConsumptions consumptions,com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance){return new JdbcCompositionRequests(jdbc,budget,new org.springframework.transaction.support.TransactionTemplate(manager),credits,consumptions,lyricFreeAllowance);}
    @Bean @Profile({"mysql","test"}) LyricsCompositionService lyricsCompositionService(WorkApi works,LyricsApi lyrics,LyricsMapper mapper,LyricsWriter writer,
            @Qualifier("customLyricsWriter") LyricsWriter customWriter, @Qualifier("quickLyricsWriter") LyricsWriter quickWriter,
            CompositionRequests requests,Environment env, JdbcTemplate jdbc,
            org.springframework.transaction.PlatformTransactionManager manager,
            com.qingfeng.music.settings.MusicSettings settings,com.qingfeng.music.settings.CreativePlan.Repository plans,
            org.springframework.beans.factory.ObjectProvider<PhotoLyricsWriter> photos,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.ai.LyricsCapacityHandler> queue){
        var service = new LyricsCompositionService(works,lyrics,new MyBatisLyricsRepository(mapper),writer,customWriter,requests,env.getProperty("qingfeng.lyrics.enabled",Boolean.class,false))
            .withQuickWriter(quickWriter).withCreativePlans(settings,plans).withPhotoWriter(photos.getIfAvailable());
        boolean local=localLyricsExecution(env);
        boolean usesQueue=env.getProperty("qingfeng.ai.capacity.enabled", Boolean.class, false);
        if (local || seedFallbackEnabled(env) && !usesQueue) {
            var quota = new AiTextQuota(jdbc, new org.springframework.transaction.support.TransactionTemplate(manager), env);
            service.withDirectExecution(execute -> {
                try (var ignored = AiModelUsage.open(quota)) {
                    return execute.get();
                }
            });
            if(local) System.getLogger(LyricsCompositionConfiguration.class.getName()).log(
                System.Logger.Level.INFO, "Local lyrics execution is active on loopback");
        } else if (usesQueue) {
            service.withQueue((owner, work, key, command, images) -> queue.getObject().compose(owner, work, key, command, images));
            service.withWorkflowSubmission((owner, work, key, command) -> queue.getObject().submit(owner, work, key, command, java.util.List.of()));
        }
        return service;
    }
}
