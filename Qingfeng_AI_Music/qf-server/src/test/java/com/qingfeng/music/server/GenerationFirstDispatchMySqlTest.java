package com.qingfeng.music.server;

import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.infrastructure.persistence.generation.ExecutionMapper;
import com.qingfeng.music.infrastructure.persistence.generation.MyBatisExecutionRepository;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QF_KIE_FIRST_MYSQL_TEST_PORT",matches="57[0-9]{3}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GenerationFirstDispatchMySqlTest {
    private static final String KIE = "kie-suno";
    private static final String B = "kie-suno:b";
    private static final String C = "kie-suno:c";
    private static final List<String> KIE_ACCOUNTS = List.of(KIE,B,C);
    private static final Set<String> ELIGIBLE = Set.of(KIE,B,C,MusicAccounts.ACE);
    private static final Instant PROCESS_CLOCK = Instant.parse("2000-01-01T00:00:00Z");
    private static final int KIE_FIXTURE_LIMIT = 2;
    private static final int ACE_FIXTURE_LIMIT = 5;
    private JdbcTemplate server;
    private JdbcTemplate fixture;
    private JdbcTemplate restricted;
    private MyBatisExecutionRepository repository;
    private String database;
    private String grantee;
    private ExecutionMapper restrictedMapper;

    @BeforeAll void establishDisposableFixture() throws Exception {
        String expectedUuid = System.getenv("QF_KIE_FIRST_MYSQL_TEST_UUID");
        assertNotNull(expectedUuid,"Set the isolated server UUID before running this class");
        assertTrue(expectedUuid.matches("[0-9a-fA-F-]{36}"));
        assertNotEquals("32d266cb-ee34-11f1-8307-00163e0e799a",expectedUuid.toLowerCase(java.util.Locale.ROOT));
        String base = "jdbc:mysql://127.0.0.1:" + System.getenv("QF_KIE_FIRST_MYSQL_TEST_PORT") + "/";
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        server = new JdbcTemplate(new DriverManagerDataSource(base+options,"root",""));
        assertEquals(expectedUuid,server.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals("8.0.46",server.queryForObject("SELECT VERSION()",String.class));

        String suffix = UUID.randomUUID().toString().replace("-","");
        String schema = "qf_kie_dispatch_" + suffix;
        server.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4");
        database = schema;
        fixture = new JdbcTemplate(new DriverManagerDataSource(base+database+options,"root",""));
        fixture.execute("""
            CREATE TABLE generation_task (
                id VARCHAR(36) PRIMARY KEY, work_id VARCHAR(36) NOT NULL, revision_id VARCHAR(36) NOT NULL,
                work_version BIGINT NOT NULL, request_key VARCHAR(36) NOT NULL, title VARCHAR(100) NOT NULL,
                lyrics TEXT NOT NULL, style VARCHAR(80) NOT NULL, provider VARCHAR(80) NOT NULL, status VARCHAR(32) NOT NULL,
                created_at TIMESTAMP(6) NOT NULL, provider_task_id VARCHAR(255), audio_url TEXT, asset_id VARCHAR(36),
                lease_token VARCHAR(36), lease_until TIMESTAMP(6), next_attempt_at TIMESTAMP(6),
                submit_attempts INT NOT NULL DEFAULT 0, archive_attempts INT NOT NULL DEFAULT 0,
                query_failures INT NOT NULL DEFAULT 0, last_error_code VARCHAR(64), updated_at TIMESTAMP(6),
                vocal_gender VARCHAR(16) NOT NULL DEFAULT 'AUTO',
                UNIQUE KEY uq_generation_request(work_id,request_key),
                KEY idx_task_scan(provider,status,next_attempt_at,lease_until)
            ) ENGINE=InnoDB
            """);
        fixture.execute("""
            CREATE TABLE generation_worker_lock (
                provider VARCHAR(80) PRIMARY KEY, lease_token VARCHAR(36), lease_until TIMESTAMP(6)
            ) ENGINE=InnoDB
            """);
        fixture.execute("""
            CREATE TABLE generation_attempt (
                id VARCHAR(36) PRIMARY KEY, task_id VARCHAR(36) NOT NULL, phase VARCHAR(20) NOT NULL,
                outcome VARCHAR(24) NOT NULL, error_code VARCHAR(64), started_at TIMESTAMP(6) NOT NULL,
                ended_at TIMESTAMP(6), INDEX idx_attempt_task(task_id,started_at)
            ) ENGINE=InnoDB
            """);
        fixture.execute("CREATE TABLE generation_audio_reference (task_id VARCHAR(36) PRIMARY KEY) ENGINE=InnoDB");
        fixture.execute("CREATE TABLE section_edit (task_id VARCHAR(36) PRIMARY KEY) ENGINE=InnoDB");
        String username = "qfk_" + suffix.substring(0,16);
        String password = UUID.randomUUID().toString();
        String user = "'" + username + "'@'127.0.0.1'";
        server.execute("CREATE USER " + user + " IDENTIFIED BY '" + password + "'");
        grantee = user;
        for (String table : List.of("generation_task","generation_worker_lock","generation_attempt")) {
            server.execute("GRANT SELECT,INSERT,UPDATE ON " + database + "." + table + " TO " + grantee);
        }

        for(String table:List.of("generation_audio_reference","section_edit"))
            server.execute("GRANT SELECT ON " + database + "." + table + " TO " + grantee);
        var source = new DriverManagerDataSource(base+database+options,username,password);
        restricted = new JdbcTemplate(source);
        var mybatis = new Configuration();
        mybatis.setMapUnderscoreToCamelCase(true);
        mybatis.addMapper(ExecutionMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(mybatis);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(ExecutionMapper.class);
        restrictedMapper=mapper;
        repository = new MyBatisExecutionRepository(mapper)
                .withCredits(restricted,new TransactionTemplate(new DataSourceTransactionManager(source)),null)
                .withFirstDispatch(new MusicAccounts.FirstDispatch(KIE_ACCOUNTS,KIE_FIXTURE_LIMIT,ACE_FIXTURE_LIMIT));
    }

    @AfterAll void releaseDisposableFixture() {
        try {
            if (grantee != null) server.execute("DROP USER " + grantee);
        } finally {
            if (database != null) server.execute("DROP DATABASE " + database);
        }
    }

    @BeforeEach void clearOwnTables() {
        fixture.execute("DELETE FROM generation_audio_reference");
        fixture.execute("DELETE FROM section_edit");
        fixture.execute("DELETE FROM generation_attempt");
        fixture.execute("DELETE FROM generation_task");
        fixture.execute("DELETE FROM generation_worker_lock");
    }

    @Test void competitorsUseOneLastKieSlotThenOnlyAcceptedTasksCanTriggerAce() throws Exception {
        accepted(KIE,1);
        accepted(B,2);
        accepted(C,2);
        accepted(MusicAccounts.ACE,4);
        queued(MusicAccounts.UNASSIGNED);
        queued(MusicAccounts.UNASSIGNED);
        var start = new CyclicBarrier(2);
        var threads = Executors.newFixedThreadPool(2);
        Optional<ExecutionRepository.Execution> first;
        Optional<ExecutionRepository.Execution> second;
        try {
            var left = threads.submit(() -> { start.await(10,TimeUnit.SECONDS); return claimUnassigned(ELIGIBLE); });
            var right = threads.submit(() -> { start.await(10,TimeUnit.SECONDS); return claimUnassigned(ELIGIBLE); });
            first = left.get(15,TimeUnit.SECONDS);
            second = right.get(15,TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(15,TimeUnit.SECONDS));
        }
        assertNotEquals(first.isPresent(),second.isPresent());
        var winner = first.orElseGet(second::orElseThrow);
        assertEquals(KIE,winner.task().provider());
        assertEquals(1,waiting());
        assertTrue(repository.startSubmission(winner.task().id(),winner.leaseToken(),PROCESS_CLOCK));
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty(),"SUBMITTING without an acceptance cannot trigger ACE");
        repository.accepted(winner.task().id(),"late-accepted",actualTime(),actualTime());
        var overflow = claimUnassigned(ELIGIBLE).orElseThrow();
        assertEquals(MusicAccounts.ACE,overflow.task().provider());
        queued(MusicAccounts.UNASSIGNED);
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty(),"ACE active plus reserved slots are capped");
        assertEquals(1,waiting());
    }

    @Test void staleUnknownAndClosedCheckingOccupyTheOriginalAccountWithoutFillingAceGate() {
        accepted(KIE,1);
        accepted(B,2);
        accepted(C,2);
        String old = insert(KIE,"SUBMISSION_UNKNOWN",null);
        fixture.update("UPDATE generation_task SET updated_at=TIMESTAMPADD(MINUTE,-20,CURRENT_TIMESTAMP(6)) WHERE id=?",old);
        queued(MusicAccounts.UNASSIGNED);
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty());
        assertTrue(repository.closeChecking("work",old,actualTime()));
        assertEquals("CHECKING_CLOSED",fixture.queryForObject("SELECT last_error_code FROM generation_task WHERE id=?",String.class,old));
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty());
        repository.accepted(old,"reconciled-old",actualTime(),actualTime());
        assertEquals(KIE,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,old));
        assertEquals("reconciled-old",fixture.queryForObject("SELECT provider_task_id FROM generation_task WHERE id=?",String.class,old));
        assertEquals(MusicAccounts.ACE,claimUnassigned(ELIGIBLE).orElseThrow().task().provider());
    }

    @Test void coolingCannotReplaceAHealthyAcceptanceProofAndLegacyQueuesStayBound() {
        accepted(KIE,2);
        accepted(B,2);
        accepted(C,2);
        queued(MusicAccounts.UNASSIGNED);
        assertEquals(MusicAccounts.ACE,claimUnassigned(Set.of(KIE,B,MusicAccounts.ACE)).orElseThrow().task().provider());
        queued(MusicAccounts.UNASSIGNED);
        fixture.update("UPDATE generation_task SET last_error_code='QUERY_RETRY' WHERE provider=? AND status='RUNNING'",C);
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty(),"Failed queries cannot be used as proof of saturation");
        String legacy = queued(B);
        assertTrue(repository.claim(B,"full",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),
                ExecutionRepository.Phase.SUBMIT,KIE_FIXTURE_LIMIT).isEmpty());
        fixture.update("UPDATE generation_task SET status='SUCCEEDED' WHERE provider=? AND status='RUNNING'",B);
        var old = repository.claim(B,"old-claim",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),
                ExecutionRepository.Phase.SUBMIT,KIE_FIXTURE_LIMIT).orElseThrow();
        assertEquals(legacy,old.task().id());
        assertEquals(B,old.task().provider());
        assertEquals(B,claimUnassigned(ELIGIBLE).orElseThrow().task().provider());
        assertEquals(0,waiting());
    }

    @Test void allKieAccountsUnavailableCanDispatchUnassignedWorkToAce() {
        String id=queued(MusicAccounts.UNASSIGNED);
        assertEquals(id,claimUnassigned(Set.of(MusicAccounts.ACE)).orElseThrow().task().id());
        assertEquals(MusicAccounts.ACE,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,id));
    }

    @Test void onlyDurableUnsentProofCanMoveAnExistingTaskAndAceStillEnforcesItsCap() {
        String id=queued(B);
        var task=repository.claim(B,"source",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),ExecutionRepository.Phase.SUBMIT,2).orElseThrow();
        assertTrue(repository.startSubmission(id,"source",PROCESS_CLOCK));
        String attempt=repository.attempt(id,"SUBMIT",actualTime());
        assertFalse(repository.fallbackUnaccepted(id,"source",attempt,actualTime()));
        repository.finishAttempt(attempt,"NOT_SENT","PROVIDER_CONNECT_FAILED",actualTime());
        assertFalse(repository.fallbackUnaccepted(id,"wrong-owner",attempt,actualTime()));
        assertTrue(repository.fallbackUnaccepted(id,"source",attempt,actualTime()));
        assertFalse(repository.fallbackUnaccepted(id,"source",attempt,actualTime()));
        assertEquals(MusicAccounts.UNASSIGNED,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,id));
        assertEquals(1,fixture.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND outcome='NOT_SENT'",Integer.class,id));
        accepted(MusicAccounts.ACE,ACE_FIXTURE_LIMIT);
        assertTrue(claimUnassigned(Set.of(MusicAccounts.ACE)).isEmpty());
        fixture.update("UPDATE generation_task SET status='SUCCEEDED' WHERE provider=? AND status='RUNNING'",MusicAccounts.ACE);
        var fallback=claimUnassigned(Set.of(MusicAccounts.ACE)).orElseThrow();
        assertEquals(id,fallback.task().id());
        assertTrue(repository.startSubmission(id,fallback.leaseToken(),PROCESS_CLOCK));
        repository.accepted(id,"ace-receipt",actualTime(),actualTime());
        assertFalse(repository.fallbackUnaccepted(id,fallback.leaseToken(),attempt,actualTime()));
        assertEquals("ace-receipt",fixture.queryForObject("SELECT provider_task_id FROM generation_task WHERE id=?",String.class,id));
    }

    @Test void threeProvenRejectedAccountsSurviveRestartThenTheSameTaskCanUseAce() {
        String id=queued(MusicAccounts.UNASSIGNED);
        var tried=new java.util.HashSet<String>();
        for(int index=0;index<3;index++) {
            var task=claimUnassigned(ELIGIBLE).orElseThrow();
            assertEquals(id,task.task().id());
            assertTrue(KIE_ACCOUNTS.contains(task.task().provider()));
            assertTrue(tried.add(task.task().provider()),"A rejected account must not be retried for this task");
            assertTrue(repository.startSubmission(id,task.leaseToken(),PROCESS_CLOCK));
            String attempt=repository.attempt(id,"SUBMIT",actualTime());
            repository.finishAttempt(attempt,index==1?"NOT_SENT":"REJECTED",index==1?"PROVIDER_CONNECT_FAILED":"PROVIDER_AUTH_FAILED",actualTime());
            assertTrue(repository.fallbackUnaccepted(id,task.leaseToken(),attempt,actualTime()));
            assertEquals(MusicAccounts.UNASSIGNED,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,id));
            assertNull(fixture.queryForObject("SELECT last_error_code FROM generation_task WHERE id=?",String.class,id));
            repository=new MyBatisExecutionRepository(restrictedMapper)
                .withCredits(restricted,new TransactionTemplate(new DataSourceTransactionManager(restricted.getDataSource())),null)
                .withFirstDispatch(new MusicAccounts.FirstDispatch(KIE_ACCOUNTS,KIE_FIXTURE_LIMIT,ACE_FIXTURE_LIMIT));
        }
        accepted(MusicAccounts.ACE,ACE_FIXTURE_LIMIT);
        assertTrue(claimUnassigned(ELIGIBLE).isEmpty(),"ACE must honor its own five-slot cap");
        fixture.update("UPDATE generation_task SET status='SUCCEEDED' WHERE provider=? AND status='RUNNING'",MusicAccounts.ACE);
        var ace=claimUnassigned(ELIGIBLE).orElseThrow();
        assertEquals(id,ace.task().id());assertEquals(MusicAccounts.ACE,ace.task().provider());
        assertNull(ace.task().errorCode(),"The fourth dispatch must not trip the three-attempt preparation guard");
        assertTrue(repository.startSubmission(id,ace.leaseToken(),PROCESS_CLOCK));
        repository.accepted(id,"one-ace-receipt",actualTime(),actualTime());
        assertEquals(3,fixture.queryForObject("SELECT COUNT(DISTINCT error_code) FROM generation_attempt WHERE task_id=? AND phase='KIE_REJECTED' AND outcome='COMPLETED'",Integer.class,id));
        assertEquals(3,fixture.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND phase='SUBMIT'",Integer.class,id));
    }

    @Test void unknownOrStaleProofCannotAuthorizeAnotherAccount() {
        String id=queued(KIE);var task=repository.claim(KIE,"owned",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),ExecutionRepository.Phase.SUBMIT,2).orElseThrow();
        assertTrue(repository.startSubmission(id,"owned",PROCESS_CLOCK));
        String stale=repository.attempt(id,"SUBMIT",actualTime());
        repository.finishAttempt(stale,"REJECTED","PROVIDER_AUTH_FAILED",actualTime());
        fixture.update("UPDATE generation_task SET updated_at=TIMESTAMPADD(SECOND,1,updated_at) WHERE id=?",id);
        assertFalse(repository.fallbackUnaccepted(id,"owned",stale,actualTime()));
        fixture.update("UPDATE generation_task SET updated_at=TIMESTAMPADD(SECOND,-1,updated_at) WHERE id=?",id);
        repository.finishAttempt(stale,"UNKNOWN","SUBMISSION_UNKNOWN",actualTime());
        assertFalse(repository.fallbackUnaccepted(id,"owned",stale,actualTime()));
        assertEquals(0,fixture.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND phase='KIE_REJECTED'",Integer.class,id));
    }

    @Test void markerInsertFailureRollsBackTaskReassignment() {
        String id=queued(KIE);repository.claim(KIE,"owned",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),ExecutionRepository.Phase.SUBMIT,2).orElseThrow();
        assertTrue(repository.startSubmission(id,"owned",PROCESS_CLOCK));
        String attempt=repository.attempt(id,"SUBMIT",actualTime());repository.finishAttempt(attempt,"REJECTED","PROVIDER_AUTH_FAILED",actualTime());
        server.execute("REVOKE INSERT ON "+database+".generation_attempt FROM "+grantee);
        try {
            assertThrows(DataAccessException.class,()->repository.fallbackUnaccepted(id,"owned",attempt,actualTime()));
            assertEquals(KIE,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,id));
            assertEquals("SUBMITTING",fixture.queryForObject("SELECT status FROM generation_task WHERE id=?",String.class,id));
            assertEquals(0,fixture.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND phase='KIE_REJECTED'",Integer.class,id));
        } finally {server.execute("GRANT INSERT ON "+database+".generation_attempt TO "+grantee);}
    }

    @Test void referenceAndSectionOperationsCannotBeChangedIntoAceSongs() {
        for(String table:List.of("generation_audio_reference","section_edit")) {
            String id=queued(KIE);repository.claim(KIE,"owned",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),ExecutionRepository.Phase.SUBMIT,2).orElseThrow();
            assertTrue(repository.startSubmission(id,"owned",PROCESS_CLOCK));fixture.update("INSERT INTO "+table+"(task_id) VALUES(?)",id);
            String attempt=repository.attempt(id,"SUBMIT",actualTime());repository.finishAttempt(attempt,"REJECTED","PROVIDER_AUTH_FAILED",actualTime());
            assertFalse(repository.fallbackUnaccepted(id,"owned",attempt,actualTime()));
            fixture.update("UPDATE generation_task SET status='FAILED' WHERE id=?",id);
        }
    }

    @Test void vocalAndOrdinaryShareTheCapAndAnExpiredLeaseCannotBeRenewedOrStarted() {
        String vocal = MusicAccounts.vocalQueue(KIE);
        accepted(vocal,1);
        accepted(B,2);
        accepted(C,2);
        String old = queued(KIE);
        fixture.update("UPDATE generation_task SET lease_token='expired',lease_until=TIMESTAMPADD(SECOND,-10,CURRENT_TIMESTAMP(6)) WHERE id=?",old);
        assertFalse(repository.renew(KIE,old,"expired",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120)));
        assertFalse(repository.startSubmission(old,"expired",PROCESS_CLOCK));
        String pending = queued(MusicAccounts.UNASSIGNED);
        assertEquals(pending,claimUnassigned(ELIGIBLE).orElseThrow().task().id());
        queued(vocal);
        assertTrue(repository.claim(vocal,"full",PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120),
                ExecutionRepository.Phase.SUBMIT,KIE_FIXTURE_LIMIT).isEmpty());
        assertEquals(KIE,fixture.queryForObject("SELECT provider FROM generation_task WHERE id=?",String.class,old));
    }

    @Test void queryAndArchiveStillUseTheirOriginalProviderWithSubmitPaused() {
        String query = insert(B,"RUNNING","existing");
        String saving = insert(MusicAccounts.ACE,"SAVING","saved");
        Instant now = actualTime();
        assertEquals(query,repository.claim(B,"query",now,now.plusSeconds(120),
                ExecutionRepository.Phase.QUERY,0).orElseThrow().task().id());
        assertEquals(saving,repository.claim(MusicAccounts.ACE,"archive",now,now.plusSeconds(120),
                ExecutionRepository.Phase.ARCHIVE,0).orElseThrow().task().id());
        var denied = assertThrows(DataAccessException.class, () -> restricted.update("DELETE FROM generation_task WHERE id='none'"));
        assertEquals(1142,assertInstanceOf(SQLException.class,denied.getMostSpecificCause()).getErrorCode());
    }

    private Optional<ExecutionRepository.Execution> claimUnassigned(Set<String> eligible) {
        return repository.claimUnassigned(eligible,UUID.randomUUID().toString(),PROCESS_CLOCK,PROCESS_CLOCK.plusSeconds(120));
    }

    private int waiting() {
        return fixture.queryForObject("SELECT COUNT(*) FROM generation_task WHERE provider='music-unassigned' AND status='QUEUED'",Integer.class);
    }

    private Instant actualTime() {
        return fixture.queryForObject("SELECT CURRENT_TIMESTAMP(6)",java.sql.Timestamp.class).toInstant();
    }

    private void accepted(String provider, int count) {
        for (int n=0; n<count; n++) insert(provider,"RUNNING",UUID.randomUUID().toString());
    }

    private String queued(String provider) { return insert(provider,"QUEUED",null); }

    private String insert(String provider, String status, String external) {
        String id = UUID.randomUUID().toString();
        fixture.update("""
            INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,
                provider,status,provider_task_id,created_at,next_attempt_at,updated_at)
            VALUES(?,'work','revision',1,?,'Fixture','Text','folk',?,?,?,
                CURRENT_TIMESTAMP(6),TIMESTAMPADD(SECOND,-10,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6))
            """,id,id,provider,status,external);
        return id;
    }
}
