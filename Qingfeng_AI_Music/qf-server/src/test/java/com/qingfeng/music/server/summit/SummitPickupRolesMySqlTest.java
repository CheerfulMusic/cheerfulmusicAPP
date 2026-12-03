package com.qingfeng.music.server.summit;

import com.qingfeng.music.common.exception.DomainException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Real API A/B and worker grants, independent connections and the deployed role boundary. */
@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitPickupRolesMySqlTest extends SummitRewardsMySqlTest {
    private static final Clock NOW=Clock.fixed(Instant.parse("2026-12-09T16:00:00Z"),ZoneOffset.UTC);
    private record Account(String name, JdbcTemplate jdbc) {}

    @Test void apiCanRotateInspectAndRedeemWithoutInventoryWritePrivileges() {
        withRoles((apiA,apiB,worker)->{
            var song=song("restricted-pickup",true,"SUCCEEDED","GENERATED");
            service(worker.jdbc()).musicCompleted(song.task());
            var denied=assertThrows(DataAccessException.class,()->apiA.jdbc().queryForObject(
                "SELECT voucher_capacity,issued FROM summit_reward_campaign WHERE id='new-york-2026' FOR UPDATE",Integer.class));
            assertEquals(1142,((SQLException)denied.getMostSpecificCause()).getErrorCode());
            assertThrows(DataAccessException.class,()->apiA.jdbc().update("UPDATE summit_reward_campaign SET issued=issued"));
            assertThrows(DataAccessException.class,()->worker.jdbc().update("UPDATE summit_reward SET seen_at=CURRENT_TIMESTAMP"));
            var a=service(apiA.jdbc());var b=service(apiB.jdbc());
            var first=a.issueCode(song.owner());var second=b.issueCode(song.owner());
            domain("SUMMIT_CODE_INVALID",()->a.inspect("staff",first.code()));
            var reward=a.inspect("staff",second.code());
            String request=UUID.randomUUID().toString();
            assertEquals("CLAIMED",b.redeem("staff",reward.id(),second.code(),request).state());
            assertEquals("CLAIMED",a.redeem("staff",reward.id(),second.code(),request).state());
            domain("SUMMIT_REWARD_CLAIMED",()->a.issueCode(song.owner()));
            assertEquals(1,a.overview().claimed());
            assertEquals(1,db.queryForObject("SELECT issued FROM summit_reward_campaign",Integer.class));
        });
    }

    @Test void twoApiAccountsCannotRedeemTheSameRewardTwice() {
        withRoles((apiA,apiB,worker)->{
            var song=song("parallel-pickup",true,"SUCCEEDED","GENERATED");service(worker.jdbc()).musicCompleted(song.task());
            var a=service(apiA.jdbc());var b=service(apiB.jdbc());var code=a.issueCode(song.owner());
            String reward=a.status(song.owner(),null).id(),requestA=UUID.randomUUID().toString(),requestB=UUID.randomUUID().toString();
            var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
            try {
                var one=pool.submit(()->claim(a,start,"staff-a",reward,code.code(),requestA));
                var two=pool.submit(()->claim(b,start,"staff-b",reward,code.code(),requestB));
                start.countDown();
                assertNotEquals(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS));
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM summit_reward WHERE claimed_at IS NOT NULL",Integer.class));
            } finally {pool.shutdownNow();}
        });
    }

    @Test void firstConcurrentStaffBudgetIsCreatedOnceAndStopsAtSixtyIncludingInvalidCodes() {
        withRoles((apiA,apiB,worker)->{
            var a=service(apiA.jdbc());var b=service(apiB.jdbc());
            var calls=new ArrayList<Callable<String>>();
            for(int i=0;i<80;i++) {
                var service=i%2==0?a:b;
                calls.add(()->{try {service.inspect("same-staff","bad");throw new AssertionError("invalid code accepted");}
                    catch(DomainException failure){return failure.code();}});
            }
            var pool=Executors.newFixedThreadPool(12);
            try {
                var codes=new ArrayList<String>();for(var future:pool.invokeAll(calls))codes.add(future.get(15,TimeUnit.SECONDS));
                assertEquals(60,codes.stream().filter("SUMMIT_CODE_INVALID"::equals).count());
                assertEquals(20,codes.stream().filter("SUMMIT_REWARD_RATE_LIMITED"::equals).count());
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM summit_reward_staff_limit WHERE staff_id='same-staff'",Integer.class));
                assertEquals(60,db.queryForObject("SELECT attempts FROM summit_reward_staff_limit WHERE staff_id='same-staff'",Integer.class));
            } finally {pool.shutdownNow();}
        });
    }

    @Test void oneRequestIdAcrossTwoRewardsHasOneWinnerAndAReadableConflict() {
        withRoles((apiA,apiB,worker)->{
            var first=song("request-one",true,"SUCCEEDED","GENERATED");var second=song("request-two",true,"SUCCEEDED","GENERATED");
            var awards=service(worker.jdbc());awards.musicCompleted(first.task());awards.musicCompleted(second.task());
            var a=service(apiA.jdbc());var b=service(apiB.jdbc());var codeA=a.issueCode(first.owner());var codeB=b.issueCode(second.owner());
            String rewardA=a.status(first.owner(),null).id(),rewardB=b.status(second.owner(),null).id(),request=UUID.randomUUID().toString();
            var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
            try {
                var one=pool.submit(()->requestClaim(a,start,"staff-a",rewardA,codeA.code(),request));
                var two=pool.submit(()->requestClaim(b,start,"staff-b",rewardB,codeB.code(),request));
                start.countDown();assertNotEquals(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS));
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM summit_reward WHERE claimed_at IS NOT NULL",Integer.class));
                assertEquals(2,db.queryForObject("SELECT issued FROM summit_reward_campaign",Integer.class));
            } finally {pool.shutdownNow();}
        });
    }

    @Test void anotherRewardCodeCollisionRetriesWithoutDiscardingTheEntitlement() {
        withRoles((apiA,apiB,worker)->{
            var song=song("code-collision",true,"SUCCEEDED","GENERATED");service(worker.jdbc()).musicCompleted(song.task());
            var inserts=new AtomicInteger();
            var connection=new JdbcTemplate(apiA.jdbc().getDataSource()) {
                @Override public int update(String sql,Object... args) {
                    if(sql.startsWith("INSERT INTO summit_reward_code") && inserts.getAndIncrement()==0)
                        throw new DuplicateKeyException("isolated concurrent token collision");
                    return super.update(sql,args);
                }
            };
            var a=service(connection);var code=a.issueCode(song.owner());
            assertEquals("AWARDED",service(apiB.jdbc()).inspect("staff",code.code()).state());
            assertEquals(2,inserts.get());
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM summit_reward_code",Integer.class));
            assertEquals(1,db.queryForObject("SELECT issued FROM summit_reward_campaign",Integer.class));
        });
    }

    @Test void aRequestWaitingAcrossTheMinuteBoundaryCannotRollBackTheSharedBudget() {
        withRoles((apiA,apiB,worker)->{
            Instant before=NOW.instant();
            var time=new java.util.concurrent.atomic.AtomicReference<>(before);
            Clock moving=new Clock() {
                @Override public java.time.ZoneId getZone() {return ZoneOffset.UTC;}
                @Override public Clock withZone(java.time.ZoneId zone) {return this;}
                @Override public Instant instant() {return time.get();}
            };
            var a=service(apiA.jdbc(),moving);
            long nextMinute=before.getEpochSecond()/60+1;
            db.update("INSERT INTO summit_reward_staff_limit(staff_id,window_start,attempts) VALUES('waiting-staff',?,60)",nextMinute);
            var pool=Executors.newSingleThreadExecutor();
            try(var lock=db.getDataSource().getConnection()) {
                lock.setAutoCommit(false);
                try(var statement=lock.prepareStatement("SELECT staff_id FROM summit_reward_staff_limit WHERE staff_id='waiting-staff' FOR UPDATE")) {
                    statement.executeQuery().close();
                }
                var waiting=pool.submit(()->{
                    try {a.inspect("waiting-staff","bad");throw new AssertionError("invalid code accepted");}
                    catch(DomainException failure){return failure.code();}
                });
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                boolean blocked=false;
                while(System.nanoTime()<deadline) {
                    blocked=db.queryForObject("""
                        SELECT COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.threads t
                        ON t.THREAD_ID=w.REQUESTING_THREAD_ID WHERE t.PROCESSLIST_USER=?
                        """,Long.class,apiA.name())>0;
                    if(blocked)break;
                    Thread.sleep(10);
                }
                assertTrue(blocked,"API must actually wait for its own staff-budget row");
                time.set(before.plusSeconds(60));
                lock.commit();
                assertEquals("SUMMIT_REWARD_RATE_LIMITED",waiting.get(10,TimeUnit.SECONDS));
            } finally {pool.shutdownNow();}
            // A slower API clock also cannot reopen a previous minute's budget.
            domain("SUMMIT_REWARD_RATE_LIMITED",()->service(apiB.jdbc(),Clock.fixed(before,ZoneOffset.UTC)).inspect("waiting-staff","bad"));
            assertEquals(nextMinute,db.queryForObject("SELECT window_start FROM summit_reward_staff_limit WHERE staff_id='waiting-staff'",Long.class));
            assertEquals(60,db.queryForObject("SELECT attempts FROM summit_reward_staff_limit WHERE staff_id='waiting-staff'",Integer.class));
        });
    }

    private SummitRewards service(JdbcTemplate jdbc) {
        return service(jdbc,NOW);
    }
    private SummitRewards service(JdbcTemplate jdbc,Clock clock) {
        return new SummitRewards(jdbc,new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())),clock,true,
            "2026-12-09T00:00:00","2026-12-10T00:00:00","2026-12-11T00:00:00");
    }
    private boolean claim(SummitRewards service,CountDownLatch start,String staff,String reward,String code,String request) throws Exception {
        start.await();try {service.redeem(staff,reward,code,request);return true;}
        catch(DomainException failure){assertEquals("SUMMIT_REWARD_CLAIMED",failure.code());return false;}
    }
    private boolean requestClaim(SummitRewards service,CountDownLatch start,String staff,String reward,String code,String request) throws Exception {
        start.await();try {service.redeem(staff,reward,code,request);return true;}
        catch(DomainException failure){assertEquals("SUMMIT_REQUEST_CONFLICT",failure.code());return false;}
    }
    private static void domain(String expected,Runnable call) {assertEquals(expected,assertThrows(DomainException.class,call::run).code());}
    @FunctionalInterface private interface Check {void run(Account apiA,Account apiB,Account worker) throws Exception;}
    private void withRoles(Check check) {
        var accounts=new ArrayList<Account>();
        try {
            accounts.add(account("api_a",false));accounts.add(account("api_b",false));accounts.add(account("worker",true));
            check.run(accounts.get(0),accounts.get(1),accounts.get(2));
        } catch(RuntimeException failure){throw failure;}
        catch(Exception failure){throw new AssertionError(failure);}
        finally {for(var account:accounts)db.execute("DROP USER IF EXISTS '"+account.name()+"'@'127.0.0.1'");}
    }
    private Account account(String role,boolean worker) {
        String name="pickup_"+role+"_"+UUID.randomUUID().toString().replace("-","").substring(0,12);
        String schema=db.queryForObject("SELECT DATABASE()",String.class),grantee=" TO '"+name+"'@'127.0.0.1'";
        db.execute("CREATE USER '"+name+"'@'127.0.0.1' IDENTIFIED BY 'isolated-only'");
        for(String table:List.of("summit_reward_campaign","summit_reward","generation_task","media_asset","music_work","summit_work","summit_participant"))
            db.execute("GRANT SELECT ON "+schema+"."+table+grantee);
        if(worker) {
            db.execute("GRANT UPDATE (issued) ON "+schema+".summit_reward_campaign"+grantee);
            db.execute("GRANT INSERT (id,creator_id,work_id,task_id,song_title,serial_no,awarded_at) ON "+schema+".summit_reward"+grantee);
        } else {
            db.execute("GRANT UPDATE (seen_at,claimed_at,claimed_by,claim_request,code_hash,code_expires_at) ON "+schema+".summit_reward"+grantee);
            db.execute("GRANT SELECT,INSERT ON "+schema+".summit_reward_code"+grantee);
            db.execute("GRANT SELECT,INSERT,UPDATE (window_start,attempts) ON "+schema+".summit_reward_staff_limit"+grantee);
        }
        var source=(DriverManagerDataSource)db.getDataSource();
        return new Account(name,new JdbcTemplate(new DriverManagerDataSource(source.getUrl(),name,"isolated-only")));
    }
}
