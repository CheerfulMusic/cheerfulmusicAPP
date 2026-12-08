package com.qingfeng.music.server;

import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:lyrics_fallback;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.flyway.target=49","qingfeng.generation.enabled=true","qingfeng.lyrics.timing.enabled=true","qingfeng.usage.timing.daily-per-creator=2"})
@Import(LyricsFallbackIntegrationTest.TranscriptionConfig.class)
@org.springframework.test.context.jdbc.Sql(scripts={"classpath:h2-lyrics-preparation.sql","classpath:h2-lyrics-fallback.sql"},executionPhase=org.springframework.test.context.jdbc.Sql.ExecutionPhase.BEFORE_TEST_CLASS)
class LyricsFallbackIntegrationTest extends PlaybackLyricsIntegrationTest {
    @TestConfiguration(proxyBeanMethods=false) static class TranscriptionConfig {
        @Bean @Primary FakeTranscription fakeTranscription(){return new FakeTranscription();}
    }
    static class FakeTranscription implements AudioTranscriptionProvider {
        AtomicInteger submits=new AtomicInteger(),polls=new AtomicInteger();String state="READY",submission="OK";
        boolean alignment=false,transcriptMatching=false;String provider="kie";final List<Audio> requests=new ArrayList<>();final Deque<Result> replies=new ArrayDeque<>();
        public boolean supportsAlignment(){return alignment;}
        public boolean usesTranscriptMatching(){return transcriptMatching;}
        public int resultWaitSeconds(){return transcriptMatching?14400:1800;}
        public String providerId(){return provider;}
        public Result start(Audio audio,java.util.function.Consumer<String> accepted){
            if(!alignment&&!transcriptMatching)return AudioTranscriptionProvider.super.start(audio,accepted);
            requests.add(audio);submits.incrementAndGet();
            if(submission.equals("UNKNOWN_BEFORE_ID"))throw new IllegalStateException("lost before id");
            accepted.accept("saved-external");
            if(submission.equals("UNKNOWN_AFTER_ID"))throw new IllegalStateException("stream interrupted");
            return replies.isEmpty()?new Result("PENDING",List.of()):replies.removeFirst();
        }
        public boolean isConfigured(){return true;}
        public String submit(String audio){submits.incrementAndGet();if(submission.equals("UNKNOWN"))throw new IllegalStateException("timeout");if(submission.equals("REJECT"))throw new Rejected("PROVIDER_422");if(submission.equals("AUTH"))throw new Rejected("PROVIDER_401");return "external-task";}
        public Result poll(String task){polls.incrementAndGet();if(state.equals("READ_FAIL"))throw new IllegalStateException("read failed");return new Result(state,state.equals("READY")?List.of(new PlaybackLyrics.Word("已识别的演唱歌词\n",5,9)):List.of());}
    }
    @Autowired LyricsPreparation preparation;@Autowired FakeTranscription transcribe;@Autowired PlaybackLyricsRepository repository;
    @Autowired PlatformTransactionManager manager;
    @Autowired com.qingfeng.music.generation.application.ExecutionRepository executions;
    @BeforeEach void clearJobs(){
        assertTrue(jdbc.getDataSource()!=null);
        try(var connection=jdbc.getDataSource().getConnection()){assertTrue(connection.getMetaData().getURL().startsWith("jdbc:h2:mem:"));}
        catch(java.sql.SQLException error){throw new IllegalStateException(error);}
        jdbc.update("DELETE FROM lyrics_preparation_candidate");
        jdbc.update("DELETE FROM lyrics_preparation_job");
        jdbc.update("UPDATE media_lyrics_timeline SET state='READY',words_json='[]' WHERE state='PREPARING'");
        jdbc.update("UPDATE media_asset_annotation SET deleted_at=CURRENT_TIMESTAMP WHERE deleted_at IS NULL");
        // Prior fixtures are retained but excluded from scans; no real data is present in this H2-only test database.
        jdbc.update("UPDATE music_work SET deleted_at=CURRENT_TIMESTAMP WHERE deleted_at IS NULL");
        jdbc.update("DELETE FROM lyrics_preparation_control");
        transcribe.submits.set(0);transcribe.polls.set(0);transcribe.state="READY";transcribe.submission="OK";
        transcribe.alignment=false;transcribe.transcriptMatching=false;transcribe.provider="kie";transcribe.requests.clear();transcribe.replies.clear();
    }
    Fixture transcriptionFixture(){var f=fixture();jdbc.update("UPDATE generation_task SET provider_task_id=NULL WHERE asset_id=?",f.asset());preparation.enqueueArchived(25);return f;}
    String state(){return jdbc.queryForObject("SELECT state FROM lyrics_preparation_job ORDER BY created_at,source_key LIMIT 1",String.class);}
    void due(){jdbc.update("UPDATE lyrics_preparation_job SET next_attempt_at=TIMESTAMP '2000-01-01 00:00:00'");}
    Fixture cloudFixture(){
        transcribe.alignment=true;transcribe.provider="doubao-test";
        var f=fixture();jdbc.update("UPDATE media_asset SET duration_s=90 WHERE id=?",f.asset());timing.mode="FAILED";preparation.enqueueTask(jdbc.queryForObject("SELECT generation_task_id FROM media_asset WHERE id=?",String.class,f.asset()));
        preparation.processOnce();due();return f;
    }
    AudioTranscriptionProvider.Result cloudWords(String text){return new AudioTranscriptionProvider.Result("READY",List.of(new PlaybackLyrics.Word(text+"\n",4,8)),"{\"privateCandidate\":true}");}
    @Test void cloudAlignmentUsesFrozenGenerationLyricsAndNeverConsumesUserCredits(){
        var f=cloudFixture();int reservations=jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation",Integer.class);
        lyrics.save(f.owner(),f.work(),0,"后改标题","后来编辑不能替换原音频歌词");transcribe.replies.add(cloudWords("原始已确认歌词"));
        preparation.processOnce();assertEquals("READY",state());assertEquals("原始已确认歌词",transcribe.requests.get(0).lyrics());
        assertEquals("原始已确认歌词",repository.find(f.asset()).orElseThrow().words().get(0).text().strip());
        assertEquals(reservations,jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_candidate",Integer.class));
    }
    @Test void unsuitableCandidateIsSavedAndOnlyOneRecognitionAndRepairCanFollow(){
        cloudFixture();transcribe.replies.add(cloudWords("错字不可发布"));preparation.processOnce();assertEquals("TRANSCRIBE",jdbc.queryForObject("SELECT mode FROM lyrics_preparation_job",String.class));
        due();transcribe.replies.add(cloudWords("原始已确认歌词"));preparation.processOnce();assertEquals("ALIGN_REPAIR",jdbc.queryForObject("SELECT mode FROM lyrics_preparation_job",String.class));
        due();transcribe.replies.add(cloudWords("还是错误"));preparation.processOnce();due();preparation.processOnce();
        assertEquals("REVIEW",state());assertEquals(3,transcribe.submits.get());
        assertEquals(2,jdbc.queryForObject("SELECT alignment_attempts FROM lyrics_preparation_job",Integer.class));assertEquals(1,jdbc.queryForObject("SELECT recognition_attempts FROM lyrics_preparation_job",Integer.class));
        assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_candidate",Integer.class));
    }
    @Test void aSavedStreamIdSurvivesRestartAndAnUnknownPostWithoutIdIsNotRepeated(){
        cloudFixture();transcribe.submission="UNKNOWN_AFTER_ID";preparation.processOnce();assertEquals("POLLING",state());
        var restarted=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,40);due();restarted.processOnce();assertEquals(1,transcribe.submits.get());assertEquals(1,transcribe.polls.get());
    }
    @Test void changingCloudProviderCannotPollAnExistingTaskOnTheNewVendor(){
        cloudFixture();preparation.processOnce();assertEquals("POLLING",state());transcribe.provider="different-vendor";due();preparation.processOnce();assertEquals("UNKNOWN",state());assertEquals(0,transcribe.polls.get());assertEquals(1,transcribe.submits.get());
    }
    @Test void configuredHistoricFallbackKeepsPollingItsOwnTaskAfterTheDefaultChanges(){
        var f=transcriptionFixture();preparation.processOnce();
        var other=new AudioTranscriptionProvider(){public String providerId(){return "new-subtitle";}public boolean isConfigured(){return true;}public String submit(String url){throw new AssertionError("不能重发旧任务");}public Result poll(String id){throw new AssertionError("不能跨供应商查询");}};
        var restarted=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,other,40).withFallbackProviders(List.of(transcribe));
        due();restarted.processOnce();assertEquals("READY",repository.find(f.asset()).orElseThrow().status());assertEquals(1,transcribe.submits.get());assertEquals(1,transcribe.polls.get());
    }
    @Test void changingMusicProviderSkipsKieNativeIdsAndUsesTheConfiguredFallback(){
        transcribe.alignment=true;transcribe.provider="doubao-test";var f=fixture();jdbc.update("UPDATE media_asset SET duration_s=90 WHERE id=?",f.asset());jdbc.update("UPDATE generation_task SET provider='future-official-suno' WHERE asset_id=?",f.asset());preparation.enqueueArchived(25);preparation.processOnce();assertEquals(0,timing.calls.get());due();transcribe.replies.add(cloudWords("原始已确认歌词"));preparation.processOnce();assertEquals("READY",state());
    }
    @Test void unqualifiedArkResultsRemainPrivateReviewCandidates(){
        var f=cloudFixture();transcribe.provider="ark:unqualified";jdbc.update("UPDATE lyrics_preparation_job SET fallback_provider=?",transcribe.provider);transcribe.replies.add(cloudWords("原始已确认歌词"));preparation.processOnce();assertEquals("REVIEW",state());assertEquals("REVIEW",repository.find(f.asset()).orElseThrow().status());assertTrue(repository.find(f.asset()).orElseThrow().words().isEmpty());
    }
    @Test void dailyAudioBudgetPreventsAdditionalPaidCalls(){
        cloudFixture();var bounded=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,40).withDailySeconds(30);bounded.processOnce();assertEquals(0,transcribe.submits.get());assertEquals("PENDING",state());
    }
    void usedCandidates(String provider,int count,double seconds) {
        var history=fixture();preparation.enqueueArchived(25);
        String source="asset:"+history.asset();
        jdbc.update("UPDATE lyrics_preparation_job SET state='READY' WHERE source_key=?",source);
        jdbc.update("UPDATE media_lyrics_timeline SET state='READY',words_json='[]' WHERE asset_id=?",history.asset());
        for(int i=1;i<=count;i++)jdbc.update("INSERT INTO lyrics_preparation_candidate(source_key,attempt,stage,provider,state,audio_seconds) VALUES(?,?,?,?,?,?)",
                source,i,provider.equals("native")?"ORIGINAL":"TRANSCRIBE",provider,"READY",seconds);
    }
    @Test void fortyNativeReadsDoNotBlockTheNextRecordingOrSpendFallbackBudget() {
        usedCandidates("native",40,0);
        var nativeSong=fixture();preparation.enqueueArchived(25);
        int reservations=jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='TIMING'",Integer.class);
        preparation.processOnce();preparation.processOnce();
        assertEquals("READY",repository.find(nativeSong.asset()).orElseThrow().status());
        assertEquals(1,timing.calls.get());
        transcriptionFixture();preparation.processOnce();
        assertEquals(1,transcribe.submits.get());
        assertEquals(reservations,jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='TIMING'",Integer.class));
    }
    @Test void exhaustedFallbackCountDoesNotBlockNativeBehindAnOlderQueuedTranscription() {
        usedCandidates("kie",1,90);
        var waiting=transcriptionFixture();
        jdbc.update("UPDATE lyrics_preparation_job SET created_at=TIMESTAMP '2000-01-01 00:00:00' WHERE asset_id=?",waiting.asset());
        var next=fixture();preparation.enqueueArchived(25);
        var bounded=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,1);
        bounded.processOnce();bounded.processOnce();
        assertEquals("READY",repository.find(next.asset()).orElseThrow().status());
        assertEquals("PREPARING",repository.find(waiting.asset()).orElseThrow().status());
        assertEquals(1,timing.calls.get());assertEquals(0,transcribe.submits.get());
        assertEquals(0,jdbc.queryForObject("SELECT attempts FROM lyrics_preparation_job WHERE asset_id=?",Integer.class,waiting.asset()));
    }
    @Test void exhaustedFallbackAudioBudgetStillAllowsNativeReadsAndExistingResultPolls() {
        var polling=transcriptionFixture();preparation.processOnce();
        assertEquals(1,transcribe.submits.get());
        var waiting=transcriptionFixture();
        jdbc.update("UPDATE lyrics_preparation_job SET duration_s=90,created_at=TIMESTAMP '2000-01-01 00:00:00' WHERE asset_id=?",waiting.asset());
        var nativeSong=fixture();preparation.enqueueArchived(25);
        var bounded=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,40).withDailySeconds(0);
        due();bounded.processOnce();bounded.processOnce();bounded.processOnce();
        assertEquals("READY",repository.find(polling.asset()).orElseThrow().status());
        assertEquals("READY",repository.find(nativeSong.asset()).orElseThrow().status());
        assertEquals("PREPARING",repository.find(waiting.asset()).orElseThrow().status());
        assertEquals(1,transcribe.submits.get());assertEquals(1,transcribe.polls.get());
    }
    @Test void aZeroFallbackBudgetKeepsNativeReadsIdempotent() {
        var f=fixture();preparation.enqueueArchived(25);
        var bounded=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,0);
        bounded.processOnce();bounded.processOnce();
        assertEquals("READY",repository.find(f.asset()).orElseThrow().status());
        assertEquals(1,timing.calls.get());assertEquals(0,transcribe.submits.get());
    }
    @Test void successfulArchiveQueuesEveryAudioBeforePlaybackAndAnEnqueueFailureCanBeRecovered(){
        var f=fixture();String task=jdbc.queryForObject("SELECT generation_task_id FROM media_asset WHERE id=?",String.class,f.asset());
        var repo=(com.qingfeng.music.infrastructure.persistence.generation.MyBatisExecutionRepository)executions;
        String token=UUID.randomUUID().toString();jdbc.update("UPDATE generation_task SET status='SAVING',lease_token=? WHERE id=?",token,task);
        try {
            repo.withArchivedLyrics(preparation::enqueueTask);repo.succeeded(task,token,f.asset(),java.time.Instant.now());
            assertEquals("PREPARING",repository.find(f.asset()).orElseThrow().status());assertEquals(0,timing.calls.get());
            preparation.processOnce();assertEquals("READY",repository.find(f.asset()).orElseThrow().status());
            var other=fixture();String next=jdbc.queryForObject("SELECT generation_task_id FROM media_asset WHERE id=?",String.class,other.asset());jdbc.update("UPDATE generation_task SET status='SAVING',lease_token=? WHERE id=?",token,next);
            repo.withArchivedLyrics(ignored->{throw new IllegalStateException("local queue unavailable");});
            assertDoesNotThrow(()->repo.succeeded(next,token,other.asset(),java.time.Instant.now()));
            assertEquals("SUCCEEDED",jdbc.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,next));
            assertEquals(1,preparation.enqueueArchived(25));
        }finally{repo.withArchivedLyrics(ignored->{});}
    }
    @Test void aRolledBackArchiveNeverCreatesALyricsJob(){
        var f=fixture();String task=jdbc.queryForObject("SELECT generation_task_id FROM media_asset WHERE id=?",String.class,f.asset());String token=UUID.randomUUID().toString();
        jdbc.update("UPDATE generation_task SET status='SAVING',lease_token=? WHERE id=?",token,task);
        var repo=(com.qingfeng.music.infrastructure.persistence.generation.MyBatisExecutionRepository)executions;
        try {
            repo.withArchivedLyrics(preparation::enqueueTask);
            new TransactionTemplate(manager).executeWithoutResult(tx->{repo.succeeded(task,token,f.asset(),java.time.Instant.now());tx.setRollbackOnly();});
            assertEquals("SAVING",jdbc.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,task));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_job",Integer.class));
        }finally{repo.withArchivedLyrics(ignored->{});}
    }
    LyricsPreparation recordingWorker(){return new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,40)
            .withArchivedAudio((work,asset)->media.open(jdbc.queryForObject("SELECT owner_id FROM music_work WHERE id=?",String.class,work),work,asset))
            .withArchivedAudioUrl((work,asset)->"https://owned-copy.example/signed.mp3");}
    Fixture recordingFixture(){transcribe.transcriptMatching=true;transcribe.provider="recording-test";var f=fixture();jdbc.update("UPDATE media_asset SET duration_s=90 WHERE id=?",f.asset());jdbc.update("UPDATE generation_task SET provider_task_id=NULL WHERE asset_id=?",f.asset());return f;}
    @Test void standardRecognitionUsesFrozenLyricsAndOwnedAudioWithoutASecondAlignmentCall(){
        var f=recordingFixture();var worker=recordingWorker();worker.enqueueArchived(25);transcribe.replies.add(cloudWords("原始已确认歌词"));worker.processOnce();
        assertEquals("READY",repository.find(f.asset()).orElseThrow().status());assertEquals(1,transcribe.submits.get());assertEquals("原始已确认歌词",transcribe.requests.get(0).lyrics());assertEquals("https://owned-copy.example/signed.mp3",transcribe.requests.get(0).url());
        due();worker.processOnce();assertEquals(1,transcribe.submits.get());assertEquals(0,jdbc.queryForObject("SELECT alignment_attempts FROM lyrics_preparation_job",Integer.class));
    }
    @Test void standardRecognitionHasItsOwnLongWaitWindowAndNeverRepostsWhileQueued(){
        recordingFixture();var worker=recordingWorker();worker.enqueueArchived(25);worker.processOnce();transcribe.state="PENDING";
        jdbc.update("UPDATE lyrics_preparation_job SET last_submit_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1900)));due();worker.processOnce();assertEquals("POLLING",state());assertEquals(1,transcribe.submits.get());
        jdbc.update("UPDATE lyrics_preparation_job SET last_submit_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(15000)));due();worker.processOnce();assertEquals("UNKNOWN",state());assertEquals(1,transcribe.submits.get());
    }
    @Test void inaccurateRecognitionIsKeptPrivatelyAndDoesNotReplaceTheAuthoredLyrics(){
        var f=recordingFixture();var worker=recordingWorker();worker.enqueueArchived(25);transcribe.replies.add(cloudWords("完全错误的结果"));worker.processOnce();assertEquals("REVIEW",state());assertTrue(repository.find(f.asset()).orElseThrow().words().isEmpty());assertEquals("原始已确认歌词",jdbc.queryForObject("SELECT lyrics FROM generation_task WHERE asset_id=?",String.class,f.asset()));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_candidate WHERE candidate_json IS NOT NULL",Integer.class));
    }
    @Test void recognitionCannotUseTheExpiredUpstreamUrlWhenNoOwnedCloudCopyIsAvailable(){
        recordingFixture();var worker=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,transcribe,40);worker.enqueueArchived(25);worker.processOnce();assertEquals("FAILED",state());assertEquals(0,transcribe.submits.get());assertEquals("ARCHIVED_AUDIO_URL_REQUIRED",jdbc.queryForObject("SELECT error_code FROM lyrics_preparation_job",String.class));
    }
    @Test void recognitionDurationMismatchKeepsCandidateAndNeverReplacesTimeline(){
        var f=recordingFixture();var worker=recordingWorker();worker.enqueueArchived(25);
        transcribe.replies.add(new AudioTranscriptionProvider.Result("READY",List.of(new PlaybackLyrics.Word("原始已确认歌词",1,4)),"{\"privateCandidate\":true}",180));
        worker.processOnce();assertEquals("REVIEW",state());assertTrue(repository.find(f.asset()).orElseThrow().words().isEmpty());
        assertEquals("AUDIO_DURATION_MISMATCH",jdbc.queryForObject("SELECT error_code FROM lyrics_preparation_job",String.class));
        due();worker.processOnce();assertEquals(1,transcribe.submits.get());
    }
    @Test void aQueuedSlowAsrDoesNotBlockAnotherSongsNativeTimeline(){
        recordingFixture();var worker=recordingWorker();worker.enqueueArchived(25);worker.processOnce();
        jdbc.update("UPDATE lyrics_preparation_job SET next_attempt_at=?",java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(600)));
        var nativeSong=fixture();worker.enqueueArchived(25);worker.processOnce();
        assertEquals("READY",repository.find(nativeSong.asset()).orElseThrow().status());assertEquals(1,timing.calls.get());
        assertEquals(1,transcribe.submits.get());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_job WHERE state='POLLING'",Integer.class));
    }
}
