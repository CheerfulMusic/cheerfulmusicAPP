package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.creation.QuickCreationRepository.Entry;
import com.qingfeng.music.creation.QuickCreationService;
import com.qingfeng.music.credits.*;
import com.qingfeng.music.events.WorkflowEvents;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcQuickCreationRepository;
import com.qingfeng.music.infrastructure.persistence.usage.JdbcUsageBudget;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.LyricsCompositionService;
import com.qingfeng.music.server.web.app.CreationQuotes;
import com.qingfeng.music.server.config.LocalQuickCreation;
import com.qingfeng.music.usage.UsageBudget.Kind;
import com.qingfeng.music.work.api.WorkApi;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Synthetic in-process H2 only: no Spring application, listeners, suppliers or production config. */
class BoundedCreationAdmissionTest {
    JdbcTemplate db;
    DataSourceTransactionManager manager;
    TransactionTemplate transactions;
    JdbcCreditsLedger ledger;
    JdbcQuickCreationRepository quick;
    WorkflowEvents events;
    CreditsPricing pricing;
    WorkApi works;

    @BeforeEach void setup() {
        // Reproduce MySQL's default RR; the bounded entry points must explicitly choose RC.
        var source=new DriverManagerDataSource("jdbc:h2:mem:bounded_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","") {
            @Override public Connection getConnection() throws SQLException {
                var connection=super.getConnection();
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                return connection;
            }
        };
        db=new JdbcTemplate(source);
        manager=new DataSourceTransactionManager(source);
        transactions=new TransactionTemplate(manager);
        for (String ddl:List.of(
                "CREATE TABLE creator(id VARCHAR(64) PRIMARY KEY,payment_risk_frozen INT DEFAULT 0)",
                "CREATE TABLE creator_session(token_hash VARCHAR(64) PRIMARY KEY,creator_id VARCHAR(64),expires_at TIMESTAMP)",
                "CREATE TABLE music_work(id VARCHAR(64) PRIMARY KEY,owner_id VARCHAR(64),version BIGINT,deleted_at TIMESTAMP)",
                "CREATE TABLE model_usage_lock(kind VARCHAR(32) PRIMARY KEY)",
                "CREATE TABLE model_usage_reservation(kind VARCHAR(32),work_id VARCHAR(64),request_key VARCHAR(100),owner_id VARCHAR(64),usage_day DATE,created_at TIMESTAMP,PRIMARY KEY(kind,work_id,request_key))",
                "CREATE TABLE generation_task(id VARCHAR(64) PRIMARY KEY,work_id VARCHAR(64),request_key VARCHAR(100),status VARCHAR(32),provider_task_id VARCHAR(128),last_error_code VARCHAR(128),updated_at TIMESTAMP,UNIQUE(work_id,request_key))",
                "CREATE TABLE quick_creation(id VARCHAR(64) PRIMARY KEY,work_id VARCHAR(64),work_version BIGINT,request_key VARCHAR(100),language VARCHAR(64),status VARCHAR(32),lyrics_key VARCHAR(100),music_key VARCHAR(100),revision_id VARCHAR(64),task_id VARCHAR(64),error_code VARCHAR(128),lease_token VARCHAR(64),lease_until TIMESTAMP,next_attempt_at TIMESTAMP,created_at TIMESTAMP,updated_at TIMESTAMP,quote_id VARCHAR(64),UNIQUE(work_id,request_key))",
                "CREATE TABLE lyrics_composition_request(work_id VARCHAR(64),request_key VARCHAR(100),status VARCHAR(32))",
                "CREATE TABLE ai_capacity_job(scope_id VARCHAR(64),request_key VARCHAR(100),lane VARCHAR(32),state VARCHAR(32))",
                "CREATE TABLE credit_account(owner_id VARCHAR(64) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP)",
                "CREATE TABLE credit_ledger(entry_type VARCHAR(32),reference_id VARCHAR(160),owner_id VARCHAR(64),amount BIGINT,created_at TIMESTAMP,UNIQUE(entry_type,reference_id))",
                "CREATE TABLE creation_quote(id VARCHAR(64) PRIMARY KEY,creator_id VARCHAR(64),request_key VARCHAR(100),action_name VARCHAR(32),work_id VARCHAR(64),work_version BIGINT,intent_hash VARCHAR(64),retry_basis VARCHAR(256),music_price BIGINT,lyrics_price BIGINT,rewrite_price BIGINT,video_price BIGINT,avatar_price BIGINT,expires_at TIMESTAMP,confirmed_at TIMESTAMP,quick_flow VARCHAR(64),UNIQUE(creator_id,request_key))",
                "CREATE TABLE creation_quote_use(quote_id VARCHAR(64),item VARCHAR(32),business_key VARCHAR(100),amount BIGINT,PRIMARY KEY(quote_id,item))")) db.execute(ddl);
        for (Kind kind:Kind.values()) db.update("INSERT INTO model_usage_lock VALUES(?)",kind.name());
        ledger=new JdbcCreditsLedger(db,transactions);
        pricing=mock(CreditsPricing.class);
        when(pricing.enabled()).thenReturn(true);
        when(pricing.cost(CreditsPricing.Kind.MUSIC)).thenReturn(5L);
        when(pricing.cost(CreditsPricing.Kind.LYRICS)).thenReturn(1L);
        events=mock(WorkflowEvents.class);
        quick=new JdbcQuickCreationRepository(db,transactions,id->{},events).withBoundedPendingAdmission(1);
        works=mock(WorkApi.class);
        when(works.get(anyString(),anyString())).thenAnswer(call->{
            String owner=call.getArgument(0),work=call.getArgument(1);
            if (count("SELECT COUNT(*) FROM music_work WHERE id=? AND owner_id=? AND deleted_at IS NULL",work,owner)!=1)
                throw new DomainException("WORK_NOT_FOUND","synthetic owner mismatch");
            return new WorkApi.Work(work,"friend","event","synthetic story","message","folk","song",0,Instant.now(),Instant.now());
        });
        doAnswer(call->{works.get(call.getArgument(0),call.getArgument(1));return null;})
                .when(works).requireAdjustmentAccess(anyString(),anyString());
    }
    @AfterEach void close() {
        RequestContextHolder.resetRequestAttributes();
        db.execute("SHUTDOWN");
    }
    String owner() {
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO creator(id) VALUES(?)",id);
        db.update("INSERT INTO creator_session VALUES(?,?,TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP))",UUID.randomUUID().toString(),id);
        ledger.credit(id,100,"fixture-"+id);
        return id;
    }
    String work(String owner) {
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO music_work(id,owner_id,version) VALUES(?,?,0)",id,owner);
        return id;
    }
    Entry candidate(String owner,String work) {
        return new Entry(UUID.randomUUID().toString(),owner,work,0,UUID.randomUUID().toString(),"zh-CN","QUEUED",
                UUID.randomUUID().toString(),UUID.randomUUID().toString(),null,null,null,null,Instant.now());
    }
    void seedQuick(Entry entry,String status,String error,String task) {
        db.update("INSERT INTO quick_creation(id,work_id,work_version,request_key,language,status,lyrics_key,music_key,error_code,task_id,created_at,updated_at,next_attempt_at) VALUES(?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                entry.id(),entry.workId(),entry.workVersion(),entry.requestKey(),entry.language(),status,entry.lyricsKey(),entry.musicKey(),error,task);
    }
    String seedTask(String work,String key,String status,String provider,String error) {
        String task=UUID.randomUUID().toString();
        db.update("INSERT INTO generation_task VALUES(?,?,?,?,?,?,TIMESTAMPADD(DAY,-1,CURRENT_TIMESTAMP))",task,work,key,status,provider,error);
        return task;
    }
    JdbcUsageBudget budget(int perOwner,int global) {
        return new JdbcUsageBudget(db,transactions,Map.of(Kind.MUSIC,new JdbcUsageBudget.Limits(-1,-1,perOwner,global)),Clock.systemUTC(),ZoneOffset.UTC)
                .withCredits(ledger,null,pricing).withStrictMusicAdmission(true);
    }
    String submit(JdbcUsageBudget budget,String owner,String work,String key) {
        var tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx.execute(status->{
            budget.reserve(owner,work,key,Kind.MUSIC);
            var previous=db.queryForList("SELECT id FROM generation_task WHERE work_id=? AND request_key=?",String.class,work,key);
            return previous.isEmpty()?seedTask(work,key,"QUEUED",null,null):previous.get(0);
        });
    }
    int count(String sql,Object... args) {return db.queryForObject(sql,Integer.class,args);}
    int debits() {return count("SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT'");}
    int reservations() {return count("SELECT COUNT(*) FROM model_usage_reservation");}
    void rejects(String code,org.junit.jupiter.api.function.Executable action) {
        assertEquals(code,assertThrows(DomainException.class,action).code());
    }

    @ParameterizedTest @ValueSource(strings={"QUEUED","SUBMITTING","RUNNING","SAVING","SUBMISSION_UNKNOWN","CHECKING_CLOSED"})
    void oldUnknownAndEveryActiveStateStillHoldTheGlobalSlot(String state) {
        String held=work(owner());
        seedTask(held,UUID.randomUUID().toString(),state.equals("CHECKING_CLOSED")?"FAILED":state,null,state.equals("CHECKING_CLOSED")?state:null);
        String next=owner(),draft=work(next);
        rejects("GLOBAL_GENERATION_BUSY",()->submit(budget(1,1),next,draft,UUID.randomUUID().toString()));
        assertEquals(100,ledger.balance(next));assertEquals(0,debits());assertEquals(0,reservations());
        assertEquals(1,count("SELECT COUNT(*) FROM generation_task"));
    }
    @ParameterizedTest @ValueSource(strings={"FAILED","SUCCEEDED","CANCELLED"})
    void ordinaryTerminalTasksDoNotBlockNewMusic(String state) {
        seedTask(work(owner()),UUID.randomUUID().toString(),state,"already-known",null);
        String owner=owner();submit(budget(1,1),owner,work(owner),UUID.randomUUID().toString());
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @Test void checkingClosedOnlyCountsWhenProviderIdentityIsStillUnknown() {
        seedTask(work(owner()),UUID.randomUUID().toString(),"FAILED","known-provider-id","CHECKING_CLOSED");
        String owner=owner();submit(budget(1,1),owner,work(owner),UUID.randomUUID().toString());
        assertEquals(1,debits());
    }
    @Test void deletedWorkDoesNotEraseAnUnresolvedProviderSubmission() {
        String owner=owner(),old=work(owner);
        seedTask(old,UUID.randomUUID().toString(),"SUBMISSION_UNKNOWN",null,null);
        db.update("UPDATE music_work SET deleted_at=CURRENT_TIMESTAMP WHERE id=?",old);
        rejects("PERSONAL_GENERATION_BUSY",()->submit(budget(1,3),owner,work(owner),UUID.randomUUID().toString()));
        assertEquals(0,debits());
    }
    @Test void repeatOfTheSameReservationSucceedsAtFullLoadWithoutAnotherDebit() {
        String owner=owner(),work=work(owner),key=UUID.randomUUID().toString();var budget=budget(1,1);
        String original=submit(budget,owner,work,key);
        assertEquals(original,submit(budget,owner,work,key));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
        assertEquals(1,count("SELECT COUNT(*) FROM generation_task"));
    }
    @Test void twoCreatorsRacingForLastMusicSlotCreateExactlyOneTaskAndOneRealDebit() throws Exception {
        String a=owner(),b=owner(),wa=work(a),wb=work(b);var budget=budget(1,1);
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            java.util.function.BiFunction<String,String,Callable<String>> action=(owner,work)->()->{
                start.await();try {submit(budget,owner,work,UUID.randomUUID().toString());return "accepted";}
                catch(DomainException e){return e.code();}
            };
            var first=pool.submit(action.apply(a,wa));var second=pool.submit(action.apply(b,wb));start.countDown();
            var result=List.of(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            assertEquals(1,result.stream().filter("accepted"::equals).count());assertTrue(result.contains("GLOBAL_GENERATION_BUSY"));
            assertEquals(1,debits());assertEquals(1,reservations());assertEquals(1,count("SELECT COUNT(*) FROM generation_task"));
            assertEquals(195,ledger.balance(a)+ledger.balance(b));
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test void aReservationWithoutAnActualTaskRequiresReconciliationInsteadOfRecreatingIt() {
        String owner=owner(),work=work(owner),key=UUID.randomUUID().toString();var budget=budget(1,1);
        budget.reserve(owner,work,key,Kind.MUSIC);
        String occupied=seedTask(work(owner()),UUID.randomUUID().toString(),"SAVING","provider",null);
        rejects("MUSIC_RESERVATION_UNRESOLVED",()->submit(budget,owner,work,key));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
        db.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?",occupied);
        rejects("MUSIC_RESERVATION_UNRESOLVED",()->submit(budget,owner,work,key));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
        assertEquals(1,count("SELECT COUNT(*) FROM generation_task"));
    }
    @Test void anExistingReservationCannotBeClaimedByAnotherOwner() {
        String owner=owner(),work=work(owner),key=UUID.randomUUID().toString();var budget=budget(1,2);
        budget.reserve(owner,work,key,Kind.MUSIC);
        String other=owner();db.update("UPDATE music_work SET owner_id=? WHERE id=?",other,work);
        rejects("CREATOR_SESSION_CHANGED",()->submit(budget,other,work,key));
        assertEquals(95,ledger.balance(owner));assertEquals(100,ledger.balance(other));assertEquals(1,debits());
        assertEquals(0,count("SELECT COUNT(*) FROM generation_task"));
    }
    @ParameterizedTest @ValueSource(strings={"QUEUED","WRITING","SUBMISSION_UNKNOWN","LYRICS_SUBMISSION_UNKNOWN","MUSIC_QUEUED"})
    void unresolvedQuickOnOneWorkBlocksManualMusicOnAnother(String state) {
        String owner=owner();var held=candidate(owner,work(owner));
        seedQuick(held,state.equals("LYRICS_SUBMISSION_UNKNOWN")?"FAILED":state,state.equals("LYRICS_SUBMISSION_UNKNOWN")?state:null,null);
        rejects("PERSONAL_GENERATION_BUSY",()->submit(budget(1,3),owner,work(owner),UUID.randomUUID().toString()));
        assertEquals(100,ledger.balance(owner));assertEquals(0,debits());assertEquals(0,reservations());
    }
    @Test void exactOwnerWorkAndMusicKeyHandOffTheExistingQuickSlot() {
        String owner=owner();var held=candidate(owner,work(owner));seedQuick(held,"SUBMITTING_MUSIC",null,null);
        submit(budget(1,1),owner,held.workId(),held.musicKey());
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
        // The generation commit can precede the Quick task_id checkpoint: it is already stage two.
        String next=owner();assertNotNull(quick.create(candidate(next,work(next))));
    }
    @Test void sameAuthorRacingQuickAndManualMusicCannotAdmitBoth() throws Exception {
        String owner=owner(),musicWork=work(owner);var flow=candidate(owner,work(owner));var budget=budget(1,3);
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var music=pool.submit(()->{start.await();try {submit(budget,owner,musicWork,UUID.randomUUID().toString());return "accepted";}catch(DomainException e){return e.code();}});
            var pending=pool.submit(()->{start.await();try {quick.create(flow);return "accepted";}catch(DomainException e){return e.code();}});
            start.countDown();var result=List.of(music.get(10,TimeUnit.SECONDS),pending.get(10,TimeUnit.SECONDS));
            assertEquals(1,result.stream().filter("accepted"::equals).count());assertTrue(result.contains("PERSONAL_GENERATION_BUSY"));
            assertEquals(1,count("SELECT COUNT(*) FROM generation_task")+count("SELECT COUNT(*) FROM quick_creation"));
            assertEquals(count("SELECT COUNT(*) FROM generation_task"),debits());
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test void archiveReentryUsesTheSameGlobalGateAndNeverReservesOrChargesAgain() {
        String owner=owner(),work=work(owner),key=UUID.randomUUID().toString();var budget=budget(1,1);
        String original=submit(budget,owner,work,key);
        db.update("UPDATE generation_task SET status='FAILED',last_error_code='AUDIO_ARCHIVE_FAILED' WHERE id=?",original);
        String other=seedTask(work(owner()),UUID.randomUUID().toString(),"RUNNING","supplier",null);
        var calls=new AtomicInteger();
        java.util.function.BooleanSupplier repair=()->{calls.incrementAndGet();return db.update("UPDATE generation_task SET status='SAVING' WHERE id=?",original)==1;};
        rejects("GLOBAL_GENERATION_BUSY",()->budget.retryArchive(owner,work,original,repair));assertEquals(0,calls.get());
        db.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?",other);
        budget.retryArchive(owner,work,original,repair);budget.retryArchive(owner,work,original,repair);
        assertEquals(1,calls.get());assertEquals("SAVING",db.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,original));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void archiveReentryCannotBypassAnotherQuickHeldByTheSameCreator(boolean alreadyCounted) {
        String owner=owner(),work=work(owner);
        String original=seedTask(work,UUID.randomUUID().toString(),"FAILED",null,alreadyCounted?"CHECKING_CLOSED":"AUDIO_ARCHIVE_FAILED");
        seedQuick(candidate(owner,work(owner)),"WRITING",null,null);
        var callback=mock(java.util.function.BooleanSupplier.class);
        rejects("PERSONAL_GENERATION_BUSY",()->budget(1,5).retryArchive(owner,work,original,callback));
        verifyNoInteractions(callback);assertEquals(0,debits());assertEquals(0,reservations());
    }
    @Test void archiveRequiresExactTaskOwnershipAndRollsBackAFailedTransition() {
        String owner=owner(),work=work(owner),other=work(owner());
        String original=seedTask(work,UUID.randomUUID().toString(),"FAILED","supplier","AUDIO_ARCHIVE_FAILED");var budget=budget(1,2);
        var callback=mock(java.util.function.BooleanSupplier.class);
        rejects("CREATOR_SESSION_CHANGED",()->budget.retryArchive(owner,other,original,callback));
        rejects("ARCHIVE_RETRY_CONFLICT",()->budget.retryArchive(owner,work,UUID.randomUUID().toString(),callback));
        verifyNoInteractions(callback);
        assertThrows(IllegalArgumentException.class,()->budget.retryArchive(owner,work,original,()->{
            db.update("UPDATE generation_task SET status='SAVING' WHERE id=?",original);throw new IllegalArgumentException("synthetic transition failure");
        }));
        assertEquals("FAILED",db.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,original));
        assertEquals(0,debits());assertEquals(0,reservations());
    }
    @Test void archiveReentryCannotOvertakeAnotherMusicTaskOfTheSameCreator() {
        String owner=owner(),work=work(owner);
        String original=seedTask(work,UUID.randomUUID().toString(),"FAILED","supplier","AUDIO_ARCHIVE_FAILED");
        seedTask(work(owner),UUID.randomUUID().toString(),"RUNNING","other-supplier",null);
        var callback=mock(java.util.function.BooleanSupplier.class);
        rejects("PERSONAL_GENERATION_BUSY",()->budget(1,5).retryArchive(owner,work,original,callback));
        verifyNoInteractions(callback);assertEquals(0,debits());
    }
    @Test void concurrentRepeatsOfTheSameArchiveTransitionOnlyOnce() throws Exception {
        String owner=owner(),work=work(owner);
        String original=seedTask(work,UUID.randomUUID().toString(),"FAILED","supplier","AUDIO_ARCHIVE_FAILED");var budget=budget(1,1);
        var start=new CountDownLatch(1);var calls=new AtomicInteger();var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> action=()->{
                start.await();budget.retryArchive(owner,work,original,()->{calls.incrementAndGet();return db.update("UPDATE generation_task SET status='SAVING' WHERE id=?",original)==1;});return true;
            };
            var first=pool.submit(action);var second=pool.submit(action);start.countDown();
            assertTrue(first.get(10,TimeUnit.SECONDS));assertTrue(second.get(10,TimeUnit.SECONDS));assertEquals(1,calls.get());
            assertEquals(0,debits());assertEquals(0,reservations());
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test void strictArchiveRejectsBothContextFreeEntryPoints() {
        var budget=budget(1,2);var callback=mock(java.util.function.BooleanSupplier.class);
        assertThrows(IllegalStateException.class,()->budget.retryArchive(callback));
        assertThrows(IllegalStateException.class,budget::reserveArchiveRetry);verifyNoInteractions(callback);
    }

    @ParameterizedTest @ValueSource(strings={"QUEUED","WRITING","LYRICS_READY","SUBMITTING_MUSIC","SUBMISSION_UNKNOWN","MUSIC_QUEUED","LYRICS_SUBMISSION_UNKNOWN"})
    void everyUnresolvedQuickStageHoldsCapacityBeforeAnyPaidWork(String state) {
        String owner=owner();var held=candidate(owner,work(owner));
        seedQuick(held,state.equals("LYRICS_SUBMISSION_UNKNOWN")?"FAILED":state,state.equals("LYRICS_SUBMISSION_UNKNOWN")?state:null,null);
        String next=owner();var rejected=candidate(next,work(next));
        rejects("GLOBAL_GENERATION_BUSY",()->quick.create(rejected));
        assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());assertEquals(0,reservations());
        verifyNoInteractions(events);
    }
    @Test void aForeignTaskPointerAndMatchingRequestOnAnotherWorkDoNotReleaseQuickCapacity() {
        String owner=owner();var held=candidate(owner,work(owner));
        String foreign=seedTask(work(owner()),held.musicKey(),"RUNNING","supplier",null);
        seedQuick(held,"SUBMITTING_MUSIC",null,foreign);
        String next=owner();rejects("GLOBAL_GENERATION_BUSY",()->quick.create(candidate(next,work(next))));
        assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());
    }
    @Test void twoCreatorsRacingForTheLastQuickSlotCannotBothStartPaidWork() throws Exception {
        String a=owner(),b=owner();var first=candidate(a,work(a));var second=candidate(b,work(b));
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            java.util.function.Function<Entry,Callable<String>> action=flow->()->{
                start.await();try {quick.create(flow);return "accepted";}catch(DomainException e){return e.code();}
            };
            var x=pool.submit(action.apply(first));var y=pool.submit(action.apply(second));start.countDown();
            var result=List.of(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS));
            assertEquals(1,result.stream().filter("accepted"::equals).count());assertTrue(result.contains("GLOBAL_GENERATION_BUSY"));
            assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());assertEquals(0,reservations());
            verify(events,times(1)).schedule(eq(WorkflowEvents.Stage.QUICK),anyString(),eq("created"),isNull());
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @ParameterizedTest @ValueSource(strings={"SUBMISSION_UNKNOWN","SAVING","CHECKING_CLOSED"})
    void anActiveMusicTaskBlocksTheSameAuthorsNewQuick(String state) {
        String owner=owner();seedTask(work(owner),UUID.randomUUID().toString(),state.equals("CHECKING_CLOSED")?"FAILED":state,null,state.equals("CHECKING_CLOSED")?state:null);
        rejects("PERSONAL_GENERATION_BUSY",()->quick.create(candidate(owner,work(owner))));
        assertEquals(0,count("SELECT COUNT(*) FROM quick_creation"));verifyNoInteractions(events);
    }
    @Test void exactRepeatedQuickRequestReturnsItsOriginalFlowAtFullCapacity() {
        String owner=owner();var request=candidate(owner,work(owner));Entry original=quick.create(request);
        var repeated=new Entry(UUID.randomUUID().toString(),owner,request.workId(),0,request.requestKey(),"zh-CN","QUEUED",
                UUID.randomUUID().toString(),UUID.randomUUID().toString(),null,null,null,null,Instant.now());
        assertEquals(original,quick.create(repeated));assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));
        verify(events,times(1)).schedule(eq(WorkflowEvents.Stage.QUICK),eq(original.id()),eq("created"),isNull());
        assertEquals(0,debits());
        var conflict=new Entry(repeated.id(),owner,repeated.workId(),1,repeated.requestKey(),"zh-CN",repeated.status(),repeated.lyricsKey(),repeated.musicKey(),null,null,null,null,Instant.now());
        rejects("REQUEST_KEY_CONFLICT",()->quick.create(conflict));
    }
    @Test void terminalQuickRetryNeedsCapacityButUnknownRetryKeepsItsOriginalSlot() {
        String a=owner(),b=owner();var failed=candidate(a,work(a));var held=candidate(b,work(b));
        seedQuick(failed,"FAILED","LYRICS_PROVIDER_FAILED",null);seedQuick(held,"QUEUED",null,null);
        rejects("GLOBAL_GENERATION_BUSY",()->quick.retry(failed.workId(),failed.id(),"next-lyrics"));
        assertEquals("FAILED",quick.find(failed.workId(),failed.id()).orElseThrow().status());
        db.update("UPDATE quick_creation SET status='FAILED',error_code='LYRICS_SUBMISSION_UNKNOWN' WHERE id=?",held.id());
        assertTrue(quick.retry(held.workId(),held.id(),"retry-lyrics"));
        assertEquals("QUEUED",quick.find(held.workId(),held.id()).orElseThrow().status());
        assertEquals(0,debits());assertEquals(0,reservations());
    }
    @Test void quickRetryCannotReplayAnUnknownComposerOrAStillLeasedFlow() {
        String owner=owner();var flow=candidate(owner,work(owner));seedQuick(flow,"FAILED","LYRICS_SUBMISSION_UNKNOWN",null);
        db.update("INSERT INTO lyrics_composition_request VALUES(?,?,'UNKNOWN')",flow.workId(),flow.lyricsKey());
        assertFalse(quick.retry(flow.workId(),flow.id(),"new-lyrics"));
        db.update("DELETE FROM lyrics_composition_request");
        db.update("UPDATE quick_creation SET lease_token='held',lease_until=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP) WHERE id=?",flow.id());
        assertFalse(quick.retry(flow.workId(),flow.id(),"new-lyrics"));verifyNoInteractions(events);assertEquals(0,debits());
    }
    @Test void aConfirmedQuoteAlreadyBoundToTheSameRetryIsIdempotentEvenWhenFull() {
        String owner=owner();var flow=candidate(owner,work(owner));seedQuick(flow,"QUEUED",null,null);
        String quote=UUID.randomUUID().toString();
        db.update("INSERT INTO creation_quote(id,confirmed_at,quick_flow) VALUES(?,CURRENT_TIMESTAMP,?)",quote,flow.id());
        assertTrue(new CreationSpending(quote,(a,b,c,d,e)->fail("retry must not charge"))
                .dispatch(()->quick.retry(flow.workId(),flow.id(),"ignored-new-key")));
        assertEquals(flow.lyricsKey(),quick.find(flow.workId(),flow.id()).orElseThrow().lyricsKey());
        verifyNoInteractions(events);assertEquals(0,debits());
    }
    @Test void incompatibleOuterRepeatableReadFailsBeforeAnyAdmissionMutation() {
        String owner=owner(),work=work(owner);var bounded=budget(1,2);
        assertTrue(assertThrows(IllegalStateException.class,()->transactions.execute(tx->{bounded.reserve(owner,work,"music",Kind.MUSIC);return null;}))
                .getMessage().contains("READ_COMMITTED"));
        assertTrue(assertThrows(IllegalStateException.class,()->transactions.execute(tx->quick.create(candidate(owner,work))))
                .getMessage().contains("READ_COMMITTED"));
        assertEquals(0,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());assertEquals(0,reservations());
    }
    @Test void disabledPolicyRetainsLegacyExpiryAndLegacyOuterIsolation() {
        seedTask(work(owner()),UUID.randomUUID().toString(),"SUBMISSION_UNKNOWN",null,null);
        String owner=owner(),work=work(owner);
        var legacy=new JdbcUsageBudget(db,transactions,Map.of(Kind.MUSIC,new JdbcUsageBudget.Limits(-1,-1,1,1)),Clock.systemUTC(),ZoneOffset.UTC)
                .withCredits(ledger,null,pricing);
        transactions.executeWithoutResult(tx->legacy.reserve(owner,work,"legacy",Kind.MUSIC));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());
    }
    @Test void strictAllowanceShowsTheHeldSlotAcrossTheExactQuickToMusicHandoff() {
        String owner=owner();var flow=candidate(owner,work(owner));var budget=budget(1,2);
        seedQuick(flow,"SUBMITTING_MUSIC",null,null);
        assertEquals(1,budget.allowance(owner,Kind.MUSIC).active());
        String task=submit(budget,owner,flow.workId(),flow.musicKey());
        assertNull(quick.find(flow.workId(),flow.id()).orElseThrow().taskId());
        assertEquals(1,budget.allowance(owner,Kind.MUSIC).active(),"the same flow must not occupy both stages");
        db.update("UPDATE generation_task SET status='SUCCEEDED' WHERE id=?",task);
        assertEquals(0,budget.allowance(owner,Kind.MUSIC).active());
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @ParameterizedTest @ValueSource(strings={"quick-unknown","quick-lyrics-unknown","music-unknown","music-checking-closed"})
    void strictAllowanceKeepsUnknownSlotsEvenWhenTheirWorkIsDeleted(String state) {
        String owner=owner(),work=work(owner);
        switch(state) {
            case "quick-unknown" -> seedQuick(candidate(owner,work),"SUBMISSION_UNKNOWN",null,null);
            case "quick-lyrics-unknown" -> seedQuick(candidate(owner,work),"FAILED","LYRICS_SUBMISSION_UNKNOWN",null);
            case "music-unknown" -> seedTask(work,UUID.randomUUID().toString(),"SUBMISSION_UNKNOWN",null,null);
            case "music-checking-closed" -> seedTask(work,UUID.randomUUID().toString(),"FAILED",null,"CHECKING_CLOSED");
            default -> throw new AssertionError(state);
        }
        db.update("UPDATE music_work SET deleted_at=CURRENT_TIMESTAMP WHERE id=?",work);
        assertEquals(1,budget(1,2).allowance(owner,Kind.MUSIC).active());
        assertEquals(100,ledger.balance(owner));assertEquals(0,debits());
    }
    @Test void legacyAllowanceStillCountsOnlyItsOriginalGenerationStates() {
        String owner=owner(),work=work(owner);seedQuick(candidate(owner,work),"WRITING",null,null);
        var legacy=new JdbcUsageBudget(db,transactions,Map.of(Kind.MUSIC,new JdbcUsageBudget.Limits(-1,-1,1,2)),Clock.systemUTC(),ZoneOffset.UTC);
        assertEquals(0,legacy.allowance(owner,Kind.MUSIC).active());
        seedTask(work,UUID.randomUUID().toString(),"RUNNING","supplier",null);
        assertEquals(1,legacy.allowance(owner,Kind.MUSIC).active());
    }
    record StaleQuickCheckpoint(Entry flow,String task) {}
    StaleQuickCheckpoint staleCheckpoint(String owner,String state) {
        var flow=candidate(owner,work(owner));seedQuick(flow,"SUBMITTING_MUSIC",null,null);
        String task=submit(budget(1,100),owner,flow.workId(),flow.musicKey());
        db.update("UPDATE generation_task SET status=?,provider_task_id=?,last_error_code=? WHERE id=?",
                state.equals("CHECKING_CLOSED")?"FAILED":state,state.equals("CHECKING_CLOSED")?null:"synthetic-provider-id",
                state.equals("CHECKING_CLOSED")?state:null,task);
        return new StaleQuickCheckpoint(quick.find(flow.workId(),flow.id()).orElseThrow(),task);
    }
    @Test void completedExactGenerationReleasesCrossWorkQuickCreateDespiteAnOldCheckpoint() {
        String owner=owner();var previous=staleCheckpoint(owner,"SUCCEEDED");
        var originalTask=db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task());
        assertEquals(0,budget(1,100).allowance(owner,Kind.MUSIC).active());
        var created=quick.create(candidate(owner,work(owner)));
        assertEquals("QUEUED",created.status());
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(originalTask,db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task()));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @ParameterizedTest @ValueSource(strings={"RUNNING","SUBMISSION_UNKNOWN","CHECKING_CLOSED"})
    void anOldQuickCheckpointDoesNotReleaseActiveOrUnresolvedMusicForNewWork(String state) {
        String owner=owner();var previous=staleCheckpoint(owner,state);
        var originalTask=db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task());
        rejects("PERSONAL_GENERATION_BUSY",()->quick.create(candidate(owner,work(owner))));
        assertEquals(1,budget(1,100).allowance(owner,Kind.MUSIC).active());
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(originalTask,db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task()));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @Test void completedExactGenerationReleasesRetryOnAnotherWorkDespiteAnOldCheckpoint() {
        String owner=owner();var previous=staleCheckpoint(owner,"SUCCEEDED");
        var originalTask=db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task());
        var failed=candidate(owner,work(owner));seedQuick(failed,"FAILED","KNOWN_LYRICS_FAILURE",null);
        assertTrue(quick.retry(failed.workId(),failed.id(),UUID.randomUUID().toString()));
        assertEquals("QUEUED",quick.find(failed.workId(),failed.id()).orElseThrow().status());
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(originalTask,db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task()));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @ParameterizedTest @ValueSource(strings={"RUNNING","SUBMISSION_UNKNOWN","CHECKING_CLOSED"})
    void retryOnAnotherWorkStillRejectsActiveOrUnresolvedMusic(String state) {
        String owner=owner();var previous=staleCheckpoint(owner,state);
        var originalTask=db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task());
        var failed=candidate(owner,work(owner));seedQuick(failed,"FAILED","KNOWN_LYRICS_FAILURE",null);
        rejects("PERSONAL_GENERATION_BUSY",()->quick.retry(failed.workId(),failed.id(),UUID.randomUUID().toString()));
        assertEquals("FAILED",quick.find(failed.workId(),failed.id()).orElseThrow().status());
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(originalTask,db.queryForMap("SELECT * FROM generation_task WHERE id=?",previous.task()));
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());assertEquals(1,reservations());
    }
    @Test void legacyCrossWorkGuardsRemainUnchangedForAnOldQuickCheckpoint() {
        String owner=owner();var previous=staleCheckpoint(owner,"SUCCEEDED");
        var legacy=new JdbcQuickCreationRepository(db,transactions);
        var failed=candidate(owner,work(owner));seedQuick(failed,"FAILED","KNOWN_LYRICS_FAILURE",null);
        rejects("PERSONAL_GENERATION_BUSY",()->legacy.create(candidate(owner,failed.workId())));
        assertFalse(legacy.retry(failed.workId(),failed.id(),UUID.randomUUID().toString()));
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());
    }
    @Test void strictSameWorkFlowFenceRemainsWhileCrossWorkAdmissionUsesTheNewPredicates() {
        String owner=owner();var previous=staleCheckpoint(owner,"SUCCEEDED");
        rejects("QUICK_CREATION_PENDING",()->quick.create(candidate(owner,previous.flow().workId())));
        var failed=candidate(owner,previous.flow().workId());seedQuick(failed,"FAILED","KNOWN_LYRICS_FAILURE",null);
        assertFalse(quick.retry(failed.workId(),failed.id(),UUID.randomUUID().toString()));
        assertEquals(previous.flow(),quick.find(previous.flow().workId(),previous.flow().id()).orElseThrow());
        assertEquals(95,ledger.balance(owner));assertEquals(1,debits());
    }
    @Test void anotherUsageKindDoesNotAcquireQuicksMusicSlotInItsAllowance() {
        String owner=owner(),work=work(owner);seedQuick(candidate(owner,work),"WRITING",null,null);
        db.execute("CREATE TABLE cover_edit_task(work_id VARCHAR(64),status VARCHAR(32))");
        var limits=new JdbcUsageBudget.Limits(-1,-1,1,2);
        var budget=new JdbcUsageBudget(db,transactions,Map.of(Kind.MUSIC,limits,Kind.COVER,limits),Clock.systemUTC(),ZoneOffset.UTC).withStrictMusicAdmission(true);
        assertEquals(0,budget.allowance(owner,Kind.COVER).active());
        db.update("INSERT INTO cover_edit_task VALUES(?,'RUNNING')",work);
        assertEquals(1,budget.allowance(owner,Kind.COVER).active());assertEquals(1,budget.allowance(owner,Kind.MUSIC).active());
    }
    @Test void productionQuoteAndQuickServicePathUsesBoundedTransactionsAndReturnsTheOriginalFlow() {
        var quotes=new CreationQuotes(db,manager,works,ledger,pricing,mock(LyricFreeAllowance.class),mock(DailyQuota.class),new ObjectMapper());
        var generation=mock(GenerationApi.class);
        when(generation.findRequest(anyString(),anyString(),anyString())).thenReturn(Optional.empty());
        var composer=mock(LyricsCompositionService.class);
        var service=new QuickCreationService(quick,works,mock(LyricsApi.class),composer,generation,true);
        String owner=owner(),work=work(owner),key=UUID.randomUUID().toString();var intent=Map.of("language","zh-CN","workVersion",0);
        var offered=assertThrows(CreationQuotes.Required.class,()->quotes.execute(CreationQuotes.Action.QUICK,owner,work,key,intent,
                ()->service.start(owner,work,0,key,"zh-CN")));
        assertEquals(0,count("SELECT COUNT(*) FROM quick_creation"));
        var request=new MockHttpServletRequest();request.addHeader(CreationQuotes.HEADER,offered.offer.id());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var accepted=quotes.execute(CreationQuotes.Action.QUICK,owner,work,key,intent,()->service.start(owner,work,0,key,"zh-CN"));
        var repeated=quotes.execute(CreationQuotes.Action.QUICK,owner,work,key,intent,()->service.start(owner,work,0,key,"zh-CN"));
        assertEquals(accepted.id(),repeated.id());assertEquals(accepted.id(),db.queryForObject("SELECT quick_flow FROM creation_quote WHERE id=?",String.class,offered.offer.id()));
        assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());assertEquals(100,ledger.balance(owner));
        String another=owner(),draft=work(another),nextKey=UUID.randomUUID().toString();
        RequestContextHolder.resetRequestAttributes();
        var nextOffer=assertThrows(CreationQuotes.Required.class,()->quotes.execute(CreationQuotes.Action.QUICK,another,draft,nextKey,intent,
                ()->service.start(another,draft,0,nextKey,"zh-CN")));
        var nextRequest=new MockHttpServletRequest();nextRequest.addHeader(CreationQuotes.HEADER,nextOffer.offer.id());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(nextRequest));
        rejects("GLOBAL_GENERATION_BUSY",()->quotes.execute(CreationQuotes.Action.QUICK,another,draft,nextKey,intent,
                ()->service.start(another,draft,0,nextKey,"zh-CN")));
        assertNull(db.queryForObject("SELECT quick_flow FROM creation_quote WHERE id=?",String.class,nextOffer.offer.id()));
        assertEquals(0,count("SELECT COUNT(*) FROM creation_quote_use"));assertEquals(0,debits());
        verifyNoInteractions(composer);verify(generation,never()).submit(anyString(),anyString(),anyString(),anyString());
    }
    @Test void optionalLocalExecutorUsesReadCommittedOnlyWhenThePolicyIsEnabled() throws Exception {
        var generation=mock(GenerationApi.class);
        when(generation.findRequest(anyString(),anyString(),anyString())).thenReturn(Optional.empty());
        var composer=mock(LyricsCompositionService.class);
        when(composer.requestState(anyString(),anyString(),anyString())).thenReturn(new LyricsCompositionService.RequestState("UNKNOWN",null,"LYRICS_REQUEST_TIMEOUT"));
        var service=new QuickCreationService(quick,works,mock(LyricsApi.class),composer,generation,true);
        String owner=owner(),work=work(owner);
        var legacyExecutor=new LocalQuickCreation(service,quick,manager);
        try {
            assertTrue(assertThrows(IllegalStateException.class,()->legacyExecutor.start(owner,work,0,UUID.randomUUID().toString(),"zh-CN"))
                    .getMessage().contains("READ_COMMITTED"));
        } finally {legacyExecutor.close();}
        var boundedExecutor=new LocalQuickCreation(service,quick,manager,new MockEnvironment()
                .withProperty("qingfeng.generation.kie-first-overflow-enabled","true"));
        try {
            var accepted=boundedExecutor.start(owner,work,0,UUID.randomUUID().toString(),"zh-CN");
            assertNotNull(accepted.id());
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime()<deadline && !"FAILED".equals(quick.find(work,accepted.id()).orElseThrow().status())) Thread.sleep(10);
            assertEquals("LYRICS_SUBMISSION_UNKNOWN",quick.find(work,accepted.id()).orElseThrow().errorCode());
            assertEquals(1,count("SELECT COUNT(*) FROM quick_creation"));assertEquals(0,debits());
            verify(generation,never()).submit(anyString(),anyString(),anyString(),anyString());
        } finally {boundedExecutor.close();}
    }
}
