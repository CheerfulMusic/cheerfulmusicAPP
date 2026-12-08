package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.MembershipPaymentFunding;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** SQL and FOR SHARE proof on a disposable MySQL instance, with SELECT-only finance grants. */
@EnabledIfEnvironmentVariable(named="QF_KIE_FIRST_MYSQL_TEST_PORT",matches="57[0-9]{3}")
class WechatRefundCalendarMySqlTest {
    @Test void confirmedFullRefundReleasesOnlyItsBoundPaidPeriodWithReadOnlyGrants() {
        String base="jdbc:mysql://127.0.0.1:"+System.getenv("QF_KIE_FIRST_MYSQL_TEST_PORT")+"/";
        String options="?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC";
        var server=new JdbcTemplate(new DriverManagerDataSource(base+options,"root",""));
        String expected=System.getenv("QF_KIE_FIRST_MYSQL_TEST_UUID");
        assertNotNull(expected);assertNotEquals("32d266cb-ee34-11f1-8307-00163e0e799a",expected);
        assertEquals(expected,server.queryForObject("SELECT @@server_uuid",String.class));
        String suffix=UUID.randomUUID().toString().replace("-","");
        String schema="qf_refund_calendar_"+suffix,user="qfr_"+suffix.substring(0,16),password=UUID.randomUUID().toString();
        server.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4");
        try {
            var admin=new JdbcTemplate(new DriverManagerDataSource(base+schema+options,"root",""));
            admin.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(120) PRIMARY KEY,owner_id VARCHAR(36),currency CHAR(3),price_minor BIGINT,ends_at TIMESTAMP(6))");
            admin.execute("CREATE TABLE wechat_payment_quote(id VARCHAR(36) PRIMARY KEY,period_ref VARCHAR(120),owner_id VARCHAR(36),kind VARCHAR(16),unfunded BOOLEAN,cny_minor BIGINT,refund_minor BIGINT,order_id VARCHAR(36))");
            admin.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),status VARCHAR(24),currency CHAR(3),amount DECIMAL(18,2))");
            admin.execute("INSERT INTO membership_period VALUES('original','a','CNY',7128,CURRENT_TIMESTAMP(6)+INTERVAL 1 MONTH)");
            admin.execute("INSERT INTO wechat_payment_quote VALUES('quote','original','a','MONTH',TRUE,7128,7128,'order')");
            admin.execute("INSERT INTO payment_order VALUES('order','a','PAID','CNY',71.28)");
            server.execute("CREATE USER '"+user+"'@'127.0.0.1' IDENTIFIED BY '"+password+"'");
            server.execute("GRANT SELECT ON "+schema+".* TO '"+user+"'@'127.0.0.1'");
            var db=new JdbcTemplate(new DriverManagerDataSource(base+schema+options,user,password));
            var funding=new MembershipPaymentFunding(db);
            var tx=new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
            String query="SELECT p.invoice_ref FROM membership_period p WHERE p.owner_id='a'"+funding.calendarPeriodFilter(" FOR SHARE")+" FOR SHARE";
            assertTrue(tx.execute(t->db.queryForList(query)).isEmpty());
            for(String change:new String[]{"refund_minor=200","unfunded=FALSE","kind='UPGRADE'","owner_id='b'"}) {
                admin.execute("UPDATE wechat_payment_quote SET "+change);
                assertEquals(1,tx.execute(t->db.queryForList(query)).size());
                admin.execute("UPDATE wechat_payment_quote SET refund_minor=7128,unfunded=TRUE,kind='MONTH',owner_id='a'");
            }
            admin.execute("UPDATE payment_order SET status='PENDING'");
            assertEquals(1,tx.execute(t->db.queryForList(query)).size());
            assertEquals(1,admin.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        } finally {
            server.execute("DROP USER IF EXISTS '"+user+"'@'127.0.0.1'");
            server.execute("DROP DATABASE "+schema);
        }
    }
}
