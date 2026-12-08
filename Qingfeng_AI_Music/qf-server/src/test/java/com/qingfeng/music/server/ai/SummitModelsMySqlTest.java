package com.qingfeng.music.server.ai;

import com.qingfeng.music.common.concurrent.AgentRequestScope;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.application.CoverImageProvider;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.Job;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.Lane;
import com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs;
import com.qingfeng.music.infrastructure.provider.GeminiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.LyricsWireJournal;
import com.qingfeng.music.infrastructure.provider.OpenAiLyricsWriter;
import com.qingfeng.music.infrastructure.provider.RetryAfter;
import com.qingfeng.music.lyrics.application.LyricsDispatchSignal;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named="qf.summit.mysql-uuid",matches="[0-9a-fA-F-]{36}")
class SummitModelsMySqlTest {
    private static final URI GPT = URI.create("https://api.openai.com/v1/responses");
    private static final URI GEMINI = URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");
    private static final URI SEED = URI.create("https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions");
    private static final String DRAFT = "{\"model\":\"model\",\"max_tokens\":8}";
    private static final String REVIEW = "{\"model\":\"model\",\"max_tokens\":10}";
    private static final LyricsWireJournal.Reply SAVED = new LyricsWireJournal.Reply(200,
        "{\"usage\":{\"total_tokens\":3}}","offline-provider-receipt",null);
    private HikariDataSource pool;
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private JdbcAiWorkQueue queue;

