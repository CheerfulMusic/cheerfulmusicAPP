package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.creation.QuickCreationRepository;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.infrastructure.persistence.generation.ExecutionMapper;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcAudioCandidates;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcQuickCreationRepository;
import com.qingfeng.music.infrastructure.persistence.generation.MyBatisExecutionRepository;
import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import com.qingfeng.music.server.ai.AiTextQuota;
import com.qingfeng.music.infrastructure.persistence.credits.EnvironmentCreditsPricing;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcDailyQuota;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcLyricFreeAllowance;
import com.qingfeng.music.infrastructure.persistence.work.MyBatisWorkRepository;
import com.qingfeng.music.infrastructure.persistence.work.WorkMapper;
import com.qingfeng.music.server.web.app.CreationQuotes;
import com.qingfeng.music.work.application.WorkService;
import java.time.Clock;
import java.time.ZoneOffset;
import tools.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named="qf.summit.mysql-uuid",matches="[0-9a-fA-F-]{36}")
class SummitSchedulingMySqlTest {
    private HikariDataSource pool;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ExecutionMapper mapper;
    private WorkMapper workMapper;
    private com.qingfeng.music.infrastructure.persistence.media.MediaMapper mediaMapper;

    @BeforeAll void openDedicatedDatabase() throws Exception {
        String port=System.getProperty("qf.summit.mysql-port","");
        String schema=System.getProperty("qf.summit.mysql-schema","");
        assertTrue(port.matches("57[0-9]{3}") && schema.matches("qf_summit_[0-9]+"));
        var config=new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:"+port+"/"+schema+"?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true");
        config.setUsername("root");
        config.setMaximumPoolSize(16);
        pool=new HikariDataSource(config);
        db=new JdbcTemplate(pool);
        assertEquals(System.getProperty("qf.summit.mysql-uuid"),db.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals(Integer.parseInt(port),db.queryForObject("SELECT @@port",Integer.class));
        assertEquals("127.0.0.1",db.queryForObject("SELECT @@bind_address",String.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
        Flyway.configure().dataSource(pool).locations("classpath:db/migration").load().migrate();
        tx=new TransactionTemplate(new DataSourceTransactionManager(pool));
        var factoryBean=new SqlSessionFactoryBean();
        factoryBean.setDataSource(pool);
        var factory=java.util.Objects.requireNonNull(factoryBean.getObject());
        factory.getConfiguration().setMapUnderscoreToCamelCase(true);
        factory.getConfiguration().addMapper(ExecutionMapper.class);
        factory.getConfiguration().addMapper(WorkMapper.class);
        factory.getConfiguration().addMapper(com.qingfeng.music.infrastructure.persistence.media.MediaMapper.class);
        var session=new SqlSessionTemplate(factory);
        mapper=session.getMapper(ExecutionMapper.class);
        workMapper=session.getMapper(WorkMapper.class);
        mediaMapper=session.getMapper(com.qingfeng.music.infrastructure.persistence.media.MediaMapper.class);
    }

    @AfterAll void close(){if(pool!=null)pool.close();}

    @Test void concurrentQuotesKeepUniqueReceiptsPerCreatorUnderInnoDb() throws Exception {
        var clock=Clock.systemUTC();
        var manager=java.util.Objects.requireNonNull(tx.getTransactionManager());
        var quotes=new CreationQuotes(db,manager,new WorkService(new MyBatisWorkRepository(workMapper)),
                new JdbcCreditsLedger(db,tx),new EnvironmentCreditsPricing(new StandardEnvironment()),
                new JdbcLyricFreeAllowance(db,clock,ZoneOffset.UTC),new JdbcDailyQuota(db,clock,ZoneOffset.UTC),
                new ObjectMapper());
        int writers=12;
        var owners=new ArrayList<String>();
        for (int i=0;i<writers;i++) owners.add(id());
        db.batchUpdate("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",
                owners.stream().map(owner->new Object[]{owner}).toList());
        var pool=Executors.newFixedThreadPool(writers);
        var ready=new CountDownLatch(writers);
        var start=new CountDownLatch(1);
        String sharedKey=id();
        try {
            var sharedReceipts=new ArrayList<java.util.concurrent.Future<String>>();
            for (String owner:owners) {
                sharedReceipts.add(pool.submit(()->{
                    ready.countDown();
                    assertTrue(start.await(10,TimeUnit.SECONDS));
                    for (int n=0;n<8;n++) {
                        String key=id();
                        var offer=quotes.offerForConversation(CreationQuotes.Action.AVATAR,owner,null,key,"avatar",null);
                        assertEquals(offer.id(),quotes.offerForConversation(CreationQuotes.Action.AVATAR,owner,null,key,"avatar",null).id());
                    }
                    return quotes.offerForConversation(CreationQuotes.Action.AVATAR,owners.get(0),null,sharedKey,"avatar",null).id();
                }));
            }
            assertTrue(ready.await(10,TimeUnit.SECONDS));
            start.countDown();
            var unique=new HashSet<String>();
            for (var receipt:sharedReceipts) unique.add(receipt.get(30,TimeUnit.SECONDS));
            assertEquals(1,unique.size());
            assertEquals(writers*8+1,db.queryForObject("SELECT COUNT(*) FROM creation_quote WHERE action_name='AVATAR'",Integer.class));
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test void duplicateQuickRequestsReturnOneDurableReceiptForEachOfOneThousandCreators() throws Exception {
        var quick=new JdbcQuickCreationRepository(db,tx);
        var inputs=new ArrayList<Object[]>();
        for(int i=0;i<1000;i++)inputs.add(new Object[]{id()});
        db.batchUpdate("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",inputs);
        db.batchUpdate("""
            INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
            VALUES(?,?,'self','OTHER','story','','pop','title',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,inputs.stream().map(row->new Object[]{row[0],row[0]}).toList());
        var tasks=new ArrayList<Callable<String>>();
        for(var row:inputs){
            String owner=(String)row[0];
            String key=id();
            for(int replay=0;replay<2;replay++)tasks.add(()->{
                var request=new QuickCreationRepository.Entry(id(),owner,owner,1,key,"en","QUEUED",id(),id(),null,null,null,null,Instant.now());
                return quick.create(request).id();
            });
        }
        var threads=Executors.newFixedThreadPool(12);
        try{
            var seen=new HashSet<String>();
            for(var result:threads.invokeAll(tasks))seen.add(result.get());
            assertEquals(1000,seen.size());
            assertEquals(1000,db.queryForObject("SELECT COUNT(*) FROM quick_creation",Integer.class));
        }finally{threads.shutdownNow();}
    }

    @Test void regularAndVocalQueuesShareOneAdmissionAcrossIndependentClaimers() throws Exception {
        String route="kie-suno:east";
        String vocal=MusicAccounts.vocalQueue(route);
        String work=work();
        insertTask(work,route);
        insertTask(work,vocal);
        var start=new CountDownLatch(1);
        var workers=Executors.newFixedThreadPool(8);
        var claims=new ArrayList<java.util.concurrent.Future<java.util.Optional<ExecutionRepository.Execution>>>();
        try{
            for(int index=0;index<8;index++){
                String queue=index%2==0?route:vocal;
                var repo=repository();
                claims.add(workers.submit(()->{
                    start.await();
                    Instant now=Instant.now();
                    return repo.claim(queue,id(),now,now.plusSeconds(60),ExecutionRepository.Phase.SUBMIT,1);
                }));
            }
            start.countDown();
            var winners=new ArrayList<ExecutionRepository.Execution>();
            for(var future:claims)future.get(15,TimeUnit.SECONDS).ifPresent(winners::add);
            assertEquals(1,winners.size());
            var winner=winners.get(0);
            assertTrue(repository().startSubmission(winner.task().id(),winner.leaseToken(),Instant.now()));
            repository().unknown(winner.task().id(),winner.leaseToken(),"SUBMISSION_UNKNOWN",Instant.now());
            repository().release(winner.task().id(),winner.leaseToken());
            for(String queue:List.of(route,vocal)){
                var now=Instant.now();
                assertTrue(repository().claim(queue,id(),now,now.plusSeconds(60),ExecutionRepository.Phase.SUBMIT,1).isEmpty());
            }
            assertEquals("SUBMISSION_UNKNOWN",db.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,winner.task().id()));
            assertEquals(route,MusicAccounts.musicQueue(winner.task().provider()));
        }finally{workers.shutdownNow();}
    }

    @Test void onlyTheCurrentUnacceptedSubmissionCanBeDeferred() {
        String route="kie-suno:deferral";
        String task=insertTask(work(),route);
        var repo=repository();
        Instant now=Instant.now();
        String token=id();
        assertEquals(task,repo.claim(route,token,now,now.plusSeconds(60),ExecutionRepository.Phase.SUBMIT,1).orElseThrow().task().id());
        assertTrue(repo.startSubmission(task,token,Instant.now()));
        assertFalse(repo.deferUnaccepted(task,id(),"PROVIDER_RATE_LIMITED",now,now.plusSeconds(5)));
        assertTrue(repo.deferUnaccepted(task,token,"PROVIDER_RATE_LIMITED",now,now));
        repo.release(task,token);
        String nextToken=id();
        Instant later=Instant.now();
        assertTrue(repo.claim(route,nextToken,later,later.plusSeconds(60),ExecutionRepository.Phase.SUBMIT,1).isPresent());
        assertTrue(repo.startSubmission(task,nextToken,Instant.now()));
        repo.unknown(task,nextToken,"SUBMISSION_UNKNOWN",Instant.now());
        assertFalse(repo.deferUnaccepted(task,nextToken,"PROVIDER_RATE_LIMITED",later,later.plusSeconds(30)));
    }

    @Test void accountRateWindowsAreIndependentAndSharedAcrossRestarts(){
        for(String alias:List.of("primary","music-b","music-c","music-d")){
            var first=new KieRequestLimiter(db,tx,alias,18,8,Duration.ofMillis(40));
            first.beforeCreate();
            first.beforeRead();
            var second=new KieRequestLimiter(db,tx,alias,18,8,Duration.ofMillis(40));
            assertThrows(KieRequestLimiter.Unavailable.class,second::beforeCreate);
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM generation_worker_lock WHERE provider IN (?,?)",
                Integer.class,"kie-rate:"+alias+":CREATE","kie-rate:"+alias+":READ"));
        }
    }

    @Test void geminiDailyRequestsSurviveAWorkerRestart(){
        var env=new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("limits",Map.of("qingfeng.ai.capacity.text.gemini.daily-requests","2")));
        var endpoint=URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");
        new AiTextQuota(db,tx,env).reserve("gemini",endpoint,200).accept(120);
        new AiTextQuota(db,tx,env).reserve("gemini",endpoint,200).accept(90);
        assertEquals("AI_PROVIDER_RATE_LIMITED",assertThrows(DomainException.class,
            ()->new AiTextQuota(db,tx,env).reserve("gemini",endpoint,20)).code());
        assertEquals(210,db.queryForObject("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope='gemini' AND period_kind='DAY'",Integer.class));
    }

    @Test void automaticCoverKeepsOverflowQueuedUnderTheRealDatabaseBudget(){
        var covers=new com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs(db,tx);
        String one=insertTask(work(),"kie-suno"),two=insertTask(work(),"kie-suno");
        covers.enqueue(one);
        covers.enqueue(two);
        var claimed=covers.claim(1,400,true,Instant.now()).orElseThrow();
        String waiting=claimed.task().equals(one)?two:one;
        assertTrue(covers.claim(1,400,true,Instant.now()).isEmpty());
        assertEquals("COVER_QUEUED/DAILY_LIMIT",db.queryForObject(
            "SELECT CONCAT(state,'/',last_error) FROM task_event_outbox WHERE event_key=? AND topic='music.cover'",String.class,waiting));
        String first=insertTask(work(),"kie-suno"),second=insertTask(work(),"kie-suno");
        covers.enqueue(first);
        covers.enqueue(second);
        assertTrue(covers.claim(100,1,true,Instant.now()).isEmpty());
        assertEquals(2,db.queryForObject("""
                SELECT COUNT(*) FROM task_event_outbox WHERE event_key IN (?,?) AND topic='music.cover'
                  AND state='COVER_QUEUED' AND last_error='IMAGE_MINUTE_LIMIT'
                  AND next_attempt_at>CURRENT_TIMESTAMP AND next_attempt_at<=TIMESTAMPADD(SECOND,61,CURRENT_TIMESTAMP)
                """,Integer.class,first,second));
        covers.accepted(claimed,"https://example.org/completed-cover");
        assertEquals(claimed.task(),covers.claim(1,1,true,Instant.now()).orElseThrow().task());
    }

    @Test void archiveWorkerChecksExactStoredAddressAndTask(){
        String work=work(),task=insertTask(work,"kie-suno:archive");
        String url="https://example.org/music/Audio?sig=ABC";
        db.update("UPDATE generation_task SET status='SAVING',provider_task_id=?,audio_url=? WHERE id=?",id(),url,task);
        var archive=new JdbcAudioCandidates(db);
        assertTrue(archive.matchesRecordedUrl(task,"primary",url));
        assertFalse(archive.matchesRecordedUrl(task,"primary",url.toLowerCase(java.util.Locale.ROOT)));
        assertFalse(archive.matchesRecordedUrl(task,"other",url));
        assertFalse(archive.matchesRecordedUrl(id(),"primary",url));
    }

    @Test void archiveChargesActualBytesOnceAndRollsBackAnOverCapacityCandidate(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        String work=work(), task=insertTask(work,"kie-suno:quota");
        var repo=new com.qingfeng.music.infrastructure.persistence.media.MyBatisMediaRepository(mediaMapper,tx.getTransactionManager());
        long limit=20L*1024*1024;
        var media=new com.qingfeng.music.media.application.MediaService(new WorkService(new MyBatisWorkRepository(workMapper)),
                repo,new com.qingfeng.music.infrastructure.storage.LocalMediaFileStore(directory),limit);
        var format=new javax.sound.sampled.AudioFormat(8000,16,1,true,false);
        var bytes=new java.io.ByteArrayOutputStream();
        try(var pcm=new javax.sound.sampled.AudioInputStream(new java.io.ByteArrayInputStream(new byte[16000]),format,8000)){
            javax.sound.sampled.AudioSystem.write(pcm,javax.sound.sampled.AudioFileFormat.Type.WAVE,bytes);
        }
        byte[] wav=bytes.toByteArray();
        db.update("UPDATE creator SET media_bytes=? WHERE id=?",limit-wav.length-1,work);
        var start=new CountDownLatch(1);
        var pool=Executors.newFixedThreadPool(4);
        try {
            var copies=new ArrayList<java.util.concurrent.Future<String>>();
            for(int i=0;i<4;i++) copies.add(pool.submit(()->{
                start.await();
                return media.storeCandidate(task,work,"primary",null,new java.io.ByteArrayInputStream(wav));
            }));
            start.countDown();
            var ids=new HashSet<String>();
            for(var copy:copies) ids.add(copy.get(20,TimeUnit.SECONDS));
            assertEquals(1,ids.size());
            assertEquals(limit-1,db.queryForObject("SELECT media_bytes FROM creator WHERE id=?",Long.class,work));
            String id=ids.iterator().next();
            assertEquals(id,media.existingCandidate(task,"primary").orElseThrow());
            var denied=assertThrows(DomainException.class,()->media.storeCandidate(task,work,"alternate",null,new java.io.ByteArrayInputStream(wav)));
            assertEquals("STORAGE_QUOTA_EXCEEDED",denied.code());
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM media_asset WHERE generation_task_id=?",Integer.class,task));
            assertEquals(limit-1,db.queryForObject("SELECT media_bytes FROM creator WHERE id=?",Long.class,work));
            try(var objects=java.nio.file.Files.list(directory)){assertEquals(1,objects.count());}
        } finally {pool.shutdownNow();}
    }

    @Test void recoveredArchiveOwnsItsAttemptAndSettlesItWithTheTask() {
        String queue="kie-suno:reclaim", work=work(), task=insertTask(work,queue);
        db.update("UPDATE generation_task SET status='SAVING' WHERE id=?",task);
        var repo=repository();
        var now=Instant.now().plusSeconds(2);
        String expired=id(), active=id(), last=id();
        assertTrue(repo.claim(queue,expired,now,now.plusSeconds(2),ExecutionRepository.Phase.ARCHIVE,3).isPresent());
        var next=now.plusSeconds(3);
        assertTrue(repo.claim(queue,active,next,next.plusSeconds(4),ExecutionRepository.Phase.ARCHIVE,3).isPresent());
        repo.archiveFailed(task,expired,5,true,next,next);
        repo.succeeded(task,expired,id(),next);
        assertEquals("UNKNOWN",db.queryForObject("SELECT outcome FROM generation_attempt WHERE id=? AND error_code='WORKER_INTERRUPTED' AND ended_at IS NOT NULL",String.class,expired));
        assertEquals("STARTED",db.queryForObject("SELECT outcome FROM generation_attempt WHERE id=?",String.class,active));
        repo.archiveFailed(task,active,1,false,next,next);
        assertEquals("RETRY",db.queryForObject("SELECT outcome FROM generation_attempt WHERE id=? AND ended_at IS NOT NULL",String.class,active));
        repo.release(task,active);
        assertTrue(repo.claim(queue,last,next,next.plusSeconds(4),ExecutionRepository.Phase.ARCHIVE,3).isPresent());
        repo.succeeded(task,last,id(),next);
        assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,task));
        assertEquals("COMPLETED",db.queryForObject("SELECT outcome FROM generation_attempt WHERE id=? AND ended_at IS NOT NULL",String.class,last));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND ended_at IS NULL",Integer.class,task));
    }

    @Test void invalidLyricsBacklogRejectsEvenAnApiOnlyInstanceAtStartup() {
        var env=new StandardEnvironment();
        var props=new java.util.HashMap<String,Object>();
        props.put("qingfeng.ai.capacity.worker-lanes","");
        props.put("qingfeng.ai.capacity.lyrics.backlog","2000");
        env.getPropertySources().addFirst(new MapPropertySource("deployment",props));
        assertThrows(IllegalArgumentException.class,()->new com.qingfeng.music.server.ai.AiCapacity(env));
        props.put("qingfeng.ai.capacity.lyrics.backlog","1000");
        var settings=new com.qingfeng.music.server.ai.AiCapacity(env);
        assertEquals(1000,settings.limits(com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.Lane.LYRICS).backlog());
    }

    @Test void archiveSkipsLockedHeadEvenWhenItSpansTheOldCandidateWindow() throws Exception {
        String queue = "kie-suno:locked-head", work = work();
        var locked = new ArrayList<String>();
        for (int i = 0; i < 24; i++) locked.add(insertTask(work,queue));
        String free = insertTask(work,queue);
        db.update("UPDATE generation_task SET status='SAVING', next_attempt_at=TIMESTAMPADD(SECOND,-30,NOW(6)) WHERE provider=?",queue);
        db.update("UPDATE generation_task SET next_attempt_at=NOW(6) WHERE id=?",free);
        var repo = repository();
        var now = Instant.now().plusSeconds(1);
        String old = id();
        assertTrue(repo.lockProvider(queue,old,now,now.plusSeconds(60)));
        assertTrue(repo.claim(queue,id(),now,now.plusSeconds(60),ExecutionRepository.Phase.ARCHIVE,0).isEmpty());
        repo.unlockProvider(queue,old);
        var executor = Executors.newSingleThreadExecutor();
        try (var connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try (var stmt = connection.prepareStatement("SELECT id FROM generation_task WHERE id=? FOR UPDATE")) {
                for (String id : locked) {
                    stmt.setString(1,id);
                    try (var row = stmt.executeQuery()) { assertTrue(row.next()); }
                }
                var claim = executor.submit(() -> repo.claim(queue,id(),now,now.plusSeconds(60),ExecutionRepository.Phase.ARCHIVE,0));
                assertEquals(free,claim.get(5,TimeUnit.SECONDS).orElseThrow().task().id());
            } finally { connection.rollback(); }
        } finally { executor.shutdownNow(); }
        assertTrue(locked.contains(repo.claim(queue,id(),now,now.plusSeconds(60),ExecutionRepository.Phase.ARCHIVE,0)
                .orElseThrow().task().id()));
    }

    @Test void fortyEightArchiveWorkersReserveOneThousandDistinctTasksExactlyOnce() throws Exception {
        String queue = "kie-suno:archive-peak", work = work();
        var rows = new ArrayList<Object[]>();
        for (int i = 0; i < 1000; i++) rows.add(new Object[]{id(),work,work,id(),queue});
        db.batchUpdate("""
            INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,
                created_at,updated_at,next_attempt_at) VALUES(?,?,?,1,?,'title','text','pop',?,'SAVING',NOW(6),NOW(6),NOW(6))
            """,rows);
        mapper.ensureProvider(queue);
        var repo = repository();
        var remaining = new CountDownLatch(rows.size());
        var seen = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var duplicates = new java.util.concurrent.atomic.AtomicInteger();
        var now = Instant.now().plusSeconds(1);
        long start = System.nanoTime();
        try (var dispatcher = new com.qingfeng.music.generation.application.GenerationDispatcher(
                Duration.ofMillis(5),0,0,48, phase -> {
                    var next = repo.claim(queue,id(),now,now.plusSeconds(600),phase,0);
                    next.ifPresent(claim -> {
                        if (!seen.add(claim.task().id())) duplicates.incrementAndGet();
                        remaining.countDown();
                    });
                    return next.isPresent();
                })) {
            dispatcher.start();
            assertTrue(remaining.await(90,TimeUnit.SECONDS), "remaining archive leases: " + remaining.getCount());
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        assertEquals(0,duplicates.get());
        assertEquals(rows.size(),seen.size());
        assertEquals(rows.size(),db.queryForObject("""
            SELECT COUNT(*) FROM generation_task g JOIN generation_attempt a ON a.id=g.lease_token AND a.task_id=g.id
            WHERE g.provider=? AND a.phase='ARCHIVE' AND a.outcome='STARTED' AND g.status='SAVING'
            """,Integer.class,queue));
        System.out.printf("archiveLeaseBenchmark tasks=%d workers=48 elapsedMs=%d duplicateLeases=%d%n", seen.size(),elapsedMs,duplicates.get());
    }

    private MyBatisExecutionRepository repository(){
        return new MyBatisExecutionRepository(mapper).withCredits(db,tx,null).shareVocalAccountLimits(true);
    }

    private String work(){
        String work=id();
        db.update("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",work);
        db.update("""
            INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
            VALUES(?,?,'self','OTHER','story','','pop','title',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,work,work);
        db.update("INSERT INTO lyric_revision(id,work_id,work_version,title,lyrics,source,confirmed,created_at) VALUES(?,?,1,'title','text','MANUAL',TRUE,CURRENT_TIMESTAMP)",work,work);
        return work;
    }

    private String insertTask(String work,String queue){
        String task=id();
        db.update("""
            INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,
                created_at,updated_at,next_attempt_at) VALUES(?,?,?,1,?,'title','text','pop',?,'QUEUED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,task,work,work,id(),queue);
        return task;
    }

    private static String id(){return UUID.randomUUID().toString();}
}
