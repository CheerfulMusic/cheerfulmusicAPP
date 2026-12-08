package com.qingfeng.music.server;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/** A new schema on the disposable Quick MySQL fixture. */
@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT",matches="57[0-9]{3}")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:mysql://127.0.0.1:${QF_QUICK_MYSQL_TEST_PORT}/qf_creation_quote_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false&createDatabaseIfNotExist=true",
    "spring.datasource.username=root","spring.datasource.password=","spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
    "spring.flyway.target=63","spring.sql.init.mode=always",
    "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/test/music_capacity_activate_empty_ledger.sql",
    "qingfeng.credits.writer-fence.enabled=true","qingfeng.credits.writer-fence.expected-database=qf_creation_quote_test",
    "qingfeng.credits.writer-fence.expected-port=${QF_QUICK_MYSQL_TEST_PORT}","qingfeng.credits.enabled=true","qingfeng.credits.music-cost=5",
    "qingfeng.generation.enabled=true","qingfeng.lyrics.enabled=true","qingfeng.quick.accept-enabled=true",
    "qingfeng.quick.scheduler-enabled=false","qingfeng.invite.enabled=false"})
@ActiveProfiles("test")
class CreationQuoteMySqlIntegrationTest extends CreationQuoteIntegrationTest {
    @Override @Test
    void inquiryAndConcurrentConfirmationProduceOneDebitAndOneTask() throws Exception {
        super.inquiryAndConcurrentConfirmationProduceOneDebitAndOneTask();
        assertEquals(-5L, db.queryForObject(
                "SELECT amount FROM credit_ledger WHERE entry_type='DEBIT' AND reference_id=?", Long.class, chargeReference()));
        assertEquals(5L, db.queryForObject(
                "SELECT SUM(amount) FROM p0_credit_allocation WHERE debit_reference=?", Long.class, chargeReference()));
    }

    @Test
    void failedTaskInsertRollsBackDebitAndAllowsOriginalRequestToRetry() throws Exception {
        var body = request(false);
        String receipt = quote(body);
        db.execute("""
                CREATE TRIGGER qf_credit_test_fail_task BEFORE INSERT ON generation_task
                FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test: reject task insertion'
                """);
        try {
            var failure = send(path, body, receipt);
            assertEquals(500, failure.statusCode(), failure.body());
            assertEquals(25, ledger.balance(owner));
            assertEquals(0, tasks());
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT' AND reference_id=?", Integer.class, chargeReference()));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM p0_credit_allocation WHERE debit_reference=?", Integer.class, chargeReference()));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM model_usage_reservation WHERE work_id=? AND request_key=?", Integer.class, work, key));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM creation_quote_use WHERE quote_id=?", Integer.class, receipt));
        } finally {
            db.execute("DROP TRIGGER qf_credit_test_fail_task");
        }
        field(send(path, body, receipt), "id");
        assertEquals(20, ledger.balance(owner));
        assertEquals(1, tasks());
    }

    @Test
    void concurrentDistinctDebitsCanOnlySpendTheRemainingBalanceOnce() throws Exception {
        String preparation = "prepare:" + UUID.randomUUID();
        ledger.debit(owner, 20, preparation);
        ledger.debit(owner, 20, preparation);
        assertEquals(5, ledger.balance(owner));
        var conflict = assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                () -> ledger.debit(owner, 19, preparation));
        assertEquals("CREDIT_REFERENCE_CONFLICT", conflict.code());
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        String prefix = "compete:" + UUID.randomUUID();
        try {
            var first = pool.submit(() -> tryDebit(start, prefix + ":1"));
            var second = pool.submit(() -> tryDebit(start, prefix + ":2"));
            start.countDown();
            assertNotEquals(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, ledger.balance(owner));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT' AND reference_id LIKE ?
                """, Integer.class, prefix + ":%"));
    }

    private boolean tryDebit(CountDownLatch start, String reference) throws InterruptedException {
        start.await();
        try {
            ledger.debit(owner, 5, reference);
            return true;
        } catch (com.qingfeng.music.common.exception.DomainException error) {
            assertEquals("INSUFFICIENT_CREDITS", error.code());
            return false;
        }
    }

    private String chargeReference() {
        return com.qingfeng.music.credits.CreditReferences.of("MUSIC", work, key);
    }

    @org.springframework.test.context.DynamicPropertySource
    static void checkFixture(org.springframework.test.context.DynamicPropertyRegistry properties) {
        String port=System.getenv("QF_QUICK_MYSQL_TEST_PORT");
        if (port==null || !port.matches("57[0-9]{3}")) throw new IllegalStateException("Dedicated test port required");
        var url="jdbc:mysql://127.0.0.1:"+port+"/qf_creation_quote_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false&createDatabaseIfNotExist=true";
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(url,"root",""));
        org.junit.jupiter.api.Assertions.assertEquals("qf_creation_quote_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
        org.junit.jupiter.api.Assertions.assertEquals("127.0.0.1",jdbc.queryForObject("SELECT @@bind_address",String.class));
        org.junit.jupiter.api.Assertions.assertEquals(Integer.valueOf(port),jdbc.queryForObject("SELECT @@port",Integer.class));
        org.junit.jupiter.api.Assertions.assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
    }
}
