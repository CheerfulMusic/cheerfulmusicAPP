package com.qingfeng.music.server;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.generation.application.*;
import com.qingfeng.music.generation.application.port.*;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.infrastructure.persistence.generation.*;
import java.io.*;
import java.nio.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

/** 供应商和下载完全离线，只验证真实持久化、租约、恢复和归档；绝不消耗余额。 */
@SpringBootTest @ActiveProfiles("test")
class GenerationWorkerIntegrationTest {
    private static final long TEST_WAIT_SECONDS = 30;
    @Autowired IdentityApi identity; @Autowired WorkApi works; @Autowired LyricsApi lyrics;
    @Autowired ExecutionRepository repository; @Autowired TaskMapper mapper; @Autowired MediaService media;
    @Autowired AudioCandidates candidates;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    static class Time extends Clock {
        volatile Instant now=Instant.now().plusSeconds(10);
        public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId z){return this;}
        // The worker and TIMESTAMP(6) task columns both operate at microsecond precision.
        public Instant instant(){return now.truncatedTo(ChronoUnit.MICROS);}
        void advance(long seconds){now=now.plusSeconds(seconds);}
        void allowSubmission(Instant createdAt){var eligible=createdAt.plusSeconds(6);if(now.isBefore(eligible))now=eligible;}
    }
    static class Provider implements MusicProvider {
        String name="offline-"+UUID.randomUUID(); AtomicInteger submissions=new AtomicInteger(),queries=new AtomicInteger();Request received;
        String rejectionCode; boolean unknown,queryFailure,validationFailure,connectFailure; String audioUrl="https://audio.test/song.wav"; CountDownLatch entered,release;
        public void validate(Request request){if(validationFailure)throw new com.qingfeng.music.common.exception.DomainException("INVALID_MUSIC_INPUT","offline validation");}
        public String name(){return name;} public boolean isConfigured(){return true;}
        public Submission submit(Request request,String key){received=request;submissions.incrementAndGet();if(entered!=null){entered.countDown();try{if(!release.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS))throw new IllegalStateException();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException();}}if(unknown)throw new IllegalStateException("模拟断线");if(rejectionCode!=null)throw new Rejected(rejectionCode);return new Submission("external-"+key);}
        java.util.List<AudioInfo> tracks=java.util.List.of();
        public Result query(String id){queries.incrementAndGet();if(queryFailure){queryFailure=false;throw new IllegalStateException("模拟查询断线");}return new Result(id,GenerationStatus.SAVING,audioUrl,null,tracks);}
    }
    record Fixture(String owner,String work,String id,GenerationApi api,Provider provider,Time time){}
    Fixture fixture(){return fixture(new Provider(),new Time());}
    Fixture fixture(Provider provider,Time time){String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("朋友","毕业","故事","祝福","民谣","歌曲"));var revision=lyrics.save(owner,work.id(),0,"离线验证歌曲","[副歌]一起向前");lyrics.confirm(owner,work.id(),revision.id());var api=new GenerationService(works,lyrics,provider,new MyBatisTaskRepository(mapper),repository).withArchive(media);var task=api.submit(owner,work.id(),revision.id(),UUID.randomUUID().toString());time.allowSubmission(task.createdAt());return new Fixture(owner,work.id(),task.id(),api,provider,time);}
    GenerationWorker worker(Fixture f,AudioDownloader downloader){return new GenerationWorker(repository,f.provider(),downloader,media,f.time(),Duration.ofMinutes(2),2);}
    byte[] wav(){var b=ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);b.put("RIFF".getBytes()).putInt(40).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(4).putInt(0);return b.array();}
    GenerationStatus status(Fixture f){return f.api().list(f.owner(),f.work()).get(0).status();}
    @Test void transientArchiveConnectionFailureRecoversWithoutAnotherGenerationOrLeakingTheUrl() throws Exception {
        var f=fixture();var downloads=new AtomicInteger();
        f.provider().audioUrl="https://audio.test/song.wav?signature=private-test-signature";
        var messages=new java.util.ArrayList<String>();
        var logger=java.util.logging.Logger.getLogger(GenerationWorker.class.getName());
        var handler=new java.util.logging.Handler(){
            public void publish(java.util.logging.LogRecord record){if(record.getMessage().contains(f.id()))messages.add(record.getMessage());}
            public void flush(){}public void close(){}
        };
        logger.addHandler(handler);
        try(var w=worker(f,url->{
            if(downloads.incrementAndGet()==1)throw new AudioDownloader.DownloadFailure(AudioDownloader.Problem.IO,
                    new java.net.SocketException("connection reset: "+url));
            return new ByteArrayInputStream(wav());
        })) {
            assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));f.time().advance(11);
            assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));
            assertTrue(w.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertEquals(GenerationStatus.SUCCEEDED,status(f));
            assertEquals(2,downloads.get());assertEquals(1,f.provider().submissions.get());
            assertEquals(0,jdbc.queryForObject("SELECT archive_attempts FROM generation_task WHERE id=?",Integer.class,f.id()));
            assertEquals(1,media.list(f.owner(),f.work()).size());
            assertTrue(messages.stream().anyMatch(m->m.contains("music_download_retry")&&m.contains("SocketException")&&m.contains("host=audio.test")));
            assertTrue(messages.stream().noneMatch(m->m.contains("signature=")||m.contains("private-test-signature")));
        }finally{logger.removeHandler(handler);}
    }
    @Test void emptyScansAcrossThreeNodesLeaveTheProviderLockUntouched() throws Exception {
        String provider = "idle-" + UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(3);
        try {
            var jobs = new java.util.ArrayList<Future<?>>();
            for (int node = 0; node < 3; node++) jobs.add(pool.submit(() -> {
                var now = Instant.now();
                for (var phase : ExecutionRepository.Phase.values())
                    assertTrue(repository.claim(provider, UUID.randomUUID().toString(), now, now.plusSeconds(120), phase, 100).isEmpty());
            }));
            for (var job : jobs) job.get(TEST_WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM generation_worker_lock WHERE provider=?", Integer.class, provider));
        } finally { pool.shutdownNow(); }
    }

    @Test void localPreparationFailureIsNotAnUnknownSubmission(){
        var f=fixture();f.provider().validationFailure=true;assertTrue(worker(f,url->new ByteArrayInputStream(wav())).runOnce());
        assertEquals(GenerationStatus.FAILED,status(f));assertEquals("LOCAL_PREPARATION_FAILED",f.api().list(f.owner(),f.work()).get(0).errorCode());
        assertEquals(0,f.provider().submissions.get());assertEquals(0,jdbc.queryForObject("SELECT submit_attempts FROM generation_task WHERE id=?",Integer.class,f.id()));
    }
    @Test void repeatedQueryFailureParksTheReceiptAndAOneShotReviewRecoversItAfterRestarts() throws Exception {
        var f=fixture();
        var ledger=reviewFixtureLedger();
        var submitted=f.api().list(f.owner(),f.work()).get(0);
        String debit="music:"+f.work()+":"+submitted.requestKey();
        ledger.credit(f.owner(),100,"review-fixture:"+f.id()); ledger.debit(f.owner(),30,debit);
        try(var w=worker(f,url->new ByteArrayInputStream(wav())).withRecoveryPolicy(Duration.ofHours(2),2)) {
            assertTrue(w.runOnce());
            for(int n=0;n<2;n++) { f.time().advance(31); f.provider().queryFailure=true; assertTrue(w.runOnce()); }
        }
        var held=f.api().list(f.owner(),f.work()).get(0);
        assertEquals("QUERY_REVIEW_REQUIRED",held.errorCode()); assertNull(held.nextAttemptAt());
        assertEquals("external-"+f.id(),jdbc.queryForObject("SELECT provider_task_id FROM generation_task WHERE id=?",String.class,f.id()));
        var phase=ExecutionRepository.Phase.QUERY;
        try(var first=worker(f,url->new ByteArrayInputStream(wav())); var second=worker(f,url->new ByteArrayInputStream(wav()))) {
            f.time().advance(7*86400); assertFalse(first.runOnce(phase)); assertFalse(second.runOnce(phase));
            assertFalse(repository.closeChecking(f.work(),f.id(),f.time().instant()));
            assertEquals(2,f.provider().queries.get());
            // The admin API can schedule exactly one new lookup, even if this lookup fails.
            jdbc.update("UPDATE generation_task SET last_error_code='MANUAL_QUERY_REQUESTED',next_attempt_at=? WHERE id=?",f.time().instant(),f.id());
            f.provider().queryFailure=true;
            assertTrue(first.runOnce(phase)); assertFalse(second.runOnce(phase));
            f.time().advance(86400); assertFalse(second.runOnce(phase)); assertEquals(3,f.provider().queries.get());
            jdbc.update("UPDATE generation_task SET last_error_code='MANUAL_QUERY_REQUESTED',next_attempt_at=? WHERE id=?",f.time().instant(),f.id());
            var pool=Executors.newFixedThreadPool(2);
            try {
                var one=pool.submit(()->first.runOnce(phase)); var two=pool.submit(()->second.runOnce(phase));
                assertNotEquals(one.get(30,TimeUnit.SECONDS),two.get(30,TimeUnit.SECONDS));
            } finally { pool.shutdownNow(); }
            assertEquals(GenerationStatus.SAVING,status(f)); assertTrue(second.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }
        assertEquals(GenerationStatus.SUCCEEDED,status(f)); assertEquals(1,f.provider().submissions.get()); assertEquals(4,f.provider().queries.get());
        assertEquals(70,ledger.balance(f.owner()));
        assertEquals(List.of("DEBIT"),jdbc.queryForList("SELECT entry_type FROM credit_ledger WHERE owner_id=? AND reference_id=?",String.class,f.owner(),debit));
        var asset=media.list(f.owner(),f.work()).get(0);
        try(var audio=media.open(f.owner(),f.work(),asset.id()).source().open()){assertArrayEquals(wav(),audio.readAllBytes());}
    }

    CreditsLedger reviewFixtureLedger() {
        return new JdbcCreditsLedger(jdbc,transactions);
    }
    @Test void legacyReviewsAndInterruptedLookupsRespectPersistentTimeAndAttemptBudgets() {
        var f=fixture(); var phase=ExecutionRepository.Phase.QUERY;
        try(var w=worker(f,url->new ByteArrayInputStream(wav()))) {
            assertTrue(w.runOnce()); f.time().advance(31);
            jdbc.update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN',last_error_code='PROVIDER_DELAYED' WHERE id=?",f.id());
            assertTrue(w.runOnce(phase)); assertNull(f.api().list(f.owner(),f.work()).get(0).nextAttemptAt());
            // Simulate pre-upgrade records and crashes that left their QUERY attempts unfinished.
            jdbc.update("UPDATE generation_task SET status='RUNNING',last_error_code=NULL,next_attempt_at=? WHERE id=?",f.time().instant(),f.id());
            for(int i=0;i<180;i++)repository.attempt(f.id(),"QUERY",f.time().instant());
            assertTrue(w.runOnce(phase)); assertNull(f.api().list(f.owner(),f.work()).get(0).nextAttemptAt());
            var aged=fixture(); try(var late=worker(aged,url->new ByteArrayInputStream(wav()))) {
                assertTrue(late.runOnce()); aged.time().advance(1800); assertTrue(late.runOnce(phase)); assertFalse(late.runOnce(phase));
                assertEquals(0,aged.provider().queries.get());
            }
            assertEquals(0,f.provider().queries.get()); assertEquals(1,f.provider().submissions.get());
        }
    }
    @Test void interruptedAuthorizedQueryStaysParkedEvenAfterLeaseExpiry() {
        var f=fixture();
        try(var w=worker(f,url->new ByteArrayInputStream(wav()))) {
            assertTrue(w.runOnce()); f.time().advance(31);
            jdbc.update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN',last_error_code='MANUAL_QUERY_REQUESTED' WHERE id=?",f.id());
            var now=f.time().instant();
            var claim=repository.claim(f.provider().name(),UUID.randomUUID().toString(),now,now.plusSeconds(120),ExecutionRepository.Phase.QUERY,1).orElseThrow();
            assertNotNull(repository.beginQuery(claim,now,Duration.ofSeconds(1),1));
            assertNull(repository.beginQuery(claim,now,Duration.ofSeconds(1),1));
            f.time().advance(300); assertFalse(w.runOnce(ExecutionRepository.Phase.QUERY));
            assertEquals(0,f.provider().queries.get());assertEquals(1,f.provider().submissions.get());
        }
    }
    @Test void aLongQueueWaitDoesNotSpendTheAcceptedReceiptsQueryWindow() {
        var f=fixture();
        jdbc.update("UPDATE generation_task SET created_at=? WHERE id=?",f.time().instant().minusSeconds(86400),f.id());
        try(var w=worker(f,url->new ByteArrayInputStream(wav()))) {
            assertTrue(w.runOnce()); f.time().advance(31); assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));
            assertEquals(GenerationStatus.SAVING,status(f)); assertEquals(1,f.provider().queries.get());
        }
    }
    @Test void workerCannotSubmitDuringTheFiveSecondUndoWindow(){var f=fixture();var task=f.api().list(f.owner(),f.work()).get(0);f.time().now=task.createdAt().plusSeconds(4);var w=worker(f,url->new ByteArrayInputStream(wav()));assertFalse(w.runOnce());assertEquals(0,f.provider().submissions.get());f.time().now=task.createdAt().plusSeconds(6);assertTrue(w.runOnce());assertEquals(1,f.provider().submissions.get());}

    @Test void workerSendsPersistedVoiceAfterWorkChanges(){
        var provider=new Provider();var time=new Time();String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("朋友","毕业","故事","祝福","民谣","歌曲","FEMALE"));var revision=lyrics.save(owner,work.id(),0,"歌名","歌词");lyrics.confirm(owner,work.id(),revision.id());var api=new GenerationService(works,lyrics,provider,new MyBatisTaskRepository(mapper),repository);var accepted=api.submit(owner,work.id(),revision.id(),UUID.randomUUID().toString());works.update(owner,work.id(),0,new WorkApi.Draft("朋友","毕业","新故事","祝福","民谣","歌曲","MALE"));var test=new Fixture(owner,work.id(),accepted.id(),api,provider,time);assertTrue(worker(test,url->new ByteArrayInputStream(wav())).runOnce());assertEquals("FEMALE",provider.received.vocalGender());
    }
    @Autowired com.qingfeng.music.media.application.MediaFileStore archiveFiles;

    @Test void registeredButMissingAudioIsRepairedUnderTheSameAssetWithoutAnotherPurchase() throws Exception {
        var f = fixture();
        var worker = worker(f, url -> new ByteArrayInputStream(wav()));
        assertTrue(worker.runOnce());
        f.time().advance(11);
        assertTrue(worker.runOnce());
        assertEquals(GenerationStatus.SAVING, status(f));
        String asset = media.store(f.id(), f.work(), new ByteArrayInputStream(wav()));
        String key = jdbc.queryForObject("SELECT storage_key FROM media_asset WHERE id=?", String.class, asset);
        archiveFiles.discard(key);
        assertTrue(worker.runOnce());
        assertEquals(GenerationStatus.SUCCEEDED, status(f));
        assertEquals(asset, media.existingCandidate(f.id(), "primary").orElseThrow());
        try (var restored = media.open(f.owner(), f.work(), asset).source().open()) {
            assertArrayEquals(wav(), restored.readAllBytes());
        }
        assertEquals(1, f.provider().submissions.get());
        assertEquals(1, media.list(f.owner(), f.work()).size());
    }

    @Test void completedTaskRepairsCorruptionOnlyFromTheOriginalRecording() throws Exception {
        var f = fixture();
        var worker = worker(f, url -> new ByteArrayInputStream(wav()));
        assertTrue(worker.runOnce());
        f.time().advance(11);
        assertTrue(worker.runOnce());
        assertTrue(worker.runOnce());
        var asset = media.list(f.owner(), f.work()).get(0);
        var key = jdbc.queryForObject("SELECT storage_key FROM media_asset WHERE id=?", String.class, asset.id());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class, () -> f.api().retryArchive(f.owner(), f.work(), f.id()));
        var wrong = wav();
        wrong[47] = 7;
        var staged = archiveFiles.save(new ByteArrayInputStream(wrong));
        archiveFiles.restore(key, staged);
        assertTrue(media.existingCandidate(f.id(), "primary").isEmpty());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                () -> f.api().retryArchive(identity.create().creatorId(), f.work(), f.id()));
        f.api().retryArchive(f.owner(), f.work(), f.id());
        assertEquals(GenerationStatus.SAVING, status(f));
        f.time().advance(20);
        assertTrue(worker(f, url -> new ByteArrayInputStream(wrong)).runOnce());
        assertEquals(GenerationStatus.SAVING, status(f));
        assertTrue(media.existingCandidate(f.id(), "primary").isEmpty());
        f.time().advance(301);
        assertTrue(worker.runOnce());
        assertEquals(GenerationStatus.SUCCEEDED, status(f));
        assertEquals(asset.id(), media.existingCandidate(f.id(), "primary").orElseThrow());
        assertEquals(asset.byteSize(), jdbc.queryForObject("SELECT media_bytes FROM creator WHERE id=?", Long.class, f.owner()));
        assertEquals(1, f.provider().submissions.get());
    }

    @Test void freshWorkerResumesQueryAndArchivesExactlyOneResult(){
        var f=fixture();var first=worker(f,url->new ByteArrayInputStream(wav()));assertTrue(first.runOnce());assertEquals(GenerationStatus.RUNNING,status(f));
        f.time().advance(11);var afterRestart=worker(f,url->new ByteArrayInputStream(wav()));assertTrue(afterRestart.runOnce());assertEquals(GenerationStatus.SAVING,status(f));
        assertTrue(afterRestart.runOnce());assertEquals(GenerationStatus.SUCCEEDED,status(f));assertEquals(1,f.provider().submissions.get());
        var asset=media.list(f.owner(),f.work()).get(0);assertEquals("GENERATED",asset.origin());assertEquals(asset.id(),media.store(f.id(),f.work(),new ByteArrayInputStream(wav())));assertEquals(1,media.list(f.owner(),f.work()).size());
    }
    @Test void unknownSubmissionIsNeverAutomaticallySubmittedAgain(){
        var f=fixture();f.provider().unknown=true;var w=worker(f,url->new ByteArrayInputStream(wav()));assertTrue(w.runOnce());assertEquals(GenerationStatus.SUBMISSION_UNKNOWN,status(f));f.time().advance(3600);assertFalse(w.runOnce());assertEquals(1,f.provider().submissions.get());
    }
    @Test void unknownWithoutExternalIdDoesNotBlockAnotherCreatorsQueuedTask(){
        var first=fixture();first.provider().unknown=true;var w=worker(first,url->new ByteArrayInputStream(wav()));assertTrue(w.runOnce());
        var other=fixture(first.provider(),first.time());
        first.provider().unknown=false;assertTrue(w.runOnce());assertEquals(GenerationStatus.RUNNING,status(other));assertEquals(GenerationStatus.SUBMISSION_UNKNOWN,status(first));assertEquals(2,first.provider().submissions.get());
    }
    @Test void timedOutSubmissionFreesTheLastSlotWithoutResubmitting() {
        var first = fixture();
        first.provider().unknown = true;
        try (var worker = worker(first, url -> new ByteArrayInputStream(wav())).withConcurrencyLimit(1)) {
            assertTrue(worker.runOnce());
            assertEquals(GenerationStatus.SUBMISSION_UNKNOWN, status(first));
            var next = fixture(first.provider(), first.time());
            first.provider().unknown = false;
            assertFalse(worker.runOnce());
            assertEquals(GenerationStatus.QUEUED, status(next));
            first.time().advance(ExecutionRepository.CHECKING_GRACE_SECONDS);
            assertTrue(worker.runOnce());
            assertEquals(GenerationStatus.RUNNING, status(next));
            assertEquals(GenerationStatus.SUBMISSION_UNKNOWN, status(first));
            assertEquals(2, first.provider().submissions.get());
        }
    }

    @Test void unknownWithExternalIdResumesReadOnlyQueryAndArchivesWithoutResubmitting(){
        var f=fixture();var w=worker(f,url->new ByteArrayInputStream(wav()));assertTrue(w.runOnce());
        jdbc.update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN' WHERE id=?",f.id());f.time().advance(11);
        assertTrue(w.runOnce());assertEquals(GenerationStatus.SAVING,status(f));assertTrue(w.runOnce());assertEquals(GenerationStatus.SUCCEEDED,status(f));
        assertEquals(1,f.provider().submissions.get());assertEquals(1,f.provider().queries.get());
    }
    @Test void checkingQueryFailureBacksOffWithoutSubmittingAgain(){
        var f=fixture();var w=worker(f,url->new ByteArrayInputStream(wav()));assertTrue(w.runOnce());
        jdbc.update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN' WHERE id=?",f.id());f.time().advance(11);f.provider().queryFailure=true;
        assertTrue(w.runOnce());assertEquals(GenerationStatus.RUNNING,status(f));assertFalse(w.runOnce());f.time().advance(21);assertTrue(w.runOnce());
        assertEquals(GenerationStatus.SAVING,status(f));assertEquals(1,f.provider().submissions.get());assertEquals(2,f.provider().queries.get());
    }
    @Test void expiredSubmittingLeaseBecomesUnknownWithoutCallingProvider(){
        var f=fixture();String token=UUID.randomUUID().toString();var claimed=repository.claim(f.provider().name(),token,f.time().instant(),f.time().instant().plusSeconds(120));assertTrue(claimed.isPresent());assertTrue(repository.startSubmission(f.id(),token,f.time().instant()));f.time().advance(121);
        assertTrue(worker(f,url->new ByteArrayInputStream(wav())).runOnce());assertEquals(GenerationStatus.SUBMISSION_UNKNOWN,status(f));assertEquals(0,f.provider().submissions.get());
    }
    @Test void failedArchiveCanBeRetriedWithoutRegeneration(){
        var f=fixture();AtomicInteger downloads=new AtomicInteger();var w=worker(f,url->{downloads.incrementAndGet();throw new IOException("模拟下载失败");});w.runOnce();f.time().advance(11);w.runOnce();w.runOnce();f.time().advance(61);w.runOnce();assertEquals(GenerationStatus.FAILED,status(f));assertEquals(2,downloads.get());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->f.api().retryArchive(identity.create().creatorId(),f.work(),f.id()));
        f.api().retryArchive(f.owner(),f.work(),f.id());assertTrue(worker(f,url->new ByteArrayInputStream(wav())).runOnce());assertEquals(GenerationStatus.SUCCEEDED,status(f));assertEquals(1,f.provider().submissions.get());
    }
    @Test void prefetchStartsAfterPrimaryDownloadAndDoesNotDelayPrimaryRegistration(@TempDir java.nio.file.Path spool) throws Exception {
        var f=fixture();
        byte[] audio=wav();
        String secondUrl="https://audio.test/second.wav";
        f.provider().tracks=java.util.List.of(
            new MusicProvider.AudioInfo("first",1,f.provider().audioUrl),
            new MusicProvider.AudioInfo("second",1,secondUrl));
        var primaryEof=new CountDownLatch(1);
        var prefetchStarted=new CountDownLatch(1);
        var primaryRegistered=new CountDownLatch(1);
        var releaseSecond=new CountDownLatch(1);
        var secondaryDownloads=new AtomicInteger();
        AudioDownloader downloader=url->{
            if(url.equals(secondUrl)){
                assertEquals(0,primaryEof.getCount(),"首版必须先读完");
                secondaryDownloads.incrementAndGet();
                prefetchStarted.countDown();
                try{
                    if(!releaseSecond.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS))throw new IOException("第二版未释放");
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new InterruptedIOException();}
                return new ByteArrayInputStream(audio);
            }
            return new ByteArrayInputStream(audio){
                @Override public synchronized int read(byte[] bytes,int offset,int length){
                    int count=super.read(bytes,offset,length);
                    if(count==-1)primaryEof.countDown();
                    return count;
                }
            };
        };
        GeneratedAudioArchive archive=new GeneratedAudioArchive(){
            @Override public String store(String task,String work,InputStream input){throw new AssertionError("expected a candidate");}
            @Override public String storeCandidate(String task,String work,String candidate,MusicProvider.AudioInfo source,InputStream input){
                if(!candidate.equals("primary"))return media.storeCandidate(task,work,candidate,source,input);
                try{
                    byte[] received=input.readAllBytes();
                    assertTrue(prefetchStarted.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS),"第二版下载应与首版上传重叠");
                    var saved=media.storeCandidate(task,work,candidate,source,new ByteArrayInputStream(received));
                    primaryRegistered.countDown();
                    return saved;
                }catch(InterruptedException interrupted){
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }catch(IOException failure){throw new UncheckedIOException(failure);}
            }
        };
        var executor=Executors.newSingleThreadExecutor();
        try(var w=new GenerationWorker(repository,f.provider(),downloader,archive,f.time(),Duration.ofMinutes(2),2)
                .withCandidates(candidates).withArchiveReadAhead(new ArchiveReadAhead(spool,1))){
            assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));
            f.time().advance(11);
            assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));
            var completion=executor.submit(()->w.runOnce(ExecutionRepository.Phase.ARCHIVE));
            try{
                assertTrue(primaryRegistered.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS),"第二版尚未下载完时应能试听首版");
                var current=f.api().list(f.owner(),f.work()).get(0);
                assertEquals(GenerationStatus.SAVING,current.status());
                assertNotNull(current.previewAssetId());
                assertFalse(completion.isDone());
            }finally{releaseSecond.countDown();}
            assertTrue(completion.get(TEST_WAIT_SECONDS,TimeUnit.SECONDS));
            assertEquals(GenerationStatus.SUCCEEDED,status(f));
            assertEquals(2,media.list(f.owner(),f.work()).size());
            assertEquals(1,secondaryDownloads.get());
        }finally{releaseSecond.countDown();executor.shutdownNow();}
    }

    @Test void failedPrefetchRetriesOnlyTheSecondaryWithTheRetryDownloadPolicy(@TempDir java.nio.file.Path spool) throws Exception {
        var f=fixture();
        String secondUrl="https://audio.test/retry-second.wav";
        f.provider().tracks=java.util.List.of(
            new MusicProvider.AudioInfo("first",1,f.provider().audioUrl),
            new MusicProvider.AudioInfo("second",1,secondUrl));
        var primaryDownloads=new AtomicInteger();
        var secondaryDownloads=new AtomicInteger();
        var retryDownloads=new AtomicInteger();
        AudioDownloader downloader=new AudioDownloader(){
            @Override public InputStream open(String url)throws IOException{
                if(url.equals(secondUrl)){
                    secondaryDownloads.incrementAndGet();
                    throw new DownloadFailure(Problem.READ_TIMEOUT);
                }
                primaryDownloads.incrementAndGet();
                return new ByteArrayInputStream(wav());
            }
            @Override public InputStream openForRetry(String url){
                assertEquals(secondUrl,url,"已保存的首版不应重新下载");
                retryDownloads.incrementAndGet();
                return new ByteArrayInputStream(wav());
            }
        };
        try(var w=worker(f,downloader).withCandidates(candidates).withArchiveReadAhead(new ArchiveReadAhead(spool,1))){
            assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));
            f.time().advance(11);
            assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));
            assertTrue(w.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertEquals(GenerationStatus.SAVING,status(f));
            var primaryAsset=f.api().list(f.owner(),f.work()).get(0).previewAssetId();
            assertNotNull(primaryAsset);
            assertEquals(1,primaryDownloads.get());
            assertEquals(1,secondaryDownloads.get());
            assertEquals(0,retryDownloads.get());
            f.time().advance(31);
            assertTrue(w.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertEquals(GenerationStatus.SUCCEEDED,status(f));
            assertEquals(primaryAsset,f.api().list(f.owner(),f.work()).get(0).assetId());
            assertEquals(1,primaryDownloads.get());
            assertEquals(1,secondaryDownloads.get());
            assertEquals(1,retryDownloads.get());
            assertEquals(2,media.list(f.owner(),f.work()).size());
            assertEquals(1,f.provider().submissions.get());
        }
    }

    @Test void firstCandidateIsPlayableWhileTheOtherIsSavingAndSurvivesTerminalFailure()throws IOException{
        var f=fixture();
        String secondUrl="https://audio.test/other.wav";
        f.provider().tracks=java.util.List.of(new MusicProvider.AudioInfo("first",1,f.provider().audioUrl),new MusicProvider.AudioInfo("other",1,secondUrl));
        var primaryDownloads=new AtomicInteger();
        var secondaryDownloads=new AtomicInteger();
        var w=worker(f,url->{
            if(!url.equals(secondUrl)){
                primaryDownloads.incrementAndGet();
                return new ByteArrayInputStream(wav());
            }
            var task=f.api().list(f.owner(),f.work()).get(0);
            assertEquals(GenerationStatus.SAVING,task.status());
            assertNull(task.assetId());
            assertNotNull(task.previewAssetId());
            assertEquals(task.previewAssetId(),media.selection(f.owner(),f.work()).assetId());
            try(var audio=media.open(f.owner(),f.work(),task.previewAssetId()).source().open()){
                assertArrayEquals(wav(),audio.readAllBytes());
            }
            if(secondaryDownloads.incrementAndGet()>2)return new ByteArrayInputStream(wav());
            return new InputStream(){
                @Override public int read()throws IOException{throw new AudioDownloader.DownloadFailure(AudioDownloader.Problem.READ_TIMEOUT);}
            };
        }).withCandidates(candidates);
        assertTrue(w.runOnce());
        f.time().advance(11);
        assertTrue(w.runOnce());
        assertTrue(w.runOnce());
        assertEquals(GenerationStatus.SAVING,status(f));
        f.time().advance(31);
        assertTrue(w.runOnce());
        var failed=f.api().list(f.owner(),f.work()).get(0);
        assertEquals(GenerationStatus.FAILED,failed.status());
        assertNotNull(failed.previewAssetId());
        assertEquals(1,media.list(f.owner(),f.work()).size());
        assertEquals(1,f.provider().queries.get());

        f.api().retryArchive(f.owner(),f.work(),f.id());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->f.api().retryArchive(f.owner(),f.work(),f.id()));
        assertTrue(w.runOnce());
        var complete=f.api().list(f.owner(),f.work()).get(0);
        assertEquals(GenerationStatus.SUCCEEDED,complete.status());
        assertEquals(failed.previewAssetId(),complete.assetId());
        assertNull(complete.previewAssetId());
        assertEquals(2,media.list(f.owner(),f.work()).size());
        assertEquals(1,primaryDownloads.get());
        assertEquals(3,secondaryDownloads.get());
        assertEquals(1,f.provider().submissions.get());
    }
    @Test void queryFailureRetainsExternalTaskAndCanResume(){
        var f=fixture();var w=worker(f,url->new ByteArrayInputStream(wav()));w.runOnce();f.time().advance(11);f.provider().queryFailure=true;w.runOnce();assertEquals(GenerationStatus.RUNNING,status(f));f.time().advance(31);w.runOnce();assertEquals(GenerationStatus.SAVING,status(f));assertEquals(1,f.provider().submissions.get());
    }
    @Test void taskLeasePreventsTwoWorkersFromSubmittingTheSameTask()throws Exception{
        var f=fixture();f.provider().entered=new CountDownLatch(1);f.provider().release=new CountDownLatch(1);var executor=Executors.newSingleThreadExecutor();
        try{var running=executor.submit(()->worker(f,url->new ByteArrayInputStream(wav())).runOnce());assertTrue(f.provider().entered.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS));assertFalse(worker(f,url->new ByteArrayInputStream(wav())).runOnce());f.provider().release.countDown();assertTrue(running.get(TEST_WAIT_SECONDS,TimeUnit.SECONDS));assertEquals(1,f.provider().submissions.get());}finally{f.provider().release.countDown();executor.shutdownNow();}
    }
    @Test void advertisedCreateAndReadWindowsSurviveWorkerReplacementWithoutMovingTheReceipt() {
        var upstream=new Provider(){
            public Submission submit(Request input,String key){if(submissions.incrementAndGet()==1)throw new Rejected("PROVIDER_RATE_LIMITED",Duration.ofSeconds(181));return new Submission("external-"+key);}
            public Result query(String id){if(queries.incrementAndGet()==1)throw new QueryRateLimited(Duration.ofSeconds(241));return new Result(id,GenerationStatus.SAVING,audioUrl);}
        };
        var f=fixture(upstream,new Time()); var spare=new Provider();
        java.util.function.Supplier<GenerationWorker> replace=()->{
            var route=new ResilientMusicProvider(upstream,f.time()); route.withAccounts(new MusicAccounts(route,java.util.Map.of(spare.name(),spare),java.util.Set.of()));
            return new GenerationWorker(repository,route,url->new ByteArrayInputStream(wav()),media,f.time(),Duration.ofMinutes(2),2);
        };
        try(var first=replace.get()){assertTrue(first.runOnce(ExecutionRepository.Phase.SUBMIT));}
        f.time().advance(180);
        try(var next=replace.get()) {
            assertFalse(next.runOnce(ExecutionRepository.Phase.SUBMIT)); f.time().advance(1); assertTrue(next.runOnce(ExecutionRepository.Phase.SUBMIT));
            f.time().advance(11); assertTrue(next.runOnce(ExecutionRepository.Phase.QUERY));
        }
        f.time().advance(240);
        try(var finalWorker=replace.get()) {
            assertFalse(finalWorker.runOnce(ExecutionRepository.Phase.QUERY)); f.time().advance(1);assertTrue(finalWorker.runOnce(ExecutionRepository.Phase.QUERY));
            assertTrue(finalWorker.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }
        assertEquals(2,upstream.submissions.get());assertEquals(2,upstream.queries.get());assertEquals(0,spare.submissions.get());
        assertEquals(GenerationStatus.SUCCEEDED,status(f));
    }
    @Test void pooledRejectionsStopAfterThreeAttemptsAcrossWorkerRestarts() {
        var f = fixture();
        f.provider().rejectionCode = "PROVIDER_RATE_LIMITED";
        var spare = new Provider();
        for (int scan = 1; scan <= 4; scan++) {
            var route = new ResilientMusicProvider(f.provider(), f.time());
            route.withAccounts(new MusicAccounts(route, java.util.Map.of(spare.name(), spare), java.util.Set.of()));
            try (var restarted = new GenerationWorker(repository, route, url -> new ByteArrayInputStream(wav()),
                    media, f.time(), Duration.ofMinutes(2), 2)) {
                assertTrue(restarted.runOnce(ExecutionRepository.Phase.SUBMIT));
                assertEquals(scan <= 3 ? GenerationStatus.QUEUED : GenerationStatus.FAILED, status(f));
                assertEquals(Math.min(scan, 3), f.provider().submissions.get());
                assertFalse(restarted.runOnce(ExecutionRepository.Phase.SUBMIT));
            }
            f.time().advance(61);
        }
        assertEquals(3, f.provider().submissions.get());
        assertEquals(0, spare.submissions.get());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND phase='SUBMIT' AND outcome='REJECTED'",
                Integer.class, f.id()));
        assertEquals("PROVIDER_RATE_LIMITED", f.api().list(f.owner(), f.work()).get(0).errorCode());
    }
    @Test void explicitRejectionFailsWithoutAutomaticRetry(){var f=fixture();f.provider().rejectionCode="PROVIDER_REJECTED";var w=worker(f,url->new ByteArrayInputStream(wav()));w.runOnce();assertEquals(GenerationStatus.FAILED,status(f));assertFalse(w.runOnce());assertEquals(1,f.provider().submissions.get());}
    @Test void concurrencyLimitOnePreservesSerialDispatchWhenRequested(){var f=fixture();var original=f.api().list(f.owner(),f.work()).get(0);f.api().submit(f.owner(),f.work(),original.revisionId(),UUID.randomUUID().toString());var w=worker(f,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(1);assertTrue(w.runOnce());assertFalse(w.runOnce());assertEquals(1,f.provider().submissions.get());assertEquals(1,f.api().list(f.owner(),f.work()).stream().filter(t->t.status()==GenerationStatus.QUEUED).count());}

    @Test void differentCreatorsCanGenerateTogetherUpToTheInFlightLimit(){
        var first=fixture();var second=fixture(first.provider(),first.time());var third=fixture(first.provider(),first.time());
        var w=worker(first,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(2);
        assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));
        assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));
        assertFalse(w.runOnce(ExecutionRepository.Phase.SUBMIT));
        assertEquals(2,first.provider().submissions.get());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM generation_task WHERE provider=? AND status='RUNNING'",Integer.class,first.provider().name()));
        // 查询仍可推进；进入归档后释放在途名额，不必等音频上传结束才提交下一首。
        first.time().advance(11);
        assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));
        assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));
        assertEquals(3,first.provider().submissions.get());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM generation_task WHERE provider=? AND status='SAVING'",Integer.class,first.provider().name()));
    }

    @Test void simultaneousWorkersReserveQueuedLeasesWithoutOvershootingTheLimit()throws Exception{
        var f=fixture();fixture(f.provider(),f.time());fixture(f.provider(),f.time());
        f.provider().entered=new CountDownLatch(2);f.provider().release=new CountDownLatch(1);
        var executor=Executors.newFixedThreadPool(2);
        try{
            var a=executor.submit(()->worker(f,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(2).runOnce(ExecutionRepository.Phase.SUBMIT));
            var b=executor.submit(()->worker(f,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(2).runOnce(ExecutionRepository.Phase.SUBMIT));
            assertTrue(f.provider().entered.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS),"不同任务的提交不能持有整段供应商锁");
            assertFalse(worker(f,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(2).runOnce(ExecutionRepository.Phase.SUBMIT));
            assertEquals(2,f.provider().submissions.get());
            f.provider().release.countDown();assertTrue(a.get(TEST_WAIT_SECONDS,TimeUnit.SECONDS));assertTrue(b.get(TEST_WAIT_SECONDS,TimeUnit.SECONDS));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM generation_task WHERE provider=? AND status='QUEUED'",Integer.class,f.provider().name()));
        }finally{f.provider().release.countDown();executor.shutdownNow();}
    }

    @Test void slowArchiveDoesNotBlockOtherCreatorsSubmissionOrQuery()throws Exception{
        var f=fixture();var w=worker(f,url->new ByteArrayInputStream(wav()));w.runOnce();f.time().advance(11);w.runOnce();
        var other=fixture(f.provider(),f.time());var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var executor=Executors.newSingleThreadExecutor();
        var slow=worker(f,url->{entered.countDown();try{if(!release.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS))throw new IOException("归档未释放");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}return new ByteArrayInputStream(wav());});
        try{
            var saving=executor.submit(()->slow.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertTrue(entered.await(TEST_WAIT_SECONDS,TimeUnit.SECONDS));
            assertTrue(w.runOnce(ExecutionRepository.Phase.SUBMIT));assertEquals(GenerationStatus.RUNNING,status(other));
            f.time().advance(11);assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));assertEquals(GenerationStatus.SAVING,status(other));
            assertEquals(2,f.provider().submissions.get());
            release.countDown();assertTrue(saving.get(TEST_WAIT_SECONDS,TimeUnit.SECONDS));assertEquals(GenerationStatus.SUCCEEDED,status(f));
        }finally{release.countDown();executor.shutdownNow();}
    }

    @Test void queuedLeaseCountsTowardCapacityAndExpiredOwnerCannotStartOrReleaseANewLease(){
        var f=fixture();fixture(f.provider(),f.time());String oldToken=UUID.randomUUID().toString();var now=f.time().instant();
        var claimed=repository.claim(f.provider().name(),oldToken,now,now.plusSeconds(120),ExecutionRepository.Phase.SUBMIT,1).orElseThrow();
        assertFalse(worker(f,url->new ByteArrayInputStream(wav())).withConcurrencyLimit(1).runOnce(ExecutionRepository.Phase.SUBMIT));
        assertTrue(repository.renew(f.provider().name(),claimed.task().id(),oldToken,now.plusSeconds(10),now.plusSeconds(130)));
        f.time().advance(131);
        assertFalse(repository.startSubmission(claimed.task().id(),oldToken,f.time().instant()));
        String newToken=UUID.randomUUID().toString();
        var replacement=repository.claim(f.provider().name(),newToken,f.time().instant(),f.time().instant().plusSeconds(120),ExecutionRepository.Phase.SUBMIT,1).orElseThrow();
        repository.release(replacement.task().id(),oldToken);
        assertEquals(newToken,jdbc.queryForObject("SELECT lease_token FROM generation_task WHERE id=?",String.class,replacement.task().id()));
        assertFalse(repository.renew(f.provider().name(),replacement.task().id(),oldToken,f.time().instant(),f.time().instant().plusSeconds(120)));
    }

    @Test void zeroDispatchLimitStillAllowsRecoveryAndArchiving(){
        var f=fixture();var w=worker(f,url->new ByteArrayInputStream(wav()));w.runOnce();fixture(f.provider(),f.time());
        w.withConcurrencyLimit(0);assertFalse(w.runOnce(ExecutionRepository.Phase.SUBMIT));
        f.time().advance(11);assertTrue(w.runOnce(ExecutionRepository.Phase.QUERY));assertTrue(w.runOnce(ExecutionRepository.Phase.ARCHIVE));
        assertEquals(GenerationStatus.SUCCEEDED,status(f));assertEquals(1,f.provider().submissions.get());
    }
    @Test void expiredAudioUrlIsRefreshedByReadonlyQueryWithoutResubmission(){var f=fixture();var w=worker(f,url->{if(url.endsWith("song.wav"))throw new AudioDownloader.DownloadFailure(AudioDownloader.Problem.LINK_EXPIRED);return new ByteArrayInputStream(wav());});w.runOnce();f.time().advance(11);w.runOnce();f.provider().audioUrl="https://audio.test/fresh.wav";w.runOnce();assertEquals(GenerationStatus.SAVING,status(f));f.time().advance(31);w.runOnce();assertEquals(GenerationStatus.SUCCEEDED,status(f));assertEquals(1,f.provider().submissions.get());assertEquals(2,f.provider().queries.get());}
}