    @BeforeAll void openVerifiedEmptySchema() {
        String port=System.getProperty("qf.summit.mysql-port","");
        String schema=System.getProperty("qf.summit.model-schema","");
        assertTrue(port.matches("57[0-9]{3}") && schema.matches("qf_summit_[0-9]+"));
        var config=new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:"+port+"/"+schema+
            "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true");
        config.setUsername("root");
        config.setMaximumPoolSize(16);
        pool=new HikariDataSource(config);
        db=new JdbcTemplate(pool);
        assertEquals(System.getProperty("qf.summit.mysql-uuid"),db.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals(Integer.parseInt(port),db.queryForObject("SELECT @@port",Integer.class));
        assertEquals("127.0.0.1",db.queryForObject("SELECT @@bind_address",String.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
        Flyway.configure().dataSource(pool).locations("classpath:db/migration").load().migrate();
        manager=new DataSourceTransactionManager(pool);
        queue=new JdbcAiWorkQueue(db,new TransactionTemplate(manager),Duration.ofSeconds(180));
    }

    @AfterAll void close() { if(pool!=null) pool.close(); }
    private static String id() { return UUID.randomUUID().toString(); }
    private String work() {
        String work=id();
        db.update("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",work);
        db.update("""
            INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
            VALUES(?,?,'self','OTHER','story','','pop','title',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,work,work);
        return work;
    }
    private Job leased() {
        String work=work(),key=id();
        db.update("""
            INSERT INTO lyrics_composition_request(work_id,request_key,status,created_at)
            VALUES(?,?,'PENDING',CURRENT_TIMESTAMP)
            """,work,key);
        String job=JdbcAiWorkQueue.identity(Lane.LYRICS,work,key);
        db.update("""
            INSERT INTO ai_capacity_job(id,lane,scope_id,request_key,owner_id,fingerprint,state,stage,
              created_at,updated_at,next_attempt_at,queue_until,lease_token,lease_until)
            VALUES(?,'LYRICS',?,?,?,?,'RUNNING','START',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
              TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP),?,TIMESTAMPADD(MINUTE,3,CURRENT_TIMESTAMP))
            """,job,work,key,work,job,id());
        return queue.find(Lane.LYRICS,work,work,key).orElseThrow();
    }
    private Job replaceLease(Job old) {
        assertEquals(1,db.update("UPDATE ai_capacity_job SET lease_token=? WHERE id=? AND lease_token=?",id(),old.id(),old.token()));
        return queue.find(Lane.LYRICS,old.owner(),old.scope(),old.requestKey()).orElseThrow();
    }
    private SummitLyrics node(String account,int primaryBudget,int backupBudget) {
        return node(account,primaryBudget,backupBudget,db,manager);
    }
    private SummitLyrics node(String account,int primaryBudget,int backupBudget,JdbcTemplate jdbc,DataSourceTransactionManager transactions) {
        return node(account,primaryBudget,backupBudget,jdbc,transactions,false,"model");
    }
    private SummitLyrics seedNode(String account,int primaryBudget,int backupBudget) {
        return node(account,primaryBudget,backupBudget,db,manager,true,"model");
    }
    private SummitLyrics node(String account,int primaryBudget,int backupBudget,JdbcTemplate jdbc,
                              DataSourceTransactionManager transactions,boolean seed,String primaryModel) {
        var env=new StandardEnvironment();
        var props=new HashMap<String,Object>();
        String backup=seed ? "byteplus" : "gemini";
        for (String name : new String[]{"openai",backup}) {
            String prefix="qingfeng.ai.capacity.text."+name+".";
            props.put(prefix+"account",account+name);
            props.put(prefix+"daily-tokens","openai".equals(name)?primaryBudget:backupBudget);
            props.put(prefix+"daily-requests",2000);
            props.put(prefix+"rpm",100);
            props.put(prefix+"tpm",20000);
        }
        env.getPropertySources().addFirst(new MapPropertySource("isolated budgets",props));
        // The journal is a storage boundary. No provider credential, transport or completion is needed.
        var a=new SummitLyrics.Route("openai",primaryModel,GPT,new OpenAiLyricsWriter("",primaryModel),100,40);
        var b=new SummitLyrics.Route(backup,"model",seed ? SEED : GEMINI,
            seed ? new com.qingfeng.music.infrastructure.provider.BytePlusLyricsWriter("","model") : new GeminiLyricsWriter("","model"),
            100,40);
        return new SummitLyrics(jdbc,transactions,new AiTextQuota(jdbc,new TransactionTemplate(transactions),env),a,b,0,3,true,
            seed ? Duration.ofSeconds(30) : null, "model".equals(primaryModel) ? java.util.List.of()
                : java.util.List.of(new SummitLyrics.Route("openai","model",GPT,new OpenAiLyricsWriter("","model"),100,40)));
    }
    private long sum(String query,Object... args) { return db.queryForObject(query,Long.class,args); }
    private String provider(Job job) { return db.queryForObject("SELECT provider FROM summit_lyric_run WHERE job_id=?",String.class,job.id()); }

    @Test void independentClaimersCannotOverbookBothDailyBudgets() throws Exception {
        String accounts=id();
        var a=node(accounts,400,300);
        var b=node(accounts,400,300);
        var work=new ArrayList<Callable<Boolean>>();
        for(int i=0;i<20;i++) {
            Job job=leased();
            var instance=i%2==0?a:b;
            work.add(()->{
                try { instance.open(job); return true; }
                catch(LyricsDispatchSignal limited) { assertEquals(LyricsDispatchSignal.Reason.RETRY,limited.reason()); return false; }
            });
        }
        var pool=Executors.newFixedThreadPool(10);
        try {
            int count=0;
            for(var result:pool.invokeAll(work)) if(result.get())count++;
            assertEquals(7,count);
        } finally { pool.shutdownNow(); }
        assertEquals(700,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope IN (?,?) AND period_kind='DAY'",accounts+"openai",accounts+"gemini"));
        assertEquals(14,sum("SELECT SUM(requests) FROM ai_capacity_model_usage WHERE account_scope IN (?,?) AND period_kind='DAY'",accounts+"openai",accounts+"gemini"));
    }

    @Test void oneThousandOrdersAndTheirCrossInstanceReplaysHoldExactlyTwoThousandCalls() throws Exception {
        String account=id();
        var first=node(account,50000,50000);
        var second=node(account,50000,50000);
        var entries=new ArrayList<Job>();
        for (int i=0;i<1000;i++) entries.add(leased());
        var operations=new ArrayList<Callable<Void>>();
        for (Job entry:entries) {
            operations.add(()->{ first.open(entry); return null; });
            operations.add(()->{ second.open(entry); return null; });
        }
        var workers=Executors.newFixedThreadPool(12);
        long start=System.nanoTime();
        try {
            for (var result:workers.invokeAll(operations)) result.get();
        } finally { workers.shutdownNow(); }
        assertEquals(1000,sum("SELECT COUNT(*) FROM summit_lyric_run WHERE account_scope IN (?,?)",account+"openai",account+"gemini"));
        for (String provider:java.util.List.of("openai","gemini")) {
            assertEquals(500,sum("SELECT COUNT(*) FROM summit_lyric_run WHERE account_scope=?",account+provider));
            assertEquals(1000,sum("SELECT requests FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",account+provider));
        }
        assertEquals(0,sum("""
            SELECT COUNT(*) FROM summit_lyric_call c INNER JOIN summit_lyric_run r ON c.job_id=r.job_id
            WHERE r.account_scope IN (?,?)
            """,account+"openai",account+"gemini"));
        System.out.printf("lyricsAdmissionBenchmark orders=1000 opens=2000 sharedHolds=1000 outboundCalls=0 elapsedMs=%d%n",
            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
    }

    @Test void openAiDailySpendAndRateBudgetsSettleIndependently() {
        for (int input : new int[]{20,25}) {
            String accounts=id(), scope=accounts+"openai";
            var node=node(accounts,500,500);
            var job=leased();
            var session=node.open(job);
            var call=session.reserveCall(0,"a".repeat(64),40,20);
            assertEquals(40,sum("SELECT reserved_tokens FROM summit_lyric_call WHERE attempt_key=?",call.key()));
            session.saveReceipt(0,call,"{\"usage\":{\"input_tokens\":"+input+",\"total_tokens\":30}}","receipt");
            node.guarded(job,()->node.closeHold(job));
            assertEquals(30,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
            for(String kind:new String[]{"MINUTE","DRAFT","SEC","DSEC"})
                assertEquals(Math.max(20,input),sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind=?",scope,kind));
        }
    }

    @Test void provenUnsentDraftReleasesBothRateWindowsWithoutReleasingOtherDailyHolds() {
        String accounts=id(),scope=accounts+"openai";
        var node=node(accounts,500,500);
        var job=leased();
        var session=node.open(job);
        var call=session.reserveCall(0,"a".repeat(64),40,20);
        session.rejected(call,"",0,null);
        assertEquals(60,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
        for(String kind:new String[]{"MINUTE","DRAFT","SEC","DSEC"})
            assertEquals(0,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind=?",scope,kind));
        node.guarded(job,()->node.closeHold(job));
        assertEquals(0,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
    }

    @Test void savedDraftReplaysAfterLeaseTransferAndOldWorkerCannotWrite() {
        String accounts=id(), draftHash="a".repeat(64), reviewHash="b".repeat(64);
        var a=node(accounts,500,500);
        var b=node(accounts,500,500);
        var first=leased();
        var stage=a.open(first);
        var draft=stage.reserveCall(0,draftHash,40);
        // The repository is deliberately exercised with opaque bytes, independent of provider response syntax.
        String bytes=db.queryForObject("SELECT request_key FROM lyrics_composition_request WHERE work_id=?",String.class,first.scope());
        stage.saveReceipt(0,draft,bytes,first.requestKey());
        assertTrue(a.drafted(first));
        var second=replaceLease(first);
        assertEquals(LyricsDispatchSignal.Reason.STALE,assertThrows(LyricsDispatchSignal.class,
            ()->stage.saveReceipt(0,draft,bytes,"late")).reason());
        var resumed=b.open(second);
        assertEquals(bytes,resumed.reserveCall(0,draftHash,40).cache().body());
        assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
            ()->resumed.reserveCall(0,reviewHash,40)).reason());
        var review=resumed.reserveCall(1,reviewHash,30);
        assertTrue(b.unresolved(second));
        assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
            ()->resumed.reserveCall(1,reviewHash,30)).reason());
        db.update("UPDATE lyrics_composition_request SET status='UNKNOWN' WHERE work_id=?",second.scope());
        b.guarded(second,()->b.closeHold(second));
        b.guarded(second,()->b.closeHold(second));
        assertEquals(2,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=?",second.id()));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND response_body IS NOT NULL",second.id()));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE attempt_key=? AND state='UNKNOWN'",review.key()));
        assertEquals(70,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",accounts+"openai"));
    }

    @Test void receivedDraftSurvivesLockTimeoutWithoutAnotherProviderCall() throws Exception {
        knownReplySurvivesLockTimeout(200);
    }

    @Test void rateLimitReceiptSurvivesLockTimeoutWithoutSpendingAnotherAttempt() throws Exception {
        knownReplySurvivesLockTimeout(429);
    }

    private void knownReplySurvivesLockTimeout(int status) throws Exception {
        var job=leased();
        String account=id(), scope=account+"openai";
        String request="{\"model\":\"model\",\"max_tokens\":8}";
        boolean success=status==200;
        var reply=success ? new LyricsWireJournal.Reply(200,"{\"usage\":{\"total_tokens\":3}}","receipt-1",null)
                          : new LyricsWireJournal.Reply(429,"","limited-1",Duration.ofSeconds(60));
        if (!success) db.update("""
            INSERT INTO summit_text_gate(account_scope,next_send_at) VALUES(?,TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)))
            """,scope);
        var sends=new java.util.concurrent.atomic.AtomicInteger();
        var rollbacks=new java.util.concurrent.atomic.AtomicInteger();
        try (var blocked=new SingleConnectionDataSource(pool.getJdbcUrl(),"root","",true);
             var blocker=new SingleConnectionDataSource(pool.getJdbcUrl(),"root","",true)) {
            var workerDb=new JdbcTemplate(blocked);
            workerDb.execute("SET SESSION innodb_lock_wait_timeout=1");
            var lockDb=new JdbcTemplate(blocker);
            var transactions=new DataSourceTransactionManager(blocked);
            var service=node(account,500,500,workerDb,transactions);
            var stage=service.open(job);
            transactions.addListener(new TransactionExecutionListener() {
                @Override public void afterRollback(TransactionExecution tx,Throwable failure) {
                    rollbacks.incrementAndGet();
                    lockDb.execute("ROLLBACK");
                }
            });
            var result=assertThrows(LyricsDispatchSignal.class,()->stage.exchange(GPT,request,()->{
                sends.incrementAndGet();
                lockDb.execute("START TRANSACTION");
                String lock=success ? "SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY' FOR UPDATE"
                                    : "SELECT next_send_at FROM summit_text_gate WHERE account_scope=? FOR UPDATE";
                assertEquals(1,lockDb.queryForList(lock,scope).size());
                return reply;
            }));
            assertEquals(success ? LyricsDispatchSignal.Reason.REVIEW : LyricsDispatchSignal.Reason.RETRY,result.reason());
            assertEquals(1,rollbacks.get());
            assertEquals(1,sends.get());
            assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=?",job.id()));
            assertEquals(1,sum("SELECT SUM(requests) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='MINUTE'",scope));
            if (!success) {
                assertEquals(1,sum("""
                    SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND state='REJECTED' AND http_status=429 AND receipt_id='limited-1'
                    """,job.id()));
                assertEquals(1,sum("""
                    SELECT COUNT(*) FROM summit_text_gate WHERE account_scope=? AND next_send_at>TIMESTAMPADD(SECOND,55,CURRENT_TIMESTAMP(6))
                    """,scope));
                return;
            }
            var next=node(account,500,500).open(replaceLease(job));
            assertEquals(reply,next.exchange(GPT,request,()->fail("a stored draft must replay locally")));
            assertEquals(3,sum("SELECT actual_tokens FROM summit_lyric_call WHERE job_id=? AND state='SAVED'",job.id()));
            long held=sum("SELECT held_tokens FROM summit_lyric_run WHERE job_id=?",job.id());
            assertEquals(held+3,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
        }
    }

    @Test void missingProviderReplyStillPreventsASecondTransmission() throws Exception {
        var job=leased();
        var service=node(id(),500,500);
        String request="{\"model\":\"model\",\"max_tokens\":8}";
        var first=service.open(job);
        assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
            ()->first.exchange(GPT,request,()->{ throw new java.io.IOException("reply unavailable"); })).reason());
        var next=service.open(replaceLease(job));
        assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
            ()->next.exchange(GPT,request,()->fail("the first attempt may already have reached the provider"))).reason());
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND state='SENDING'",job.id()));
    }

    @Test void timedOutGptCallRemainsUnknownAfterSeedTakesOver() throws Exception {
        String account=id();
        var service=seedNode(account,500,500);
        var job=leased();
        var primary=service.open(job);
        assertEquals("openai",provider(job));
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,
            ()->primary.exchange(GPT,DRAFT,()->{throw new HttpTimeoutException("offline primary timeout");})).reason());
        assertEquals("byteplus",provider(job));
        assertFalse(service.unresolved(job),"Only unresolved calls for the selected provider affect recovery");
        assertFalse(service.drafted(job));
        String attempt=db.queryForObject("SELECT attempt_key FROM summit_lyric_call WHERE job_id=? AND provider='openai'",
            String.class,job.id());
        var late=new SummitLyrics.Dispatch(attempt,null,null,null,null,0,account+"openai");
        assertEquals(LyricsDispatchSignal.Reason.STALE,assertThrows(LyricsDispatchSignal.class,
            ()->primary.saveReceipt(0,late,SAVED.body(),"late-primary-reply")).reason());
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE attempt_key=? AND state='UNKNOWN'",attempt));
        long primaryEstimate=sum("SELECT reserved_tokens FROM summit_lyric_call WHERE attempt_key=?",attempt);
        assertEquals(primaryEstimate,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",
            account+"openai"));

        var next=replaceLease(job);
        var seed=service.open(next);
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->seed.exchange(SEED,DRAFT,()->SAVED)).reason());
        var complete=service.open(replaceLease(next));
        assertEquals(SAVED,complete.exchange(SEED,DRAFT,()->fail("Seed should replay its own draft")));
        assertEquals(SAVED,complete.exchange(SEED,REVIEW,()->SAVED));
        db.update("UPDATE lyrics_composition_request SET status='SUCCEEDED' WHERE work_id=?",job.scope());
        var settled=queue.find(Lane.LYRICS,job.owner(),job.scope(),job.requestKey()).orElseThrow();
        service.guarded(settled,()->service.closeHold(settled));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND provider='openai' AND state='UNKNOWN'",job.id()));
        assertEquals(2,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND provider='byteplus' AND state='SAVED'",job.id()));
        assertEquals(6,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",account+"byteplus"));
        assertEquals(0,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND response_body IS NOT NULL",job.id()));
    }

    @Test void aReview429KeepsItsOwnReceiptAndDoesNotResumeGptWhenSeedQuotaIsTemporarilyFull() throws Exception {
        String account=id();
        var service=seedNode(account,500,50);
        var job=leased();
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->service.open(job).exchange(GPT,DRAFT,()->SAVED)).reason());
        var resumed=service.open(job);
        assertEquals(SAVED,resumed.exchange(GPT,DRAFT,()->fail("Retain the staged GPT draft")));
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,
            ()->resumed.exchange(GPT,REVIEW,()->new LyricsWireJournal.Reply(429,"","openai-limited",Duration.ofSeconds(1)))).reason());
        assertEquals("byteplus",provider(job));
        assertFalse(service.drafted(job));
        assertEquals(1,sum("""
            SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND provider='openai' AND step_no=1
              AND state='REJECTED' AND receipt_id='openai-limited' AND http_status=429
            """,job.id()));
        db.update("UPDATE summit_text_gate SET next_send_at=CURRENT_TIMESTAMP WHERE account_scope=?",account+"openai");
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,()->service.open(job)).reason());
        assertEquals("byteplus",provider(job));
        var recovered=seedNode(account,500,500).open(replaceLease(job));
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->recovered.exchange(SEED,DRAFT,()->SAVED)).reason());
        assertEquals(2,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND step_no=0 AND state='SAVED'",job.id()));
    }

    @Test void seedSelectionPreservesSharedDailyAndReviewCallLimits() throws Exception {
        var onlySeed=seedNode(id(),60,500);
        var first=leased();
        onlySeed.open(first);
        assertEquals("byteplus",provider(first));

        var capped=seedNode(id(),110,500);
        var job=leased();
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->capped.open(job).exchange(GPT,DRAFT,()->SAVED)).reason());
        var session=capped.open(job);
        session.exchange(GPT,DRAFT,()->fail("Replay the already saved GPT draft"));
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,
            ()->session.exchange(GPT,REVIEW.replace("10","160"),()->fail("Blocked by the local GPT quota"))).reason());
        assertEquals("byteplus",provider(job));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=?",job.id()));
    }

    @Test void stagedBudgetsCountFromTheFirstSendAndNearExpiryNeverStartsSeed() throws Exception {
        var service=seedNode(id(),500,500);
        var original=leased();
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->service.open(original).exchange(GPT,DRAFT,()->SAVED)).reason());
        db.update("UPDATE summit_lyric_call SET sent_at=TIMESTAMPADD(SECOND,-35,CURRENT_TIMESTAMP(6)) WHERE job_id=?",original.id());
        var job=replaceLease(original);
        var session=service.open(job);
        session.exchange(GPT,DRAFT,()->fail("The local budget must still allow replay of known content"));
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,
            ()->session.exchange(GPT,REVIEW,()->fail("GPT does not get a fresh 30 seconds during review"))).reason());
        assertEquals("byteplus",provider(job));

        var expiring=leased();
        db.update("UPDATE ai_capacity_job SET queue_until=TIMESTAMPADD(SECOND,20,CURRENT_TIMESTAMP(6)) WHERE id=?",expiring.id());
        var nearExpiry=replaceLease(expiring);
        var timed=service.open(nearExpiry);
        assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
            ()->timed.exchange(GPT,DRAFT,()->{throw new HttpTimeoutException("total budget too short");})).reason());
        assertEquals("openai",provider(nearExpiry));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND state='UNKNOWN'",nearExpiry.id()));
    }

    @Test void fixedModelUpgradePreservesPinnedDraftsFromThePreviousModel() throws Exception {
        String account=id();
        var previous=node(account,500,500);
        var inFlight=leased();
        assertEquals(LyricsDispatchSignal.Reason.REVIEW,assertThrows(LyricsDispatchSignal.class,
            ()->previous.open(inFlight).exchange(GPT,DRAFT,()->SAVED)).reason());
        db.update("UPDATE summit_lyric_call SET sent_at=TIMESTAMPADD(SECOND,-150,CURRENT_TIMESTAMP(6)) WHERE job_id=?",
            inFlight.id());
        var newNode=node(account,500,500,db,manager,true,"new-model");
        var resumed=newNode.open(replaceLease(inFlight));
        assertNull(resumed.enterRequestBudget());
        assertEquals(SAVED,resumed.exchange(GPT,DRAFT,()->fail("Previous model response should replay unchanged")));
        assertEquals(SAVED,resumed.exchange(GPT,REVIEW,()->SAVED));
        assertEquals(2,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND model_name='model'",inFlight.id()));
        var fresh=leased();
        newNode.open(fresh);
        assertEquals("new-model",db.queryForObject("SELECT model_name FROM summit_lyric_run WHERE job_id=?",String.class,fresh.id()));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void cancelledParentCannotChangeTheStagedProvider(boolean upstream429) {
        var service=seedNode(id(),500,500);
        var job=leased();
        var session=service.open(job);
        try(var cancellation=new AgentRequestScope(Duration.ofSeconds(90),2048).enter()) {
            LyricsWireJournal.Transmission network=()->{
                cancellation.cancel();
                if (upstream429) return new LyricsWireJournal.Reply(429,"","known-rejection",null);
                throw new HttpTimeoutException("cancelled parent");
            };
            if (upstream429) {
                assertEquals("AGENT_DEADLINE_EXCEEDED",assertThrows(DomainException.class,
                    ()->session.exchange(GPT,DRAFT,network)).code());
            } else {
                assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,assertThrows(LyricsDispatchSignal.class,
                    ()->session.exchange(GPT,DRAFT,network)).reason());
            }
        }
        assertEquals("openai",provider(job));
        assertEquals(upstream429?"REJECTED":"UNKNOWN",
            db.queryForObject("SELECT state FROM summit_lyric_call WHERE job_id=?",String.class,job.id()));
    }

    @Test void confirmedUnsentCanChangeAccountsWhileSavedReviewStaysPinned() {
        String accounts=id(),hash="c".repeat(64);
        var node=node(accounts,500,500);
        var job=leased();
        var first=node.open(job);
        var rejected=first.reserveCall(0,hash,40);
        first.rejected(rejected,"",0,Duration.ofSeconds(90));
        var second=node.open(job);
        assertEquals("gemini",provider(job));
        assertEquals(0,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",accounts+"openai"));
        var sent=second.reserveCall(0,hash,45);
        second.saveReceipt(0,sent,job.id(),job.requestKey());
        var review=second.reserveCall(1,hash,35);
        second.rejected(review,"",429,Duration.ofSeconds(45));
        var again=node.open(job);
        assertEquals("gemini",provider(job));
        assertEquals(job.id(),again.reserveCall(0,hash,45).cache().body());
        assertEquals(LyricsDispatchSignal.Reason.RETRY,assertThrows(LyricsDispatchSignal.class,
            ()->again.reserveCall(1,hash,35)).reason());
        db.update("UPDATE summit_text_gate SET next_send_at=CURRENT_TIMESTAMP WHERE account_scope=?",accounts+"gemini");
        var last=again.reserveCall(1,hash,35);
        again.saveReceipt(1,last,job.id(),job.requestKey());
        db.update("UPDATE lyrics_composition_request SET status='SUCCEEDED' WHERE work_id=?",job.scope());
        node.guarded(job,()->node.closeHold(job));
        assertEquals(0,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND response_body IS NOT NULL",job.id()));
        assertEquals(4,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=?",job.id()));
        var meters=new SimpleMeterRegistry();
        try {
            new SummitModelMetrics(db,meters,true,true).sample();
            assertTrue(meters.get("qingfeng.summit.lyrics.finished.last.minute").tags("provider","gemini","outcome","SUCCEEDED").gauge().value()>=1);
        } finally { meters.close(); }
    }
    @Test void savedReceiptReplaysAcrossMidnightWhileANewCallNeedsTodaysBudget() {
        String account=id(), scope=account+"openai", hash="d".repeat(64);
        var node=node(account,100,300);
        var job=leased();
        var first=node.open(job);
        var draft=first.reserveCall(0,hash,40);
        first.saveReceipt(0,draft,job.id(),job.requestKey());
        db.update("UPDATE summit_lyric_run SET day_start=TIMESTAMPADD(DAY,-1,day_start) WHERE job_id=?",job.id());
        db.update("UPDATE ai_capacity_model_usage SET period_start=TIMESTAMPADD(DAY,-1,period_start) WHERE account_scope=? AND period_kind='DAY'",scope);
        db.update("""
            INSERT INTO ai_capacity_model_usage(account_scope,period_kind,period_start,requests,tokens)
            SELECT account_scope,'DAY',TIMESTAMPADD(DAY,1,day_start),2,100 FROM summit_lyric_run WHERE job_id=?
            """,job.id());
        var resumed=node.open(job);
        assertEquals(job.id(),resumed.reserveCall(0,hash,40).cache().body());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->resumed.reserveCall(1,hash,30));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=?",job.id()));
        db.update("UPDATE ai_capacity_model_usage SET requests=0,tokens=0 WHERE account_scope=? AND period_kind='DAY' AND period_start=UTC_DATE()",scope);
        assertNotNull(resumed.reserveCall(1,hash,30).key());
        assertEquals(40,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY' AND period_start<UTC_DATE()",scope));
        assertEquals(60,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY' AND period_start=UTC_DATE()",scope));
    }

    @Test void draftsCannotConsumeTheReservedReviewWindowAcrossInstances() {
        String account=id(), prefix="qingfeng.ai.capacity.text.openai.";
        var env=new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("minute limits",java.util.Map.of(
            prefix+"account",account,prefix+"tpm",100,prefix+"rpm",10,prefix+"review-minute-percent",40)));
        var tx=new TransactionTemplate(manager);
        var left=new AiTextQuota(db,tx,env);
        var right=new AiTextQuota(db,tx,env);
        var limits=left.limits("openai",GPT);
        var minute=java.sql.Timestamp.from(left.databaseTime().truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
        tx.executeWithoutResult(status->left.takeLyricMinute(limits,minute,60,0));
        assertFalse(right.draftAvailable(limits,minute,1));
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,
            ()->tx.executeWithoutResult(status->right.takeLyricMinute(limits,minute,1,0)));
        tx.executeWithoutResult(status->right.takeLyricMinute(limits,minute,40,1));
        assertEquals(100,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='MINUTE'",account));
        assertEquals(60,sum("SELECT tokens FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DRAFT'",account));
    }

    @Test void rollingReservationsAndLateReceiptsUseTheOriginalSecondAcrossTwoNodes() throws Exception {
        String scope=id();
        var limits=new AiTextQuota.Limits(scope,4,100,10000,1000,java.time.ZoneOffset.UTC,40,false);
        try (var firstConnection=pool.getConnection(); var secondConnection=pool.getConnection()) {
            var a=new SingleConnectionDataSource(firstConnection,true);
            var b=new SingleConnectionDataSource(secondConnection,true);
            var firstDb=new JdbcTemplate(a);
            var secondDb=new JdbcTemplate(b);
            var first=new AiTextQuota(firstDb,new TransactionTemplate(new DataSourceTransactionManager(a)),new StandardEnvironment());
            var second=new AiTextQuota(secondDb,new TransactionTemplate(new DataSourceTransactionManager(b)),new StandardEnvironment());
            try {
                // Independent database sessions, 100 milliseconds apart across a UTC minute boundary.
                long boundary=Instant.parse("2026-01-02T12:00:00Z").getEpochSecond();
                firstDb.execute("SET timestamp = "+(boundary-1)+".950");
                secondDb.execute("SET timestamp = "+boundary+".050");
                var settle=first.reserve(limits,60,true);
                assertThrows(DomainException.class,()->second.reserve(limits,1,true));
                second.reserve(limits,40,false);
                assertThrows(DomainException.class,()->second.reserve(limits,1,false));
                settle.accept(50);
                second.reserve(limits,10,true);
                assertThrows(DomainException.class,()->second.reserve(limits,1,true));
                assertEquals(100,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='SEC'",scope));
                assertEquals(3,sum("SELECT SUM(requests) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
                secondDb.execute("SET timestamp = "+(boundary+59)+".050");
                assertThrows(DomainException.class,()->second.reserve(limits,1,false));
                secondDb.execute("SET timestamp = "+(boundary+60)+".050");
                second.reserve(limits,50,false);
                assertEquals(100,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='SEC'",scope));
                assertEquals(150,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
            } finally {
                firstDb.execute("SET timestamp=0");
                secondDb.execute("SET timestamp=0");
            }
        }
    }

    @ParameterizedTest @ValueSource(strings={"openai","byteplus"})
    void aSmallBilledOutputPreservesTheReservedProviderTpm(String provider) {
        String scope=id(),prefix="qingfeng.ai.capacity.text."+provider+".";
        var env=new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("provider limits",java.util.Map.of(
            prefix+"account",scope,prefix+"rpm",100,prefix+"tpm",100)));
        var gate=new AiTextQuota(db,new TransactionTemplate(manager),env);
        URI endpoint=provider.equals("byteplus") ? SEED : GPT;
        gate.reserve(provider,endpoint,90).accept(5);
        assertThrows(DomainException.class,()->gate.reserve(provider,endpoint,11));
        gate.reserve(provider,endpoint,10).accept(12);
        assertEquals(102,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='SEC'",scope));
        assertEquals(17,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
    }

    @Test void simultaneousReservationsFromTwoInstancesCannotSpendTheSameRollingSlots() throws Exception {
        String scope=id();
        var limits=new AiTextQuota.Limits(scope,4,1000,10000,1000,java.time.ZoneOffset.UTC,40,false);
        var tx=new TransactionTemplate(manager);
        var first=new AiTextQuota(db,tx,new StandardEnvironment());
        var second=new AiTextQuota(db,tx,new StandardEnvironment());
        var start=new java.util.concurrent.CountDownLatch(1);
        var workers=Executors.newFixedThreadPool(12);
        var pending=new ArrayList<java.util.concurrent.Future<Boolean>>();
        try {
            for (int i=0;i<24;i++) {
                var node=(i%2==0)?first:second;
                pending.add(workers.submit(()->{
                    start.await();
                    try { node.reserve(limits,20,false); return true; }
                    catch (DomainException limited) {
                        assertEquals("AI_PROVIDER_RATE_LIMITED",limited.code());
                        return false;
                    }
                }));
            }
            start.countDown();
            int accepted=0;
            for (var attempt : pending) if (attempt.get(10,java.util.concurrent.TimeUnit.SECONDS)) accepted++;
            assertEquals(4,accepted);
            assertEquals(4,sum("SELECT SUM(requests) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='SEC'",scope));
            assertEquals(4,sum("SELECT SUM(requests) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",scope));
        } finally { workers.shutdownNow(); }
    }

    @Test void retryAfterDeadlineAndCanonicalRequestSurviveProcessOrdering() {
        var utc=Instant.parse("2026-11-29T12:00:00Z");
        assertEquals(Duration.ofSeconds(12),RetryAfter.parse("12",utc));
        assertEquals(Duration.ofSeconds(31),RetryAfter.parse("Sun, 29 Nov 2026 12:00:31 GMT",utc));
        assertNull(RetryAfter.parse("invalid",utc));
        var mapper=new ObjectMapper();
        var x=mapper.createObjectNode().put("content","{\"b\":2,\"a\":1}").put("model","m");
        var y=mapper.createObjectNode().put("model","m").put("content","{\"a\":1,\"b\":2}");
        assertEquals(SummitLyrics.hashRequest(x),SummitLyrics.hashRequest(y));
    }
    private String coverTask() {
        String work=work(),task=id();
        db.update("""
            INSERT INTO lyric_revision(id,work_id,work_version,title,lyrics,source,confirmed,created_at)
            VALUES(?,?,1,'title','text','MANUAL',TRUE,CURRENT_TIMESTAMP)
            """,work,work);
        db.update("""
            INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,
                created_at,updated_at,next_attempt_at) VALUES(?,?,?,1,?,'title','text','pop','kie-suno','QUEUED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,task,work,work,id());
        return task;
    }
    @Test void coverRetrySharesCooldownChargesEachPhysicalAttemptAndKeepsUnknown() {
        var a=new JdbcAutomaticCoverJobs(db,new TransactionTemplate(manager)).withProviderRecovery(2,1);
        var b=new JdbcAutomaticCoverJobs(db,new TransactionTemplate(manager)).withProviderRecovery(2,1);
        a.enqueue(coverTask());
        var first=a.claim(30,20,true,Instant.now()).orElseThrow();
        var temporary=new CoverImageProvider.Rejected(429,"ModelAccountIpmRateLimitExceeded",Duration.ofSeconds(60));
        assertTrue(a.retryRejected(first,temporary));
        a.enqueue(coverTask());
        assertTrue(b.claim(30,20,true,Instant.now()).isEmpty());
        assertTrue(b.retryRejected(first,temporary));
        assertEquals(1,sum("SELECT COUNT(*) FROM summit_cover_attempt WHERE job_id=?",first.id()));
        db.update("UPDATE summit_cover_gate SET next_submit_at=CURRENT_TIMESTAMP WHERE id=1");
        db.update("UPDATE task_event_outbox SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",first.id());
        var second=b.claim(30,20,true,Instant.now()).orElseThrow();
        assertEquals(first.task(),second.task());
        assertEquals(1,sum("SELECT COUNT(*) FROM task_event_outbox WHERE topic='music.cover.repair' AND event_key=?",second.token()));
        assertTrue(b.retryRejected(second,temporary));
        assertEquals("COVER_FAILED",db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?",String.class,first.id()));
        db.update("UPDATE summit_cover_gate SET next_submit_at=CURRENT_TIMESTAMP WHERE id=1");
        db.update("UPDATE task_event_outbox SET next_attempt_at=CURRENT_TIMESTAMP WHERE topic='music.cover' AND state='COVER_QUEUED'");
        var uncertain=a.claim(30,20,true,Instant.now()).orElseThrow();
        a.unknown(uncertain);
        assertEquals("COVER_UNKNOWN",db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?",String.class,uncertain.id()));
        assertTrue(b.claim(30,20,true,Instant.now()).isEmpty());

        a.enqueue(coverTask());
        var interrupted=a.claim(30,20,true,Instant.now()).orElseThrow();
        db.update("UPDATE task_event_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",interrupted.id());
        assertTrue(a.retryRejected(interrupted,temporary));
        assertTrue(b.claim(30,20,true,Instant.now()).isEmpty());
        assertEquals("UNKNOWN",db.queryForObject("SELECT state FROM summit_cover_attempt WHERE attempt_key=?",String.class,interrupted.token()));
        assertEquals("COVER_UNKNOWN",db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?",String.class,interrupted.id()));
    }
    @Test void archivesSkipBusyRowsAndDoNotWaitForTheSubmissionBudget() throws Exception {
        var jobs=new JdbcAutomaticCoverJobs(db,new TransactionTemplate(manager)).withProviderRecovery(2,1);
        String first=coverTask(), second=coverTask();
        for (String task:java.util.List.of(first,second)) {
            jobs.enqueue(task);
            db.update("UPDATE task_event_outbox SET state=?,next_attempt_at=TIMESTAMPADD(MINUTE,-1,CURRENT_TIMESTAMP) WHERE event_key=?",
                    JdbcAutomaticCoverJobs.ART_SAVING,task);
        }
        String firstId=db.queryForObject("SELECT id FROM task_event_outbox WHERE event_key=?",String.class,first);
        db.update("UPDATE task_event_outbox SET next_attempt_at=TIMESTAMPADD(MINUTE,-2,CURRENT_TIMESTAMP) WHERE id=?",firstId);
        var executor=Executors.newSingleThreadExecutor();
        try (var locked=pool.getConnection()) {
            locked.setAutoCommit(false);
            try (var budget=locked.prepareStatement("SELECT kind FROM model_usage_lock WHERE kind='COVER' FOR UPDATE");
                 var row=locked.prepareStatement("SELECT id FROM task_event_outbox WHERE id=? FOR UPDATE")) {
                assertTrue(budget.executeQuery().next());
                row.setString(1,firstId);
                assertTrue(row.executeQuery().next());
                var secondJob=executor.submit(() -> jobs.claimArchive()).get(3,java.util.concurrent.TimeUnit.SECONDS).orElseThrow();
                assertEquals(second,secondJob.task());
                assertTrue(executor.submit(() -> jobs.claimArchive()).get(3,java.util.concurrent.TimeUnit.SECONDS).isEmpty());
                jobs.archiveFailed(secondJob,true);
            } finally { locked.rollback(); }
            var old=jobs.claimArchive().orElseThrow();
            assertEquals(first,old.task());
            db.update("UPDATE task_event_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",firstId);
            var current=jobs.claimArchive().orElseThrow();
            assertNotEquals(old.token(),current.token());
            jobs.archiveFailed(old,true);
            assertEquals(current.token(),db.queryForObject("SELECT lease_token FROM task_event_outbox WHERE id=?",String.class,firstId));
            jobs.archiveFailed(current,true);
            assertEquals(0,sum("SELECT COUNT(*) FROM task_event_outbox WHERE event_key IN (?,?) AND published_at IS NOT NULL",first,second));
            assertEquals(0,sum("SELECT COUNT(*) FROM summit_cover_attempt a JOIN task_event_outbox e ON a.job_id=e.id WHERE e.event_key IN (?,?)",first,second));
        } finally { executor.shutdownNow(); }
    }

    @Test void photoAndRevisionStageKeepsOwnerIdempotencyAndResolvesInterruptedWorkBeforeRetry() {
        var limits=new JdbcAiWorkQueue.Limits(4,20,Duration.ofMinutes(2));
        var variant=JdbcAiWorkQueue.Stage.VARIANT;
        String owner=work(),key=id();
        var job=queue.submit(Lane.LYRICS,owner,owner,key,"payload","fingerprint",limits,variant,accepted -> {});
        var replay=queue.submit(Lane.LYRICS,owner,owner,key,"payload","fingerprint",limits,accepted -> fail("duplicated reservation"));
        assertEquals(job.id(),replay.id());
        assertEquals(variant,replay.stage());
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                () -> queue.submit(Lane.LYRICS,owner,owner,id(),"different",limits,accepted -> {}));
        assertTrue(queue.claim(Lane.LYRICS,JdbcAiWorkQueue.Stage.START,limits).isEmpty());
        var claimed=queue.claim(Lane.LYRICS,variant,limits).orElseThrow();
        db.update("UPDATE ai_capacity_job SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",claimed.id());
        assertTrue(queue.recoverOne(Lane.LYRICS,expired -> fail("lease is not a queue timeout"),interrupted -> {
            assertEquals(claimed.id(),interrupted.id());
            return JdbcAiWorkQueue.Recovery.unknown();
        }));
        var settled=queue.find(Lane.LYRICS,owner,owner,key).orElseThrow();
        assertFalse(queue.mutateIfLeased(claimed, () -> fail("stale lyric worker wrote after recovery")));
        assertEquals(JdbcAiWorkQueue.State.UNKNOWN,settled.state());
        assertEquals(JdbcAiWorkQueue.Stage.START,settled.stage());
        assertTrue(queue.claim(Lane.LYRICS,variant,limits).isEmpty());
    }

    @Test void archivedBytesSurviveWorkerLossAndAreChargedOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path disk) throws Exception {
        var jobs=new JdbcAutomaticCoverJobs(db,new TransactionTemplate(manager));
        var assets=new com.qingfeng.music.infrastructure.persistence.cover.JdbcCoverRepository(db,new TransactionTemplate(manager));
        var images=new com.qingfeng.music.infrastructure.storage.CoverImageStore(disk,null,"","local/",false);
        String task=coverTask();
        jobs.enqueue(task);
        db.update("UPDATE task_event_outbox SET state=? WHERE event_key=?",JdbcAutomaticCoverJobs.ART_SAVING,task);
        var first=jobs.claimArchive(false).orElseThrow();
        var original=disk.resolve("original.jpg");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(48,48,java.awt.image.BufferedImage.TYPE_INT_RGB),"jpeg",original.toFile());
        var staged=images.stageGenerated(first.work(),first.id(),()->java.nio.file.Files.newInputStream(original));
        assertEquals(0,sum("SELECT media_bytes FROM creator WHERE id=?",first.owner()));
        db.update("UPDATE task_event_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",first.id());
        var next=jobs.claimArchive(false).orElseThrow();
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->assets.registerGenerated(first.owner(),first.work(),first.id(),first.id(),first.token(),staged,10000000));
        var transferred=images.stageGenerated(next.work(),next.id(),()->java.nio.file.Files.newInputStream(disk.resolve("source-no-longer-available")));
        assertEquals(staged,transferred);
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->assets.registerGenerated(next.owner(),next.work(),next.id(),next.id(),next.token(),transferred,1));
        assertEquals(0,sum("SELECT COUNT(*) FROM cover_asset WHERE edit_task_id=?",next.id()));
        assertEquals(0,sum("SELECT media_bytes FROM creator WHERE id=?",next.owner()));
        var stored=assets.registerGenerated(next.owner(),next.work(),next.id(),next.id(),next.token(),transferred,10000000);
        var replay=assets.registerGenerated(next.owner(),next.work(),next.id(),next.id(),next.token(),transferred,10000000);
        assertEquals(stored.asset(),replay.asset());
        jobs.finish(next,stored.asset().id());
        assertEquals(staged.size(),sum("SELECT media_bytes FROM creator WHERE id=?",next.owner()));
        assertEquals(1,sum("SELECT COUNT(*) FROM work_cover WHERE work_id=? AND version=1 AND cover_id=?",next.work(),stored.asset().id()));
    }

    @Test void variantsSharingTheLyricAccountLeaveReviewCapacityAndReconcileActualTokens() throws Exception {
        long remaining=60000-db.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000",Long.class)%60000;
        if (remaining<1500) Thread.sleep(remaining+10);
        String account="mix"+id().substring(0,8);
        var service=node(account,60000,60000);
        var gate=service.variantQuota();
        var settle=gate.reserve("openai",GPT,7000);
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->gate.reserve("openai",GPT,6000));
        settle.accept(5000);
        gate.reserve("openai",GPT,6000);
        assertEquals(11000,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DRAFT'",account+"openai"));
        assertEquals(11000,sum("SELECT SUM(tokens) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DAY'",account+"openai"));
    }

}
