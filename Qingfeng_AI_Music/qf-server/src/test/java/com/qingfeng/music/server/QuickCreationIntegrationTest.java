package com.qingfeng.music.server;

import com.qingfeng.music.creation.*;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.QwenLyricsWriter;
import com.qingfeng.music.settings.MusicSettings;
import com.qingfeng.music.server.query.WorkLibraryQuery;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"qingfeng.lyrics.enabled=true","qingfeng.generation.scheduler-enabled=false","qingfeng.credits.enabled=false"})
@ActiveProfiles("test") @Import(QuickCreationIntegrationTest.Offline.class)
class QuickCreationIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIRST_LYRICS = "[Verse]\n门口的小碗装着橘子\n[Chorus]\n谢谢你留灯等我";
    private static final String REFINED_LYRICS = "[Verse]\n一瓣橘香留在门边\n[Chorus]\n那盏灯为我亮到深夜";

    @BeforeAll static void ensureVideoProjectionFixture(@Autowired JdbcTemplate jdbc)throws Exception {
        // The MySQL subclass deliberately retains its isolated database between runs.
        // Install the canonical fixture only when both tables are absent; never
        // drop existing data, ignore DDL failures, or accept a partial schema.
        var tables=new HashSet<String>();
        try(var connection=jdbc.getDataSource().getConnection();
            var rows=connection.getMetaData().getTables(connection.getCatalog(),connection.getSchema(),"%",null)) {
            while(rows.next())if(Set.of("TABLE","BASE TABLE").contains(rows.getString("TABLE_TYPE")))
                tables.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
        }
        boolean projects=tables.contains("music_video_project"),shots=tables.contains("music_video_shot");
        assertEquals(projects,shots,"MV projection fixture is only partially installed");
        if(!projects)new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V47__music_video_projects.sql"))
            .execute(jdbc.getDataSource());
        jdbc.queryForList("SELECT id,creator_id,work_id,asset_id,state,created_at FROM music_video_project WHERE 1=0");
        jdbc.queryForList("SELECT id,project_id,shot_index,state,provider_task_id FROM music_video_shot WHERE 1=0");
    }
    @TestConfiguration(proxyBeanMethods=false) static class Offline {
        @Bean @Primary FakeWriter quickWriter(){return new FakeWriter();}
        @Bean @Primary FakeGeneration quickMusic(){return new FakeGeneration();}
    }
    static class FakeWriter implements LyricsWriter {
        final AtomicInteger calls=new AtomicInteger();Direction direction;String failureCode;boolean malformedDraft;String receivedLanguage;
        public boolean isConfigured(){return true;}
        public Draft write(WorkApi.Work work,String language){receivedLanguage=language;calls.incrementAndGet();if(failureCode!=null)throw new DomainException(failureCode,"offline failure");return new Draft("小碗",malformedDraft?"":"[Verse]\n橘子放在门边\n[Chorus]\n谢谢你等我回家");}
        public Draft write(WorkApi.Work work,String language,String instructions,String previous,Direction direction){this.direction=direction;return write(work,language);}
    }
    static class FakeGeneration implements GenerationApi {
        final Map<String,Task> tasks=new LinkedHashMap<>();final AtomicInteger purchases=new AtomicInteger();boolean reject,loseAcknowledgement,busy;
        public Preflight preflight(String owner,String work,String revision){if(busy)throw new DomainException("GLOBAL_GENERATION_BUSY","offline capacity");if(reject)throw new DomainException("MUSIC_PROVIDER_UNAVAILABLE","offline");return new Preflight(0,revision,10,1000,0,500,"");}
        public Task submit(String owner,String work,String revision,String key){
            String index=work+key;if(tasks.containsKey(index))return tasks.get(index);
            var task=new Task(UUID.randomUUID().toString(),work,revision,0,key,"小碗","歌词","民谣","offline",GenerationStatus.QUEUED,Instant.now());
            purchases.incrementAndGet();tasks.put(index,task);if(loseAcknowledgement)throw new IllegalStateException("offline lost acknowledgement");return task;
        }
        public List<Task> list(String owner,String work){return tasks.values().stream().filter(t->t.workId().equals(work)).toList();}
        public void retryArchive(String o,String w,String t){}
        public Task cancel(String o,String w,String t){throw new UnsupportedOperationException();}
        public Task closeChecking(String o,String w,String t,boolean a){throw new UnsupportedOperationException();}
    }
    @Autowired IdentityApi identity;@Autowired WorkApi works;@Autowired LyricsApi lyrics;
    @Autowired LyricsCompositionService composer;@Autowired CompositionRequests requests;
    @Autowired QuickCreationRepository repository;@Autowired FakeWriter writer;@Autowired FakeGeneration music;
    @Autowired MusicSettings settings;@Autowired WorkLibraryQuery library;@Autowired JdbcTemplate jdbc;
    @Autowired com.qingfeng.music.infrastructure.persistence.lyrics.LyricsMapper lyricsMapper;
    QuickCreationService service;String owner;WorkApi.Work work;
    @BeforeEach void setup(){
        writer.failureCode=null;writer.malformedDraft=false;music.reject=false;music.loseAcknowledgement=false;music.busy=false;
        owner=identity.create().creatorId();work=works.create(owner,new WorkApi.Draft("妈妈","生日","门口剥好的橘子","谢谢陪伴","温暖民谣",""));
        service=new QuickCreationService(repository,works,lyrics,composer,music,true);
    }
    QuickCreationService.View start(){return service.start(owner,work.id(),work.version(),UUID.randomUUID().toString(),"zh-CN");}
    void due(String id){jdbc.update("UPDATE quick_creation SET next_attempt_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP),lease_until=NULL,lease_token=NULL WHERE id=?",id);}

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"ja", "ko", "es", "custom:Português brasileiro", "custom:巴西葡萄牙语"})
    void selectedLanguageSurvivesQuickQueueAndLyricRegeneration(String language) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V57__extended_lyric_languages.sql"))
            .execute(jdbc.getDataSource());
        var flow = service.start(owner, work.id(), work.version(), UUID.randomUUID().toString(), language);
        assertTrue(service.runOnce());
        var result = service.get(owner, work.id(), flow.id());
        var base = lyrics.get(owner, work.id(), result.revisionId());
        assertEquals("QUEUED", result.status());
        assertEquals(language, writer.receivedLanguage);
        assertEquals(language, base.language());

        var offlineComposer = new LyricsCompositionService(works, lyrics,
            new com.qingfeng.music.infrastructure.persistence.lyrics.MyBatisLyricsRepository(lyricsMapper), writer, requests, true);
        var regenerated = offlineComposer.composeCustom(owner, work.id(), works.get(owner, work.id()).version(),
            UUID.randomUUID().toString(), base.language(), "", base.id(), null, false);
        assertEquals(language, writer.receivedLanguage);
        assertEquals(language, lyrics.get(owner, work.id(), regenerated.id()).language());
    }

    @Test void oneClickCompletesAndRepeatedRequestsReuseOneLyricAndOneMusicPurchase(){
        String key=UUID.randomUUID().toString();int words=writer.calls.get(),songs=music.purchases.get();
        var flow=service.start(owner,work.id(),work.version(),key,"zh-CN");
        assertEquals(flow.id(),service.start(owner,work.id(),work.version(),key,"zh-CN").id());
        assertEquals("GENERATING",library.list(owner,0).get(0).status());
        assertEquals("QUICK_CREATION_PENDING",assertThrows(DomainException.class,this::start).code());
        assertTrue(service.runOnce());var result=service.get(owner,work.id(),flow.id());
        assertEquals("QUEUED",result.status());assertNotNull(result.taskId());
        assertTrue(lyrics.get(owner,work.id(),result.revisionId()).confirmed());
        assertEquals(words+1,writer.calls.get());assertEquals(songs+1,music.purchases.get());
        assertFalse(service.runOnce());assertEquals(flow.id(),service.start(owner,work.id(),work.version(),key,"zh-CN").id());
        assertEquals(1,lyrics.list(owner,work.id()).size());
    }
    @Test void writingFailureRetainsStoryAndOnlyExplicitRetryCreatesNewAttempt(){
        writer.failureCode="LYRICS_PROVIDER_CONNECT_FAILED";var flow=start();int calls=writer.calls.get();service.runOnce();
        var stopped=service.get(owner,work.id(),flow.id());assertEquals("FAILED",stopped.status());assertTrue(stopped.canRetry());
        assertEquals("LYRICS_PROVIDER_CONNECT_FAILED",stopped.errorCode());assertEquals(work.story(),works.get(owner,work.id()).story());
        assertFalse(service.runOnce());assertEquals(calls+1,writer.calls.get());
        writer.failureCode=null;service.retry(owner,work.id(),flow.id());service.runOnce();assertNotNull(service.get(owner,work.id(),flow.id()).taskId());
    }
    private QuickCreationService withWriter(LyricsWriter lyricWriter) {
        var lyricComposer = new LyricsCompositionService(works, lyrics,
            new com.qingfeng.music.infrastructure.persistence.lyrics.MyBatisLyricsRepository(lyricsMapper),
            lyricWriter, requests, true);
        return new QuickCreationService(repository, works, lyrics, lyricComposer, music, true);
    }
    private QuickCreationService withFallback(FakeWriter primary, FakeWriter backup) {
        return withWriter(new FallbackLyricsWriter(primary, backup));
    }

    @ParameterizedTest @ValueSource(strings = {"OPENAI", "QWEN"})
    void oneClickSubmitsOnlyTheRefinedLyricsToMusic(String provider) throws Exception {
        try (var model = new LoopbackLyricModel(provider, 200)) {
            service = withWriter(model.writer());
            int purchases = music.purchases.get();
            String key = UUID.randomUUID().toString();
            var flow = service.start(owner, work.id(), work.version(), key, "zh-CN");
            assertTrue(service.runOnce());
            var result = service.get(owner, work.id(), flow.id());
            assertEquals("QUEUED", result.status());
            assertNotNull(result.taskId());
            assertEquals(2, model.requests.size());

            var review = model.requests.get(1);
            assertTrue(model.systemPrompt(review).contains("深度二次创作"));
            var material = model.material(review);
            assertEquals(FIRST_LYRICS, material.at("/candidate/lyrics").asText());
            assertEquals(work.story(), material.at("/originalMaterial/story").asText());

            var task = music.list(owner, work.id()).get(0);
            assertEquals(result.taskId(), task.id());
            assertEquals(result.revisionId(), task.revisionId());
            var saved = lyrics.get(owner, work.id(), task.revisionId());
            assertTrue(saved.confirmed());
            assertEquals(REFINED_LYRICS, saved.lyrics());
            assertEquals(List.of(saved), lyrics.list(owner, work.id()));

            assertEquals(flow.id(), service.start(owner, work.id(), work.version(), key, "zh-CN").id());
            assertFalse(service.runOnce());
            assertEquals(2, model.requests.size());
            assertEquals(purchases + 1, music.purchases.get());
        }
    }

    @ParameterizedTest @ValueSource(ints = {503, 504})
    void oneClickStopsBeforeMusicWhenRefinementFails(int refinementStatus) throws Exception {
        try (var model = new LoopbackLyricModel("OPENAI", refinementStatus)) {
            service = withWriter(model.writer());
            int purchases = music.purchases.get();
            var flow = start();
            assertTrue(service.runOnce());
            var result = service.get(owner, work.id(), flow.id());
            assertEquals("FAILED", result.status());
            assertEquals(refinementStatus == 504 ? "LYRICS_SUBMISSION_UNKNOWN" : "LYRICS_QUALITY_UNVERIFIED",
                result.errorCode());
            assertNull(result.revisionId());
            assertNull(result.taskId());
            assertTrue(lyrics.list(owner, work.id()).isEmpty());
            assertFalse(service.runOnce());
            assertEquals(2, model.requests.size());
            assertEquals(purchases, music.purchases.get());
        }
    }

    private static final class LoopbackLyricModel implements AutoCloseable {
        private final HttpServer server;
        private final boolean openAi;
        private final List<JsonNode> requests = new CopyOnWriteArrayList<>();

        LoopbackLyricModel(String provider, int refinementStatus) throws IOException {
            openAi = "OPENAI".equals(provider);
            String draft = JSON.writeValueAsString(Map.of("title", "小碗", "lyrics", FIRST_LYRICS, "plan", Map.of(
                "requirements", "", "suggestedArrangement", "Warm folk", "negativeTags", "",
                "summaryZh", "温暖民谣", "summaryEn", "Warm folk", "vocalGender", "AUTO")));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    requests.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                    int call = requests.size();
                    if (call > 2) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    byte[] response = JSON.writeValueAsBytes(completion(call == 1 ? draft : REFINED_LYRICS));
                    exchange.sendResponseHeaders(call == 1 ? 200 : refinementStatus, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
        }

        LyricsWriter writer() {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var client = HttpClient.newHttpClient();
            return openAi ? new OpenAiLyricsWriter("offline-key", "offline-gpt", uri, client)
                : new QwenLyricsWriter("offline-key", "offline-qwen", uri, client);
        }

        String systemPrompt(JsonNode request) {
            return request.at(openAi ? "/instructions" : "/messages/0/content").asText();
        }

        JsonNode material(JsonNode request) {
            return JSON.readTree(request.at(openAi ? "/input/0/content" : "/messages/1/content").asText());
        }

        private Map<String, Object> completion(String content) {
            if (openAi) return Map.of("status", "completed", "output", List.of(Map.of("type", "message", "role", "assistant",
                "status", "completed", "content", List.of(Map.of("type", "output_text", "text", content)))));
            return Map.of("choices", List.of(Map.of("finish_reason", "stop", "message", Map.of("content", content))));
        }

        @Override public void close() { server.stop(0); }
    }
    private FakeWriter backupWriter() {
        return new FakeWriter() { @Override public String source() { return "QWEN"; } };
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LYRICS_PROVIDER_CONNECT_FAILED","LYRICS_PROVIDER_REJECTED",
        "LYRICS_RESPONSE_INVALID", "MALFORMED_DRAFT"})
    void fallbackCompletesOneQuickCreationWithoutDuplicatingLyricsOrMusic(String code) {
        var backup = backupWriter();
        if (code.equals("MALFORMED_DRAFT")) writer.malformedDraft = true;
        else writer.failureCode = code;
        service = withFallback(writer, backup);
        int calls = writer.calls.get(), songs = music.purchases.get();
        String key = UUID.randomUUID().toString();
        var flow = service.start(owner, work.id(), work.version(), key, "zh-CN");
        assertTrue(service.runOnce());
        var result = service.get(owner, work.id(), flow.id());
        assertEquals("QUEUED", result.status());
        assertEquals("QWEN", lyrics.get(owner, work.id(), result.revisionId()).source());
        assertTrue(lyrics.get(owner, work.id(), result.revisionId()).confirmed());
        assertEquals(1, lyrics.list(owner, work.id()).size());
        assertEquals(calls + 1, writer.calls.get()); assertEquals(1, backup.calls.get());
        assertEquals(songs + 1, music.purchases.get());
        assertEquals(flow.id(), service.start(owner, work.id(), work.version(), key, "zh-CN").id());
        assertFalse(service.runOnce());
        assertEquals(1, backup.calls.get()); assertEquals(songs + 1, music.purchases.get());
    }
    @Test void bothConnectionsFailAndExplicitRetryRecoversWithoutLostStoryOrDuplicateMusic() {
        var backup = backupWriter();
        writer.failureCode = backup.failureCode = "LYRICS_PROVIDER_CONNECT_FAILED";
        service = withFallback(writer, backup);
        int songs = music.purchases.get();
        var flow = start(); assertTrue(service.runOnce());
        var failed = service.get(owner, work.id(), flow.id());
        assertEquals("FAILED", failed.status()); assertTrue(failed.canRetry());
        assertEquals("LYRICS_PROVIDER_CONNECT_FAILED", failed.errorCode());
        assertEquals(work.story(), works.get(owner, work.id()).story());
        assertTrue(lyrics.list(owner, work.id()).isEmpty());
        assertEquals(songs, music.purchases.get());
        var firstKey = repository.find(work.id(), flow.id()).orElseThrow().lyricsKey();
        assertEquals("FAILED", composer.requestState(owner, work.id(), firstKey).status());
        assertFalse(service.runOnce()); assertEquals(1, backup.calls.get());
        backup.failureCode = null;
        service.retry(owner, work.id(), flow.id());
        assertNotEquals(firstKey, repository.find(work.id(), flow.id()).orElseThrow().lyricsKey());
        assertTrue(service.runOnce());
        assertNotNull(service.get(owner, work.id(), flow.id()).taskId());
        assertEquals(2, backup.calls.get()); assertEquals(songs + 1, music.purchases.get());
        assertEquals(1, lyrics.list(owner, work.id()).size());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LYRICS_PROVIDER_TIMEOUT","LYRICS_PROVIDER_NETWORK_ERROR"})
    void uncertainPrimaryRequestNeverAutomaticallyStartsBackup(String code) {
        var backup = backupWriter(); writer.failureCode = code;
        service = withFallback(writer, backup);
        int songs = music.purchases.get();
        var flow = start(); assertTrue(service.runOnce());
        assertEquals("LYRICS_SUBMISSION_UNKNOWN", service.get(owner, work.id(), flow.id()).errorCode());
        assertEquals(0, backup.calls.get()); assertEquals(songs, music.purchases.get());
        assertFalse(service.runOnce()); assertEquals(0, backup.calls.get());
    }
    @Test void backupNetworkFailureRemainsUnknownAndDoesNotStartAnotherProvider() {
        var backup = backupWriter();
        writer.failureCode = "LYRICS_PROVIDER_CONNECT_FAILED";
        backup.failureCode = "LYRICS_PROVIDER_NETWORK_ERROR";
        service = withFallback(writer, backup);
        int calls = writer.calls.get(), songs = music.purchases.get();
        var flow = start(); assertTrue(service.runOnce());
        assertEquals("LYRICS_SUBMISSION_UNKNOWN", service.get(owner, work.id(), flow.id()).errorCode());
        var key = repository.find(work.id(), flow.id()).orElseThrow().lyricsKey();
        assertEquals("UNKNOWN", composer.requestState(owner, work.id(), key).status());
        assertFalse(service.runOnce());
        assertEquals(calls + 1, writer.calls.get()); assertEquals(1, backup.calls.get());
        assertEquals(songs, music.purchases.get());
    }
    @Test void uncertainLyricsRetainTheirOriginalRequestOnManualRetry(){
        writer.failureCode="LYRICS_PROVIDER_NETWORK_ERROR";
        var flow=start();
        int calls=writer.calls.get(),songs=music.purchases.get();
        assertTrue(service.runOnce());

        var stopped=service.get(owner,work.id(),flow.id());
        assertEquals("FAILED",stopped.status());
        assertEquals("LYRICS_SUBMISSION_UNKNOWN",stopped.errorCode());
        assertNull(stopped.revisionId());
        assertNull(stopped.taskId());
        assertFalse(stopped.canRetry());
        assertEquals("GENERATION_FAILED",library.list(owner,0).get(0).status());

        var entry=repository.find(work.id(),flow.id()).orElseThrow();
        assertEquals("UNKNOWN",composer.requestState(owner,work.id(),entry.lyricsKey()).status());
        assertEquals(flow.id(),service.start(owner,work.id(),work.version(),entry.requestKey(),"zh-CN").id());
        assertFalse(service.runOnce());
        assertEquals(calls+1,writer.calls.get());
        assertEquals(songs,music.purchases.get());

        // Older application versions left this same timeout in SUBMISSION_UNKNOWN.
        jdbc.update("UPDATE quick_creation SET status='SUBMISSION_UNKNOWN' WHERE id=?",flow.id());
        assertFalse(service.get(owner,work.id(),flow.id()).canRetry());
        writer.failureCode=null;
        assertEquals("LYRICS_SUBMISSION_UNKNOWN",assertThrows(DomainException.class,
                () -> service.retry(owner,work.id(),flow.id())).code());
        assertFalse(service.runOnce());
        assertEquals(entry.lyricsKey(),repository.find(work.id(),flow.id()).orElseThrow().lyricsKey());
        assertEquals(calls+1,writer.calls.get());
        assertEquals(songs,music.purchases.get());
    }
    @Test void musicFailureKeepsSuccessfulLyricsAndRetryDoesNotWriteAnotherVersion(){
        music.reject=true;var flow=start();int calls=writer.calls.get();service.runOnce();
        var failed=service.get(owner,work.id(),flow.id());assertNotNull(failed.revisionId());assertEquals("FAILED",failed.status());
        music.reject=false;service.retry(owner,work.id(),flow.id());service.runOnce();
        assertNotNull(service.get(owner,work.id(),flow.id()).taskId());assertEquals(calls+1,writer.calls.get());assertEquals(1,lyrics.list(owner,work.id()).size());
    }
    @Test void capacityWaitDoesNotRepeatPaidLyricsAndResumesFromMusic(){
        music.busy=true;var flow=start();int calls=writer.calls.get();service.runOnce();
        assertEquals("LYRICS_READY",service.get(owner,work.id(),flow.id()).status());
        assertFalse(service.get(owner,work.id(),flow.id()).canRetry());
        music.busy=false;due(flow.id());service.runOnce();
        assertNotNull(service.get(owner,work.id(),flow.id()).taskId());assertEquals(calls+1,writer.calls.get());
    }
    @Test void oneOwnerCannotAccidentallyQueueMultipleQuickCreations(){
        start();var other=works.create(owner,new WorkApi.Draft("","","第二个故事","","民谣",""));
        assertEquals("PERSONAL_GENERATION_BUSY",assertThrows(DomainException.class,()->service.start(owner,other.id(),other.version(),UUID.randomUUID().toString(),"zh-CN")).code());
    }
    @Test void simultaneousDuplicateClicksCreateOneDurableFlow() throws Exception {
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);String key=UUID.randomUUID().toString();
        try{
            var attempts=new ArrayList<java.util.concurrent.Future<String>>();
            for(int i=0;i<6;i++)attempts.add(pool.submit(()->service.start(owner,work.id(),work.version(),key,"zh-CN").id()));
            var ids=new HashSet<String>();for(var result:attempts)ids.add(result.get(15,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1,ids.size());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM quick_creation WHERE work_id=?",Integer.class,work.id()));
        }finally{pool.shutdownNow();}
    }
    @Test void lostMusicAcknowledgementFindsOriginalTaskInsteadOfBuyingAgain(){
        music.loseAcknowledgement=true;int purchases=music.purchases.get();var flow=start();service.runOnce();
        var found=service.get(owner,work.id(),flow.id());assertNotNull(found.taskId());assertFalse(found.canRetry());
        service.retry(owner,work.id(),flow.id());assertFalse(service.runOnce());assertEquals(purchases+1,music.purchases.get());
    }
    @Test void pendingLyricsAfterRestartAreQueriedAndNeverAutomaticallyResubmitted(){
        var flow=start();var entry=repository.find(work.id(),flow.id()).orElseThrow();
        requests.claim(owner,work.id(),entry.lyricsKey(),"offline-existing");int before=writer.calls.get(),purchases=music.purchases.get();
        service.runOnce();assertEquals("WRITING",service.get(owner,work.id(),flow.id()).status());assertEquals(before,writer.calls.get());
        jdbc.update("UPDATE lyrics_composition_request SET created_at=TIMESTAMPADD(SECOND,-181,CURRENT_TIMESTAMP) WHERE work_id=? AND request_key=?",work.id(),entry.lyricsKey());
        due(flow.id());assertTrue(service.runOnce());var unknown=service.get(owner,work.id(),flow.id());
        assertEquals("FAILED",unknown.status());assertEquals("LYRICS_SUBMISSION_UNKNOWN",unknown.errorCode());assertFalse(unknown.canRetry());assertNull(unknown.taskId());
        assertEquals("UNKNOWN",composer.requestState(owner,work.id(),entry.lyricsKey()).status());
        assertFalse(service.runOnce());assertEquals(before,writer.calls.get());assertEquals(purchases,music.purchases.get());
    }
    @Test void aCompletedLyricWhoseCheckpointWasLostIsReusedAfterRestart(){
        var flow=start();var entry=repository.find(work.id(),flow.id()).orElseThrow();
        var revision=composer.compose(owner,work.id(),work.version(),entry.lyricsKey(),"zh-CN");int before=writer.calls.get();
        service.runOnce();assertEquals(revision.id(),service.get(owner,work.id(),flow.id()).revisionId());assertEquals(before,writer.calls.get());
    }
    @Test void deletingDraftStopsLeasedQuickWorkAndAllowsANewDraft(){
        var flow=start();
        assertTrue(repository.claim("offline-lease").isPresent());
        works.delete(owner,work.id(),false);
        assertFalse(repository.checkpoint(flow.id(),"offline-lease","QUEUED",null,null,null,0));
        assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM quick_creation WHERE id=?",String.class,flow.id()));
        assertFalse(service.runOnce());
        var next=works.create(owner,new WorkApi.Draft("","","Next draft","","",""));
        assertEquals("QUEUED",service.start(owner,next.id(),next.version(),UUID.randomUUID().toString(),"en").status());
        works.delete(owner,next.id(),false);
    }

    @Test void expiredLyricsCanRetryTheSameQuickCreationAndKeepItsStory() {
        var flow = start();
        var entry = repository.find(work.id(), flow.id()).orElseThrow();
        assertTrue(requests.claim(owner, work.id(), entry.lyricsKey(), "offline-original"));
        requests.unknown(work.id(), entry.lyricsKey(), "LYRICS_PROVIDER_TIMEOUT");
        assertTrue(service.runOnce());
        assertFalse(service.get(owner, work.id(), flow.id()).canRetry());

        jdbc.update("""
                UPDATE lyrics_composition_request SET finished_at=TIMESTAMPADD(SECOND,-181,CURRENT_TIMESTAMP)
                WHERE work_id=? AND request_key=?
                """, work.id(), entry.lyricsKey());
        var retryable = service.get(owner, work.id(), flow.id());
        assertTrue(retryable.canRetry());
        assertEquals("LYRICS_RESULT_UNAVAILABLE", retryable.errorCode());
        assertEquals(flow.id(), service.retry(owner, work.id(), flow.id()).id());
        assertTrue(service.runOnce());
        var result = service.get(owner, work.id(), flow.id());
        assertNotNull(result.revisionId());
        assertNotNull(result.taskId());
        assertEquals(work.story(), works.get(owner, work.id()).story());
    }

    @Test void quickRetryReusesLyricsThatArrivedAfterTimeout(){
        var flow=start();
        var entry=repository.find(work.id(),flow.id()).orElseThrow();
        assertTrue(requests.claim(owner,work.id(),entry.lyricsKey(),"offline-original"));
        requests.unknown(work.id(),entry.lyricsKey(),"LYRICS_PROVIDER_TIMEOUT");
        assertTrue(service.runOnce());
        var revision=lyrics.save(owner,work.id(),work.version(),"Late", "[Chorus]\nLate lyrics");
        requests.complete(work.id(),entry.lyricsKey(),revision.id());
        int before=writer.calls.get();
        service.retry(owner,work.id(),flow.id());
        assertTrue(service.runOnce());
        assertEquals(revision.id(),service.get(owner,work.id(),flow.id()).revisionId());
        assertEquals(before,writer.calls.get());
    }

    @Test void quickRetryChecksAnOriginalRequestThatIsStillPending(){
        var flow=start();
        var entry=repository.find(work.id(),flow.id()).orElseThrow();
        assertTrue(requests.claim(owner,work.id(),entry.lyricsKey(),"offline-original"));
        jdbc.update("UPDATE quick_creation SET status='FAILED',error_code='LYRICS_SUBMISSION_UNKNOWN' WHERE id=?",flow.id());
        int before=writer.calls.get();
        assertEquals("LYRICS_REQUEST_PENDING",assertThrows(DomainException.class,()->service.retry(owner,work.id(),flow.id())).code());
        assertEquals(entry.lyricsKey(),repository.find(work.id(),flow.id()).orElseThrow().lyricsKey());
        assertEquals(before,writer.calls.get());
        requests.failed(work.id(),entry.lyricsKey(),"LYRICS_STRUCTURE_MISMATCH");
    }

    @Test void changingOrDeletingWorkStopsQueuedCreationAndOtherOwnersCannotReadIt(){
        var flow=start();String stranger=identity.create().creatorId();
        assertThrows(DomainException.class,()->service.get(stranger,work.id(),flow.id()));
        assertThrows(DomainException.class,()->service.retry(stranger,work.id(),flow.id()));
        works.update(owner,work.id(),work.version(),new WorkApi.Draft("妈妈","生日","新的故事","谢谢","温暖民谣",""));
        service.runOnce();assertEquals("WORK_VERSION_CONFLICT",service.get(owner,work.id(),flow.id()).errorCode());assertFalse(service.get(owner,work.id(),flow.id()).canRetry());
        works.delete(owner,work.id(),false);assertFalse(service.runOnce());
    }
    @Test void expiredLeaseCannotOverwriteANewerWorkersCheckpoint(){
        var flow=start();repository.claim("first-token").orElseThrow();
        jdbc.update("UPDATE quick_creation SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",flow.id());
        repository.claim("second-token").orElseThrow();
        assertFalse(repository.checkpoint(flow.id(),"first-token","FAILED",null,null,"late",0));
        assertTrue(repository.checkpoint(flow.id(),"second-token","WRITING",null,null,null,0));
        repository.release(flow.id(),"second-token");
        // 清理本测试自己的排队状态，避免后续手动 worker 扫描到它。
        jdbc.update("UPDATE quick_creation SET status='FAILED' WHERE id=?",flow.id());
    }
    @Test void musicDirectionsAndExclusionsAreSentBeforeTheFirstLyric(){
        var prefs=new MusicSettings.Preferences(1,null,Map.of("genre",List.of("rap"),"tempo",List.of("fast")),"FEMALE","","不要苦情");
        // 使用目录中的实际速度选项，避免将测试写死在某个中文展示名上。
        String tempo=settings.catalog().groups().stream().filter(g->g.id().equals("tempo")).findFirst().orElseThrow().options().get(0).id();
        prefs=new MusicSettings.Preferences(1,null,Map.of("genre",List.of("rap"),"tempo",List.of(tempo)),"FEMALE","","不要苦情");
        work=settings.save(owner,work.id(),work.version(),prefs).work();start();service.runOnce();
        assertTrue(writer.direction.style().contains("rap"));assertTrue(writer.direction.exclusions().contains("不要苦情"));assertEquals("FEMALE",writer.direction.vocalGender());
    }
    @AfterEach void retireOwnPendingRows(){jdbc.update("UPDATE quick_creation SET status='FAILED',lease_token=NULL,lease_until=NULL WHERE work_id=? AND status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')",work.id());}
}
