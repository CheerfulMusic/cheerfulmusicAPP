package com.qingfeng.music.server.config;

import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.provider.AiModelUsage;
import com.qingfeng.music.infrastructure.provider.BytePlusLyricsWriter;
import com.qingfeng.music.infrastructure.provider.LyricsWireJournal;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.lyrics.application.FallbackLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.work.api.WorkApi;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.qingfeng.music.server.config.ModelFallbackTestServer.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeedLyricsFallbackTransportTest {
    private static final String SEED = "/byteplus/chat/completions";
    private static final WorkApi.Work WORK = new WorkApi.Work("offline-work","妈妈","生日","门口的小碗",
        "想让她少操心","民谣","",0,Instant.now(),Instant.now());

    @Test void primarySuccessDoesNotSendToSeed() throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            server.reply(GPT,200,gpt(SONG));
            server.reply(GPT,200,gpt(LYRICS));
            var result=writer(server,Duration.ofSeconds(15)).write(WORK,"zh-CN");
            assertEquals("OPENAI",result.source());
            assertEquals(2,server.calls(GPT).size());
            assertEquals("gpt-6.1-sol",server.calls(GPT).get(0).body().path("model").asText());
            assertTrue(server.calls(SEED).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void primary429BeforeOrDuringReviewUsesSeedOnce(boolean reviewing) throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            if(reviewing) server.reply(GPT,200,gpt(SONG));
            server.reply(GPT,429,Map.of("error","limit"));
            seedSuccess(server);
            var result=writer(server,Duration.ofSeconds(15)).write(WORK,"zh-CN");
            assertEquals("BYTEPLUS",result.source());
            assertEquals(LYRICS,result.lyrics());
            assertEquals(reviewing?2:1,server.calls(GPT).size());
            assertEquals(2,server.calls(SEED).size());
            assertEquals("seed-2-0-pro-260328",server.calls(SEED).get(0).body().path("model").asText());
        }
    }

    @Test void providerQuotaDeniesBeforeAnyGptTransmission() throws Exception {
        try(var server=new ModelFallbackTestServer();
            var quota=AiModelUsage.open((provider,endpoint,estimate)->{
                if (endpoint.getPath().equals(GPT))
                    throw new DomainException("AI_PROVIDER_RATE_LIMITED","local OpenAI budget");
                return ignored->{};
            })) {
            seedSuccess(server);
            assertEquals("BYTEPLUS",writer(server,Duration.ofSeconds(15)).write(WORK,"zh-CN").source());
            assertTrue(server.calls(GPT).isEmpty());
            assertEquals(2,server.calls(SEED).size());
        }
    }

    @Test void aConnectionTimeoutBeforeTheRequestBodyUsesSeedWithoutResubmittingGpt() throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            HttpClient client=mock(HttpClient.class);
            when(client.<String>sendAsync(any(),any())).thenReturn(
                CompletableFuture.failedFuture(new HttpConnectTimeoutException("offline TLS connect timeout")));
            var primary=new OpenAiLyricsWriter("offline-gpt",OpenAiLyricsWriter.DEFAULT_MODEL,server.uri(GPT),client,true);
            var seed=new BytePlusLyricsWriter("offline-byteplus",BytePlusLyricsWriter.DEFAULT_MODEL,server.uri(SEED),
                HttpClient.newHttpClient());
            seedSuccess(server);
            assertEquals("BYTEPLUS",FallbackLyricsWriter.onProviderCapacity(primary,seed,Duration.ofSeconds(15))
                .write(WORK,"zh-CN").source());
            verify(client,times(1)).<String>sendAsync(any(),any());
            assertEquals(2,server.calls(SEED).size());
        }
    }

    @Test void stalledPrimaryReviewCannotReplaceTheCompletedSeedDraft() throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            server.reply(GPT,200,gpt(SONG));
            try(var late=server.stall(GPT,200,gpt("迟到的结果"))) {
                seedSuccess(server);
                var result=writer(server,Duration.ofMillis(1500)).write(WORK,"zh-CN");
                assertEquals("BYTEPLUS",result.source());
                assertEquals(0,late.headers.getCount());
                late.close();
                assertTrue(late.finished.await(3,TimeUnit.SECONDS));
                assertEquals(LYRICS,result.lyrics());
                assertEquals(2,server.calls(GPT).size());
                assertEquals(2,server.calls(SEED).size());
            }
        }
    }

    @Test void exhaustedPrimaryBudgetBeforeSectionRepairTransfersTheWholeDraftToSeed() throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            server.reply(GPT,200,gpt(SONG));
            server.reply(GPT,200,gpt(LYRICS));
            seedSuccess(server);
            server.reply(SEED,200,chatReply(JSON.writeValueAsString(Map.of("1","从同一张桌边出发"))));

            var result=writer(server,Duration.ofSeconds(3)).writeValidated(WORK,"zh-CN","","",
                new LyricsWriter.Direction("民谣","","AUTO"),(provider,draft)->{
                    if ("OPENAI".equals(provider.source())) awaitProviderDeadline();
                    return repairBridge(provider,draft);
                });

            assertEquals("BYTEPLUS",result.source());
            assertTrue(result.lyrics().endsWith("[Bridge]\n从同一张桌边出发"));
            assertEquals(2,server.calls(GPT).size(),"Generation and review finish before any GPT repair transmission");
            assertEquals(3,server.calls(SEED).size());
        }
    }

    @Test void completedRepairWithTheWrongSectionKeyRemainsAStructureMismatch() throws Exception {
        try(var server=new ModelFallbackTestServer()) {
            server.reply(GPT,200,gpt(SONG));
            server.reply(GPT,200,gpt(LYRICS));
            server.reply(GPT,200,gpt(Map.of("9","不是请求的段落")));

            var failure=assertThrows(DomainException.class,()->writer(server,Duration.ofSeconds(15))
                .writeValidated(WORK,"zh-CN","","",new LyricsWriter.Direction("民谣","","AUTO"),
                    SeedLyricsFallbackTransportTest::repairBridge));

            assertEquals("LYRICS_STRUCTURE_MISMATCH",failure.code());
            assertEquals(3,server.calls(GPT).size());
            assertTrue(server.calls(SEED).isEmpty());
        }
    }

    @Test void journalCanShortenTheTransportCallbackWithoutRenewingItsBudget() throws Exception {
        try(var server=new ModelFallbackTestServer();
            var late=server.stall(GPT,200,gpt(SONG));
            var usage=AiModelUsage.open(new LyricsWireJournal() {
                @Override public Reply exchange(URI endpoint,String request,Transmission network)
                        throws IOException,InterruptedException {
                    try(var provider=LyricsRequestBudget.enter(Duration.ofMillis(1200),true)) {
                        return network.send();
                    }
                }
                @Override public LongConsumer reserve(String provider,URI endpoint,long estimate) {
                    throw new AssertionError("The journal holds its own quota");
                }
            })) {
            long start=System.nanoTime();
            var error=assertThrows(DomainException.class,()->primary(server).write(WORK,"zh-CN"));
            assertEquals("LYRICS_PROVIDER_TIMEOUT",error.code());
            assertEquals(0,late.headers.getCount());
            assertTrue(Duration.ofNanos(System.nanoTime()-start).compareTo(Duration.ofSeconds(5))<0);
        }
    }

    private static OpenAiLyricsWriter primary(ModelFallbackTestServer server) {
        return new OpenAiLyricsWriter("offline-openai",OpenAiLyricsWriter.DEFAULT_MODEL,server.uri(GPT),
            HttpClient.newHttpClient(),true);
    }
    private static LyricsWriter.Draft repairBridge(LyricsWriter provider,LyricsWriter.Draft draft) {
        var repaired=provider.repairSections(
            new LyricsWriter.SectionRepair(WORK,"zh-CN","","",draft,Map.of(1,"Bridge")));
        return new LyricsWriter.Draft(draft.title(),draft.lyrics()+"\n[Bridge]\n"+repaired.get(1),draft.plan(),draft.source());
    }
    private static void awaitProviderDeadline() {
        long deadline=LyricsRequestBudget.deadline(Duration.ofMinutes(1));
        long remaining;
        while ((remaining=deadline-System.nanoTime())>0) LockSupport.parkNanos(remaining);
    }
    private static FallbackLyricsWriter writer(ModelFallbackTestServer server,Duration timeout) {
        var seed=new BytePlusLyricsWriter("offline-byteplus",BytePlusLyricsWriter.DEFAULT_MODEL,server.uri(SEED),
            HttpClient.newHttpClient());
        return FallbackLyricsWriter.onProviderCapacity(primary(server),seed,timeout);
    }
    private static void seedSuccess(ModelFallbackTestServer server) {
        server.reply(SEED,200,chatReply(JSON.writeValueAsString(SONG)));
        server.reply(SEED,200,chatReply(LYRICS));
    }
    private static Map<String,Object> chatReply(String content) {
        return Map.of("choices",List.of(Map.of("finish_reason","stop",
            "message",Map.of("role","assistant","content",content))));
    }
}
