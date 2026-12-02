package com.qingfeng.music.server.payment;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class MembershipCreditPeriodsTest {
    private JdbcTemplate db;
    private JdbcFencedCreditsLedger ledger;
    private MembershipCreditPeriods periods;
    private Period period;

    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        db.update("INSERT INTO creator VALUES('a'),('b')");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__credits_ledger.sql")).execute(ds);
        db.execute("""
            CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY, owner_id VARCHAR(36) NOT NULL,
                source_type VARCHAR(24),source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,
                adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))
            """);
        db.execute("""
            CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),
                owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))
            """);
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");
        db.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");
        db.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V68__membership_credit_periods.sql")).execute(ds);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V69__stripe_membership_checkout.sql"),
            new ClassPathResource("db/migration/V14__google_identity.sql")).execute(ds);
        db.execute("CREATE TABLE creator_oidc_identity(creator_id VARCHAR(36))");
        db.execute("CREATE TABLE creator_authing_identity(creator_id VARCHAR(36))");
        var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
        ledger = new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        periods = ledger.membershipPeriods();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        period = new Period("invoice","subscription","basic",now.minusSeconds(100),now.plusSeconds(3600),20,990,"USD");
    }

    private void expire() {
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref=?",period.invoice());
    }

    @Test void memberDownloadPerRecordingAndRenewal() throws Exception {
        var access=new com.qingfeng.music.server.download.MusicMembershipAccess(db,true);
        var downloads=new com.qingfeng.music.server.download.DownloadEntitlements(db,ledger,access);
        var content=new com.qingfeng.music.media.api.MediaApi.Content(1,"audio/mpeg","song.mp3",
                ()->new java.io.ByteArrayInputStream(new byte[]{1}));
        var tx=new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        assertEquals("MEMBERSHIP_REQUIRED",assertThrows(DomainException.class,
                ()->tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content))).code());
        periods.open("a",period);
        periods.supplement("a",period.invoice(),Supplement.TOPUP,"pack",80);
        ledger.debit("a",5,"one-generation-task");
        var jobs=Executors.newFixedThreadPool(4);
        try {
            var start=new CountDownLatch(1);
            var futures=new java.util.ArrayList<Future<?>>();
            for(int i=0;i<4;i++) futures.add(jobs.submit(()->{
                assertTrue(start.await(10,TimeUnit.SECONDS));
                tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content));
                return null;
            }));
            start.countDown();
            for(var future:futures) future.get(20,TimeUnit.SECONDS);
        } finally { jobs.shutdownNow(); }
        assertEquals(76,ledger.balance("a"));
        assertFalse(downloads.unlocked("a","work","audio-b"));
        tx.executeWithoutResult(t->downloads.unlock("a","work","audio-b",content));
        assertEquals(57,ledger.balance("a"));
        expire();
        assertEquals("MEMBERSHIP_REQUIRED",assertThrows(DomainException.class,
                ()->downloads.unlocked("a","work","audio-a")).code());
        assertEquals(0,ledger.balance("a"));
        Instant end=db.queryForObject("SELECT ends_at FROM membership_period WHERE invoice_ref=?",Timestamp.class,period.invoice()).toInstant();
        periods.open("a",new Period("second","subscription","basic",end,end.plusSeconds(3600),100,990,"USD"));
        assertTrue(downloads.unlocked("a","work","audio-a"));
        tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content));
        assertEquals(100,ledger.balance("a"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE reference_id LIKE 'download-v2:%'",Integer.class));
    }

    @Test void stripeSubscriptionLifecycle() {
        new StripeMembershipScenario(db,ledger).exercise();
    }

    @Test void expiryAppliesToAllSourcesEvenWithoutWorker() {
        ledger.credit("a",10,"old");
        periods.open("a",period);
        periods.supplement("a","invoice",Supplement.TOPUP,"topup",4);
        periods.supplement("a","invoice",Supplement.UPGRADE,"upgrade",3);
        assertEquals(period,periods.active("a").orElseThrow());
        assertEquals(37,ledger.balance("a"));
        expire();
        assertTrue(periods.active("a").isEmpty());
        assertEquals(10,ledger.balance("a"));
        assertThrows(DomainException.class,()->ledger.debit("a",11,"too-much"));
        ledger.debit("a",10,"ok");
        assertEquals(0,ledger.balance("a"));
        periods.supplement("a","invoice",Supplement.TOPUP,"topup",4);
        assertThrows(IllegalStateException.class,()->periods.supplement("a","invoice",Supplement.TOPUP,"late",1));
    }

    @Test void refundReturnsToOriginalSourcesEvenAfterRenewal() {
        ledger.credit("a",10,"old");
        periods.open("a",period);
        ledger.debit("a",24,"job");
        ledger.debit("a",24,"job");
        assertEquals(6,ledger.balance("a"));
        expire();
        Instant nextStart=db.queryForObject("SELECT ends_at FROM membership_period",Timestamp.class).toInstant();
        periods.open("a",new Period("invoice2","subscription","plus",nextStart,nextStart.plusSeconds(3000),30,990,"USD"));
        ledger.refund("a","job");
        ledger.refund("a","job");
        assertEquals(40,ledger.balance("a"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM p0_credit_allocation WHERE restored=1",Integer.class));
    }

    @Test void replayChecksPeriodAndOwnerAndFutureCreditsAreUnavailable() {
        periods.open("a",period);
        periods.open("a",period);
        assertThrows(RuntimeException.class,()->periods.open("b",period));
        assertThrows(IllegalStateException.class,()->periods.open("a",new Period("overlap","s2","basic",period.start(),period.end(),20,990,"USD")));
        assertThrows(IllegalStateException.class,()->periods.open("a",new Period("invoice","subscription","other",period.start(),period.end(),30,990,"USD")));
        periods.open("a",new Period("future","subscription","basic",period.end(),period.end().plusSeconds(3000),30,990,"USD"));
        assertEquals(20,ledger.balance("a"));
    }

    @Test void newWelcomeGiftIsForCreationAndFrozenCreditsCannotBeSpent() {
        ledger.credit("a",19,"first-login:a");
        periods.open("a",period);
        db.update("UPDATE p0_credit_batch SET status='REVIEW',held=20 WHERE membership_period_ref='invoice'");
        assertEquals(19,ledger.balance("a"));
        assertThrows(DomainException.class,()->ledger.debitDownload("a",1,"download"));
        ledger.debit("a",5,"creation");
        ledger.refund("a","creation");
        assertEquals(19,ledger.balance("a"));
    }

    @Test void historicalGiftsKeepTheirOriginalScopeAndSupplementCanOnlyBeAppliedOnce() {
        // A pre-migration grant has no creation-only marker.
        ledger.credit("a",19,"historical-gift");
        ledger.credit("a",19,"first-login:a");
        assertEquals(38,ledger.balance("a"));
        assertEquals(19,ledger.balances("a").forDownload());
        ledger.debitDownload("a",19,"download");
        ledger.refund("a","download");
        assertEquals(19,ledger.balances("a").forDownload());
        periods.open("a",period);
        periods.supplement("a","invoice",Supplement.TOPUP,"order",100);
        periods.supplement("a","invoice",Supplement.TOPUP,"order",100);
        assertThrows(IllegalStateException.class,()->periods.supplement("a","invoice",Supplement.UPGRADE,"order",100));
        assertEquals(139,ledger.balances("a").forDownload());
    }

    @Test void concurrentDifferentJobsCanSpendLastFiveOnlyOnce() throws Exception {
        periods.open("a",period);
        ledger.debit("a",15,"prior");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        Callable<Boolean> spend = () -> {
            start.await();
            try { ledger.debit("a",5,UUID.randomUUID().toString()); return true; }
            catch (DomainException insufficient) { return false; }
        };
        try {
            var first=pool.submit(spend);
            var second=pool.submit(spend);
            start.countDown();
            assertNotEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            assertEquals(0,ledger.balance("a"));
        } finally { pool.shutdownNow(); }
    }
}
