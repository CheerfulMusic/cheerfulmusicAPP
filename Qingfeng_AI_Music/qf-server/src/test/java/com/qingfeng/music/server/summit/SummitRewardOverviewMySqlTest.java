package com.qingfeng.music.server.summit;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Real production-shaped SELECT grants, only on the explicitly isolated MySQL. */
@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitRewardOverviewMySqlTest {
    @Test void selectOnlyOverviewReadsCommittedTotalsWithoutBlockingAwardOrRedemption() throws Exception {
        String expected=System.getProperty("qf.summit.rewards.mysql-uuid", "");
        assertFalse(expected.isBlank(),"An isolated MySQL UUID is required");
        String address=SummitRewardsMySqlTest.isolatedMysqlAddress();
        String options="?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var admin=new JdbcTemplate(new DriverManagerDataSource(address+options,"root",""));
        assertEquals(expected,admin.queryForObject("SELECT @@server_uuid",String.class));
        assertEquals("8.0.46",admin.queryForObject("SELECT VERSION()",String.class));
        String suffix=UUID.randomUUID().toString().replace("-","");
        String schema="summit_overview_"+suffix,user="sr_"+suffix.substring(0,20);
        admin.execute("CREATE DATABASE "+schema);
        var writerSource=new DriverManagerDataSource(address+schema+options,"root","");
        var writer=new JdbcTemplate(writerSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V66__summit_panda_rewards.sql"),
                new ClassPathResource("db/migration/V74__summit_panda_inventory.sql")).execute(writerSource);
        // The API may read campaign totals, but must not receive campaign UPDATE.
        admin.execute("CREATE USER '"+user+"'@'127.0.0.1' IDENTIFIED BY 'isolated-only'");
        for(String table:new String[]{"summit_reward_campaign","summit_reward"})
            admin.execute("GRANT SELECT ON "+schema+"."+table+" TO '"+user+"'@'127.0.0.1'");
        var readerSource=new DriverManagerDataSource(address+schema+options,user,"isolated-only");
        var reader=new JdbcTemplate(readerSource);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(readerSource));
        var rewards=new SummitRewards(reader,tx,Clock.fixed(Instant.parse("2026-12-09T16:00:00Z"),ZoneOffset.UTC),
                true,"2026-12-09T00:00:00","2026-12-10T00:00:00","2026-12-11T00:00:00");
        // Reproduce the original failure without granting anything to bypass it.
        var denied=assertThrows(DataAccessException.class,()->reader.queryForObject(
                "SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026' FOR UPDATE",Integer.class));
        assertEquals(1142,((SQLException)denied.getMostSpecificCause()).getErrorCode());
        assertThrows(DataAccessException.class,()->reader.update("UPDATE summit_reward_campaign SET issued=issued"));
        totals(rewards.overview(),0,0);
        insert(writer,"pending",1,false);
        insert(writer,"claimed",2,true);
        insert(writer,"sold-out",null,false);
        writer.update("UPDATE summit_reward_campaign SET issued=2");
        totals(rewards.overview(),2,1);

        var writerTx=new TransactionTemplate(new DataSourceTransactionManager(writerSource));
        var executor=Executors.newFixedThreadPool(2);
        var staged=new CountDownLatch(1);var commit=new CountDownLatch(1);
        var writing=executor.submit(()->writerTx.executeWithoutResult(status->{
            writer.queryForObject("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026' FOR UPDATE",Integer.class);
            insert(writer,"uncommitted-award",3,false);
            writer.update("UPDATE summit_reward_campaign SET issued=3");
            writer.update("UPDATE summit_reward SET claimed_at=CURRENT_TIMESTAMP(6),claimed_by='staff',claim_request='claim-pending' WHERE id='pending'");
            staged.countDown();
            try {if(!commit.await(15,TimeUnit.SECONDS))throw new IllegalStateException("Timed out waiting for reader");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
        }));
        try {
            assertTrue(staged.await(10,TimeUnit.SECONDS));
            // A held writer lock and uncommitted reward changes cannot block or leak into overview.
            totals(executor.submit(rewards::overview).get(5,TimeUnit.SECONDS),2,1);
            commit.countDown();writing.get(10,TimeUnit.SECONDS);
            totals(rewards.overview(),3,2);
            assertThrows(IllegalStateException.class,()->writerTx.executeWithoutResult(status->{
                insert(writer,"rolled-back",4,false);
                writer.update("UPDATE summit_reward_campaign SET issued=4");
                throw new IllegalStateException("rollback");
            }));
            totals(rewards.overview(),3,2);
        } finally {
            commit.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(15,TimeUnit.SECONDS));
        }
    }

    private static void insert(JdbcTemplate db,String id,Integer serial,boolean claimed) {
        db.update("INSERT INTO summit_reward(id,creator_id,work_id,task_id,song_title,serial_no,awarded_at,claimed_at,claimed_by,claim_request) VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(6),?,?,?)",
                id,id,"work-"+id,"task-"+id,"song-"+id,serial,
                claimed?Timestamp.from(Instant.parse("2026-12-09T15:00:00Z")):null,claimed?"staff":null,claimed?"request-"+id:null);
    }

    private static void totals(SummitRewards.Overview value,int issued,int claimed) {
        assertEquals(110,value.capacity());assertEquals(issued,value.issued());assertEquals(claimed,value.claimed());
        assertEquals(issued-claimed,value.pending());assertEquals(110-issued,value.remaining());
        assertEquals(issued,value.rewards().size());
    }
}
