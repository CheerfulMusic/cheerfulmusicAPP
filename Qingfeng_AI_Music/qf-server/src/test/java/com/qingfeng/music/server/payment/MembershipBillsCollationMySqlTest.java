package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Disposable, identity-checked MySQL only. No main-db tunnel or real financial records. */
@EnabledIfEnvironmentVariable(named="QF_BILLS_COLLATION_MYSQL_URL",matches=".+")
class MembershipBillsCollationMySqlTest {
    @Test void mixedOldAndNewCollationsPreserveOwnersFiltersAndFinancialStates() throws Exception {
        String url=System.getenv("QF_BILLS_COLLATION_MYSQL_URL");
        assertEquals("jdbc:mysql://127.0.0.1:23316/qf_bills_collation_test?allowPublicKeyRetrieval=true&useSSL=false",url);
        var db=new JdbcTemplate(new DriverManagerDataSource(url,"root",""));
        assertEquals(System.getenv("QF_BILLS_COLLATION_MYSQL_UUID"),db.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals(Path.of(System.getenv("QF_BILLS_COLLATION_MYSQL_DATADIR")).toRealPath(),Path.of(db.queryForObject("SELECT @@datadir",String.class)).toRealPath());
        String old=" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci",fresh=" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        db.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(120),owner_id VARCHAR(36),subscription_ref VARCHAR(160),plan_code VARCHAR(32),price_minor BIGINT,monthly_credits BIGINT,currency VARCHAR(3),starts_at TIMESTAMP,ends_at TIMESTAMP)"+old);
        db.execute("CREATE TABLE stripe_membership_payment(invoice_ref VARCHAR(120),owner_id VARCHAR(36),review_required BOOLEAN,unfunded BOOLEAN,refund_minor BIGINT)"+old);
        db.execute("CREATE TABLE paypal_membership_payment(invoice_ref VARCHAR(120),owner_id VARCHAR(36),unfunded BOOLEAN)"+fresh);
        db.execute("CREATE TABLE wechat_payment_quote(id VARCHAR(36),period_ref VARCHAR(120),owner_id VARCHAR(36),kind VARCHAR(16),unfunded BOOLEAN,review_required BOOLEAN,refund_minor BIGINT,plan_code VARCHAR(32),cny_minor BIGINT,credits BIGINT,starts_at TIMESTAMP,ends_at TIMESTAMP,created_at TIMESTAMP,order_id VARCHAR(36))"+fresh);
        db.execute("CREATE TABLE payment_order(id VARCHAR(36),status VARCHAR(24))"+fresh);
        db.execute("CREATE TABLE stripe_membership_checkout(id VARCHAR(36),owner_id VARCHAR(36),plan_code VARCHAR(32),price_minor BIGINT,monthly_credits BIGINT,created_at TIMESTAMP,status VARCHAR(24),merchant VARCHAR(80),environment VARCHAR(16),subscription_id VARCHAR(128))"+old);
        db.execute("CREATE TABLE paypal_membership_checkout(id VARCHAR(36),owner_id VARCHAR(36),plan_code VARCHAR(32),price_minor BIGINT,monthly_credits BIGINT,created_at TIMESTAMP,state VARCHAR(24),merchant VARCHAR(80),environment VARCHAR(16),subscription_id VARCHAR(128))"+fresh);
        db.execute("CREATE TABLE stripe_membership_invoice(invoice_id VARCHAR(128),owner_id VARCHAR(36),plan_code VARCHAR(32),amount_minor BIGINT,monthly_credits BIGINT,currency VARCHAR(3),starts_at TIMESTAMP,ends_at TIMESTAMP,provider_created_at TIMESTAMP,state VARCHAR(24),merchant VARCHAR(80),environment VARCHAR(16),subscription_id VARCHAR(128))"+fresh);
        db.execute("CREATE TABLE stripe_membership_upgrade(id VARCHAR(36),owner_id VARCHAR(36),to_plan VARCHAR(32),total_minor BIGINT,to_minor BIGINT,from_minor BIGINT,to_credits BIGINT,from_credits BIGINT,starts_at TIMESTAMP,ends_at TIMESTAMP,created_at TIMESTAMP,state VARCHAR(24),financial_evidence LONGTEXT,review_required BOOLEAN,unfunded BOOLEAN)"+old);
        db.execute("INSERT INTO membership_period VALUES('acct:live:paid','a','acct:live:sub1','basic',990,100,'USD',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL 1 MONTH),('other','b','other','premium',4990,700,'USD',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL 1 MONTH)");
        db.execute("INSERT INTO stripe_membership_payment VALUES('acct:live:paid','a',FALSE,FALSE,10)");
        db.execute("INSERT INTO stripe_membership_checkout VALUES('stripe-pending','a','basic',990,100,CURRENT_TIMESTAMP,'open','acct','live',NULL)");
        db.execute("INSERT INTO paypal_membership_checkout VALUES('paypal-pending','a','basic',990,100,CURRENT_TIMESTAMP,'APPROVAL_PENDING','merchant','live',NULL)");
        db.execute("INSERT INTO stripe_membership_invoice VALUES('void','a','basic',990,100,'USD',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL 1 MONTH,CURRENT_TIMESTAMP,'VOID','acct','live','sub2')");
        db.execute("INSERT INTO stripe_membership_upgrade VALUES('upgrade','a','standard',1600,2590,990,300,100,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL 1 MONTH,CURRENT_TIMESTAMP,'PAID',NULL,FALSE,FALSE)");
        db.execute("INSERT INTO payment_order VALUES('wechat-order','PAID')");
        db.execute("INSERT INTO wechat_payment_quote VALUES('wechat-upgrade','period','a','UPGRADE',FALSE,FALSE,0,'standard',11520,200,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL 1 MONTH,CURRENT_TIMESTAMP,'wechat-order')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->db.queryForList("SELECT p.invoice_ref FROM membership_period p JOIN wechat_payment_quote w ON w.period_ref=p.invoice_ref"));
        var controller=new MembershipBillsController(db);var owner=new CreatorPrincipal("a");
        assertEquals(6,controller.list(owner,0,false,"all").items().size());
        assertEquals(5,controller.list(owner,0,true,"all").items().size());
        assertEquals(2,controller.list(owner,0,false,"pending").items().size());
        assertEquals(2,controller.list(owner,0,false,"paid").items().size());
        assertEquals(1,controller.list(owner,0,false,"closed").items().size());
        assertEquals("PARTIAL_REFUND",controller.list(owner,0,false,"refund").items().get(0).state());
        assertTrue(controller.list(owner,1,false,"all").items().isEmpty());
        assertEquals(1,controller.list(new CreatorPrincipal("b"),0,false,"all").items().size());
    }
}
