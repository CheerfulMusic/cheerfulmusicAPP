package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.LogtoIdentityService;
import com.qingfeng.music.work.api.WorkApi;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QF_EXECUTION_MYSQL_TEST_PORT", matches="57346")
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:mysql://127.0.0.1:${QF_EXECUTION_MYSQL_TEST_PORT}/qf_execution_concurrency_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false",
    "spring.datasource.username=root","spring.datasource.password=","spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
    "qingfeng.auth.logto.subject-bridge.enabled=true",
    "qingfeng.auth.logto.subject-bridge.source-issuer=https://old.example.test/oidc",
    "qingfeng.auth.logto.subject-bridge.target-issuer=https://new.example.test/oidc"})
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogtoSubjectBridgeMySqlTest {
    static final String OLD="https://old.example.test/oidc", NEW="https://new.example.test/oidc";
    record Account(String id, String previous, String next) {
        Account(){this(uuid(),uuid(),uuid());}
        String csv(){return key(NEW,next)+","+key(OLD,previous)+","+id;}
    }
    static final Account SIGNIN=new Account(), PHONE=new Account(), CONFLICT=new Account(), STALE=new Account(),
        SPLIT=new Account(), MISSING=new Account();
    @Autowired JdbcTemplate db;
    @Autowired IdentityApi identities;
    @Autowired LogtoIdentityService logto;
    @Autowired WorkApi works;

    @DynamicPropertySource
    static void mapping(DynamicPropertyRegistry registry) throws Exception {
        String expectedUuid=System.getenv("QF_EXECUTION_MYSQL_TEST_UUID");
        assertNotNull(expectedUuid,"Use the project's verified isolated MySQL cohort");
        try (var connection=java.sql.DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:57346/qf_execution_concurrency_test?allowPublicKeyRetrieval=true&useSSL=false","root","");
             var statement=connection.createStatement();
             var rows=statement.executeQuery("SELECT DATABASE(),@@server_uuid,@@port")) {
            assertTrue(rows.next());
            assertEquals("qf_execution_concurrency_test",rows.getString(1));
            assertEquals(expectedUuid,rows.getString(2));
            assertEquals(57346,rows.getInt(3));
        }
        Path path=Files.createTempFile(Path.of("target"),"logto-bridge-mysql-", ".csv").toAbsolutePath();
        Files.write(path, java.util.List.of("new_subject_hash,old_subject_hash,creator_id",
            SIGNIN.csv(),PHONE.csv(),CONFLICT.csv(),STALE.csv(),SPLIT.csv(),MISSING.csv()));
        registry.add("qingfeng.auth.logto.subject-bridge.mapping-file",path::toString);
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        registry.add("qingfeng.auth.logto.subject-bridge.mapping-sha256",()->digest);
    }
    @BeforeAll void installProductionPhoneTableOnVerifiedFixture(){
        // The release cohort stops at V44. This service also uses the deployed V48 phone table.
        if (db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='creator_phone_binding'",Integer.class)==0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V48__phone_binding.sql"))
                .execute(java.util.Objects.requireNonNull(db.getDataSource()));
    }
    @Test void twoNewSessionsRestoreOriginalWorksAndCannotGiveAnotherSignupBonus() throws Exception {
        var signed=createKnown(SIGNIN);
        var work=works.create(signed.creatorId(),new WorkApi.Draft("妈妈","生日祝福","一同旅行","谢谢你","民谣","旅程"));
        assertEquals(1,grants(SIGNIN.id,"first-login:"));
        var pool=Executors.newFixedThreadPool(2);
        var ready=new CountDownLatch(2);
        try {
            var sessions=java.util.stream.IntStream.range(0,2).mapToObj(i->pool.submit(()->{
                var fresh=identities.create();
                ready.countDown();
                assertTrue(ready.await(10,TimeUnit.SECONDS));
                return sign(fresh,NEW,SIGNIN.next);
            })).toList();
            for(var future:sessions) {
                var result=future.get(25,TimeUnit.SECONDS);
                assertEquals(SIGNIN.id,result.creatorId());
                assertEquals(work.id(),works.get(result.creatorId(),work.id()).id());
            }
        } finally { pool.shutdownNow(); }
        assertEquals(1,grants(SIGNIN.id,"first-login:"));
        assertEquals(SIGNIN.id,sign(identities.create(),OLD,SIGNIN.previous).creatorId());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM creator_oidc_identity WHERE subject_hash=?",Integer.class,key(NEW,SIGNIN.next)));
    }
    @Test void unmappedEvenWithVerifiedMatchingEmailOrPreexistingTargetRowFailsClosed(){
        var guest=identities.create();
        String subject=uuid();
        var other=identities.create();
        db.update("INSERT INTO creator_oidc_identity(subject_hash,creator_id,email,created_at,updated_at) VALUES(?,?,?,NOW(),NOW())",
            key(NEW,subject),other.creatorId(),"matching@example.test");
        assertCode("LOGTO_MIGRATION_UNMAPPED",()->sign(guest,NEW,subject));
        assertCode("LOGTO_MIGRATION_UNMAPPED",()->sign(guest,"https://untrusted.example.test/oidc",subject));
        assertEquals(guest.creatorId(),identities.resolve(guest.token()).orElseThrow());
        assertEquals(0,grants(guest.creatorId(),"first-login:"));
    }
    @Test void aNewBindingAloneCannotReplaceTheOldOwnershipEvidence(){
        seedCreator(MISSING.id);
        db.update("INSERT INTO creator_oidc_identity(subject_hash,creator_id,created_at,updated_at) VALUES(?,?,NOW(),NOW())",
            key(NEW,MISSING.next),MISSING.id);
        var guest=identities.create();
        assertCode("LOGTO_ACCOUNT_CONFLICT",()->sign(guest,NEW,MISSING.next));
        assertEquals(guest.creatorId(),identities.resolve(guest.token()).orElseThrow());
        assertEquals(0,grants(MISSING.id,"first-login:"));
    }
    @Test void missingLegacyIdentityOrKeyAlreadyOwnedByAnotherCreatorRollsBack(){
        var guest=identities.create();
        createKnown(CONFLICT);
        var intruder=identities.create();
        db.update("INSERT INTO creator_phone_binding(subject_hash,creator_id,phone_masked) VALUES(?,?,?)",
            key(NEW,CONFLICT.next),intruder.creatorId(),"****1111");
        assertCode("LOGTO_ACCOUNT_CONFLICT",()->sign(guest,NEW,CONFLICT.next));
        seedCreator(STALE.id);
        var wrong=identities.create();
        sign(wrong,OLD,STALE.previous);
        assertCode("LOGTO_ACCOUNT_CONFLICT",()->sign(guest,NEW,STALE.next));
        assertEquals(guest.creatorId(),identities.resolve(guest.token()).orElseThrow());
        assertEquals(0,grants(guest.creatorId(),"first-login:"));
    }
    @Test void migratedPhoneRestoresItsOwnerAndNeverRepeatsBindingReward(){
        var guest=seedCreator(PHONE.id);
        var owner=sign(guest,OLD,uuid());
        logto.bindPhone(owner.token(),PHONE.id,OLD,PHONE.previous,"+15550000001");
        assertEquals(1,grants(PHONE.id,"phone-binding:"));
        logto.bindPhone(owner.token(),PHONE.id,NEW,PHONE.next,"+15550000001");
        logto.bindPhone(owner.token(),PHONE.id,NEW,PHONE.next,"+15550000001");
        assertEquals(PHONE.id,sign(identities.create(),NEW,PHONE.next).creatorId());
        assertEquals(1,grants(PHONE.id,"phone-binding:"));
        var stranger=sign(identities.create(),OLD,uuid());
        assertCode("LOGTO_ACCOUNT_CONFLICT",()->logto.bindPhone(stranger.token(),stranger.creatorId(),NEW,PHONE.next,"+15550000001"));
        assertCode("LOGTO_MIGRATION_UNMAPPED",()->logto.bindPhone(owner.token(),PHONE.id,NEW,uuid(),"+15550000002"));
    }
    @Test void targetAndSourceKeysAlreadyInDifferentTablesForSameOwnerAreIdempotent(){
        var owner=createKnown(SPLIT);
        db.update("INSERT INTO creator_phone_binding(subject_hash,creator_id,phone_masked) VALUES(?,?,?)",
            key(NEW,SPLIT.next),SPLIT.id,"****1234");
        assertEquals(SPLIT.id,sign(identities.create(),NEW,SPLIT.next).creatorId());
        logto.bindPhone(owner.token(),owner.creatorId(),NEW,SPLIT.next,"+15550001234");
        assertEquals(0,grants(SPLIT.id,"phone-binding:"));
    }
    private IdentityApi.Session createKnown(Account account){return sign(seedCreator(account.id),OLD,account.previous);}
    private IdentityApi.Session seedCreator(String id){
        db.update("INSERT INTO creator(id,created_at) VALUES(?,NOW())",id);
        var initial=identities.create();
        assertEquals(1,db.update("UPDATE creator_session SET creator_id=? WHERE token_hash=? AND creator_id=?",
            id,hash(initial.token()),initial.creatorId()));
        return new IdentityApi.Session(initial.token(),id);
    }
    private IdentityApi.Session sign(IdentityApi.Session session,String issuer,String sub){
        return logto.signIn(session.token(),session.creatorId(),issuer,sub,"matching@example.test",null,null);
    }
    private int grants(String owner,String prefix){
        return db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE owner_id=? AND reference_id=?",Integer.class,owner,prefix+owner);
    }
    private static void assertCode(String code,org.junit.jupiter.api.function.Executable action){
        assertEquals(code,assertThrows(DomainException.class,action).code());
    }
    private static String uuid(){return UUID.randomUUID().toString();}
    private static String key(String issuer,String sub){return hash(issuer+"\0"+sub);}
    private static String hash(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
}
