package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.common.exception.DomainException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** A disposable MySQL instance only; never the main database or its tunnel. */
@EnabledIfEnvironmentVariable(named="QF_LEDGER_READONLY_MYSQL_URL", matches=".+")
class MembershipReadOnlyGrantsMySqlTest {
    @Test void debitUsesReadOnlyPeriodsAndPreservesExpiryLocksAndRollback() throws Exception {
        String url=System.getenv("QF_LEDGER_READONLY_MYSQL_URL");
        assertEquals("jdbc:mysql://127.0.0.1:23443/qf_ledger_readonly_test?allowPublicKeyRetrieval=true&useSSL=false",url);
        var adminSource=new DriverManagerDataSource(url,"root","");
        var admin=new JdbcTemplate(adminSource);
        assertEquals(System.getenv("QF_LEDGER_READONLY_MYSQL_UUID"),admin.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals(Path.of(System.getenv("QF_LEDGER_READONLY_MYSQL_DATADIR")).toRealPath(),
                Path.of(admin.queryForObject("SELECT @@datadir",String.class)).toRealPath());
        assertEquals("8.0.46",admin.queryForObject("SELECT VERSION()",String.class));
        admin.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        admin.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        admin.execute("CREATE TABLE credit_ledger(entry_type VARCHAR(16),reference_id VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,created_at TIMESTAMP(6),PRIMARY KEY(entry_type,reference_id))");
        admin.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");
        admin.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");
        admin.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(120) PRIMARY KEY,starts_at TIMESTAMP(6),ends_at TIMESTAMP(6),private_data VARCHAR(40))");
        admin.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY,owner_id VARCHAR(36),source_type VARCHAR(24),original BIGINT,consumed BIGINT DEFAULT 0,adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6),membership_period_ref VARCHAR(120))");
        admin.execute("CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))");
        admin.execute("INSERT INTO creator VALUES('owner')");
        admin.execute("INSERT INTO credit_account VALUES('owner',30,CURRENT_TIMESTAMP(6))");
        admin.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        admin.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        admin.execute("INSERT INTO membership_period VALUES('active',CURRENT_TIMESTAMP(6)-INTERVAL 1 DAY,CURRENT_TIMESTAMP(6)+INTERVAL 1 DAY,'private'),('expired',CURRENT_TIMESTAMP(6)-INTERVAL 2 DAY,CURRENT_TIMESTAMP(6)-INTERVAL 1 DAY,'private'),('future',CURRENT_TIMESTAMP(6)+INTERVAL 1 DAY,CURRENT_TIMESTAMP(6)+INTERVAL 2 DAY,'private')");
        for(String period:new String[]{"active","expired","future"})
            admin.update("INSERT INTO p0_credit_batch(reference,owner_id,source_type,original,created_at,membership_period_ref) VALUES(?,'owner','MONTHLY',10,CURRENT_TIMESTAMP(6),?)",period,period);
        admin.execute("CREATE USER 'period_reader'@'127.0.0.1' IDENTIFIED BY 'isolated-test-only'");
        for(String table:new String[]{"creator","credit_account","credit_ledger","p0_credit_writer_policy","p0_credit_cutover_state","p0_credit_batch","p0_credit_allocation"})
            admin.execute("GRANT SELECT,INSERT,UPDATE ON qf_ledger_readonly_test."+table+" TO 'period_reader'@'127.0.0.1'");
        admin.execute("GRANT SELECT(invoice_ref,starts_at,ends_at) ON qf_ledger_readonly_test.membership_period TO 'period_reader'@'127.0.0.1'");
        var source=new DriverManagerDataSource(url,"period_reader","isolated-test-only");
        var db=new JdbcTemplate(source);
        // Reproduce the exact old failure with the same restricted grants.
        var denied=assertThrows(org.springframework.dao.DataAccessException.class,()->db.queryForList("SELECT b.*,p.ends_at FROM p0_credit_batch b LEFT JOIN membership_period p ON p.invoice_ref=b.membership_period_ref FOR UPDATE"));
        assertEquals(1142,((SQLException)denied.getMostSpecificCause()).getErrorCode());
        assertThrows(org.springframework.dao.DataAccessException.class,()->db.queryForList("SELECT private_data FROM membership_period"));
        var tx=new TransactionTemplate(new JdbcTransactionManager(source));
        var ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        ledger.debit("owner",6,"first");
        assertEquals(24,admin.queryForObject("SELECT balance FROM credit_account",Long.class));
        assertEquals(6,admin.queryForObject("SELECT consumed FROM p0_credit_batch WHERE reference='active'",Long.class));
        assertThrows(DomainException.class,()->ledger.debitDownload("owner",5,"insufficient"));
        assertEquals(0,admin.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE reference_id='insufficient'",Integer.class));
        assertEquals(0,admin.queryForObject("SELECT SUM(consumed) FROM p0_credit_batch WHERE reference IN ('expired','future')",Long.class));
        // A shared period read still blocks a concurrent boundary update until commit.
        var executor=Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(status->{
                ledger.debit("owner",1,"locked");
                Future<?> change=executor.submit(()->admin.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref='active'"));
                assertThrows(TimeoutException.class,()->change.get(300,TimeUnit.MILLISECONDS));
            });
        } finally {executor.shutdown();assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS));}
        assertThrows(DomainException.class,()->ledger.debit("owner",1,"expired-after-commit"));
        assertEquals(23,admin.queryForObject("SELECT balance FROM credit_account",Long.class));
        verifyPaidPeriodWithInsertOnly(admin, db, ledger);
    }

    private static void verifyPaidPeriodWithInsertOnly(JdbcTemplate admin, JdbcTemplate db, JdbcFencedCreditsLedger ledger) {
        admin.execute("ALTER TABLE membership_period ADD owner_id VARCHAR(36), ADD subscription_ref VARCHAR(120), ADD plan_code VARCHAR(40), ADD monthly_credits BIGINT, ADD price_minor BIGINT, ADD currency CHAR(3)");
        admin.execute("ALTER TABLE membership_period ADD UNIQUE (invoice_ref,owner_id)");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V75__stripe_membership_payment.sql"))
                .execute(admin.getDataSource());
        admin.execute("GRANT SELECT(invoice_ref,owner_id,unfunded) ON qf_ledger_readonly_test.stripe_membership_payment TO 'period_reader'@'127.0.0.1'");
        admin.execute("ALTER TABLE p0_credit_batch ADD source_id VARCHAR(160)");
        admin.execute("CREATE TABLE membership_subscription(subscription_ref VARCHAR(120) PRIMARY KEY, owner_id VARCHAR(36))");
        admin.execute("GRANT SELECT,INSERT ON qf_ledger_readonly_test.membership_period TO 'period_reader'@'127.0.0.1'");
        admin.execute("GRANT SELECT,INSERT,UPDATE(subscription_ref) ON qf_ledger_readonly_test.membership_subscription TO 'period_reader'@'127.0.0.1'");
        var start = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(60);
        var period = new com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period(
                "paid-invoice", "paid-subscription", "basic", start, start.plusSeconds(86400), 100, 990, "USD");
        var periods = ledger.membershipPeriods();
        periods.open("owner", period);
        periods.open("owner", period);
        periods.supplement("owner", period.invoice(),
                com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.TOPUP, "supplement", 5);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM membership_period WHERE invoice_ref='paid-invoice'", Integer.class));
        assertEquals(105, db.queryForObject("SELECT SUM(original) FROM p0_credit_batch WHERE membership_period_ref='paid-invoice'", Integer.class));
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> db.update("UPDATE membership_period SET plan_code='premium' WHERE invoice_ref='paid-invoice'"));
        assertTrue(periods.funding().installed());
        assertTrue(periods.active("owner").isPresent());
        admin.update("""
            INSERT INTO stripe_membership_payment
              (merchant,environment,payment_intent_id,charge_id,customer_id,invoice_ref,owner_id,
               refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence)
            VALUES ('merchant','sandbox','pi_fixture','ch_fixture','customer','paid-invoice','owner',990,0,'LOST',TRUE,FALSE,'{}')
            """);
        assertTrue(periods.active("owner").isEmpty());
        assertThrows(IllegalStateException.class, () -> periods.supplement("owner", period.invoice(),
                com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.TOPUP, "unfunded", 1));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> db.queryForList("SELECT financial_evidence FROM stripe_membership_payment"));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> db.update("UPDATE stripe_membership_payment SET unfunded=FALSE"));
    }
}
