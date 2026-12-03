package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.server.download.MusicMembershipAccess;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static com.qingfeng.music.server.operations.UserEntitlementOperations.*;

class UserEntitlementOperationsTest {
    protected JdbcTemplate db;
    protected JdbcFencedCreditsLedger ledger;
    protected TransactionTemplate tx;
    protected UserEntitlementOperations ops;
    protected TestClock clock;
    protected final String owner="11111111-1111-4111-8111-111111111111";
    protected DataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:entitlements_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=30000","sa","");
    }
    @BeforeEach void setup() {
        var ds=source();db=new JdbcTemplate(ds);clock=new TestClock();
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY,created_at TIMESTAMP(6))");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__credits_ledger.sql")).execute(ds);
        db.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY,owner_id VARCHAR(36) NOT NULL,source_type VARCHAR(24),source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))");
        db.execute("CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))");
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");
        db.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");
        db.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V14__google_identity.sql"),
                new ClassPathResource("db/migration/V17__authing_identity.sql"),new ClassPathResource("db/migration/V20__oidc_identity.sql"),
                new ClassPathResource("db/migration/V68__membership_credit_periods.sql"),new ClassPathResource("db/migration/V69__stripe_membership_checkout.sql"),
                new ClassPathResource("db/migration/V71__manual_user_entitlements.sql")).execute(ds);
        tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        ops=new UserEntitlementOperations(db,tx,ledger,true,clock);
        account(owner,"user@example.test");
    }
    protected void account(String id,String email) {
        db.update("INSERT INTO creator VALUES(?,CURRENT_TIMESTAMP(6))",id);
        db.update("INSERT INTO creator_google_identity VALUES(?,?,?,'测试用户',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",id.replace("-","")+"a".repeat(32),id,email);
    }
    protected Input credits(long amount){return new Input(Kind.CREDITS,amount,null,0,Reason.COMPENSATION,"客服补发核对");}
    protected Input member(String plan,int days){return new Input(Kind.MEMBERSHIP,0,plan,days,Reason.OPERATIONS,"赠送会员时长");}
    protected Operation grant(Input input) {
        var preview=ops.preview(owner,input);
        return ops.grant("staff","测试管理员",owner,preview.requestId(),input,preview.stateKey());
    }
    protected void subscription(boolean stopping,String state) {
        db.update("INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,price_id,monthly_credits,price_minor,subscription_id,status,cancel_at_end) VALUES(?,?,?,'fixture','test','basic','price_fixture',100,990,?,?,?)",
                UUID.randomUUID().toString(),owner,owner,state.equals("creating")?null:"sub_fixture",state,stopping);
    }

    @Test void searchFindsRealAccountsAndDoesNotListEveryUserByDefault() {
        assertTrue(ops.search("",0).items().isEmpty());
        assertEquals(owner,ops.search("USER@example.test",0).items().get(0).id());
        assertEquals(owner,ops.search(owner,0).items().get(0).id());
        assertTrue(ops.search("unknown",0).items().isEmpty());
        assertThrows(ResponseStatusException.class,()->ops.detail("missing"));
    }
    @Test void creditsArePermanentTrackedAndReplayDoesNotGrantTwiceEvenAfterSpending() {
        var preview=ops.preview(owner,credits(100));
        assertEquals(100,preview.balanceAfter());
        var receipt=ops.grant("staff","测试管理员",owner,preview.requestId(),preview.input(),preview.stateKey());
        assertEquals(100,receipt.balanceAfter());assertNull(receipt.endsAt());
        assertEquals("MANUAL",db.queryForObject("SELECT source_type FROM p0_credit_batch",String.class));
        assertNull(db.queryForObject("SELECT membership_period_ref FROM p0_credit_batch",String.class));
        ledger.debit(owner,20,"use-credits");
        var replay=ops.grant("staff","测试管理员",owner,preview.requestId(),preview.input(),preview.stateKey());
        assertEquals(receipt,replay);assertEquals(80,ops.detail(owner).balance());
        clock.now=clock.now.plus(400,ChronoUnit.DAYS);
        assertEquals(80,ops.detail(owner).balance());
        assertEquals(1,ops.history(owner,0).items().size());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_gift",Integer.class));
        assertThrows(ResponseStatusException.class,()->ops.grant("staff","测试管理员",owner,preview.requestId(),credits(200),preview.stateKey()));
    }
    @Test void membershipOnlyGrantsTimeAndSamePlanExtendsWithoutOverwritingHistory() {
        grant(credits(20));
        var first=grant(member("basic",7));
        assertEquals(clock.now,first.startsAt());assertEquals(clock.now.plus(7,ChronoUnit.DAYS),first.endsAt());
        var second=grant(member("basic",30));
        assertEquals(first.endsAt(),second.startsAt());assertEquals(clock.now.plus(37,ChronoUnit.DAYS),second.endsAt());
        assertEquals(20,ops.detail(owner).balance());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_gift",Integer.class));
        assertEquals(second.endsAt(),new MusicMembershipAccess(db,true).paidUntil(owner));
        assertThrows(ResponseStatusException.class,()->ops.preview(owner,member("premium",30)));
        assertEquals(3,ops.history(owner,0).items().size());
        var gifts=new JdbcMembershipGifts(db);
        assertNull(gifts.effectiveUntil(owner,second.endsAt(),null));
    }
    @Test void automaticRenewalAndPendingCheckoutBlockGiftsButNeverBlockCreditCompensation() {
        subscription(false,"active");
        assertTrue(ops.detail(owner).billing().autoRenew());
        assertThrows(ResponseStatusException.class,()->ops.preview(owner,member("basic",30)));
        grant(credits(50));assertEquals(50,ledger.balance(owner));
        db.update("UPDATE stripe_membership_checkout SET cancel_at_end=TRUE");
        ledger.membershipPeriods().open(owner,new MembershipCreditPeriods.Period("invoice","sub_fixture","basic",clock.now.minusSeconds(10),clock.now.plus(5,ChronoUnit.DAYS),100,990,"USD"));
        var gift=grant(member("basic",7));
        assertEquals(clock.now.plus(5,ChronoUnit.DAYS),gift.startsAt());
        assertEquals(150,ledger.balance(owner));
        assertEquals(gift.endsAt(),new MusicMembershipAccess(db,true).paidUntil(owner));
        db.update("UPDATE stripe_membership_checkout SET subscription_id=NULL,status='creating',cancel_at_end=FALSE");
        assertTrue(ops.detail(owner).billing().pending());
        assertThrows(ResponseStatusException.class,()->ops.preview(owner,member("basic",7)));
    }
    @Test void aStaleConfirmationCannotApplyAnUnexpectedChange() {
        var preview=ops.preview(owner,credits(100));
        grant(credits(10));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ops.grant("staff","name",owner,preview.requestId(),preview.input(),preview.stateKey())).getStatusCode().value());
        assertEquals(10,ledger.balance(owner));
        var gift=ops.preview(owner,member("basic",30));
        subscription(false,"active");
        assertThrows(ResponseStatusException.class,()->ops.grant("staff","name",owner,gift.requestId(),gift.input(),gift.stateKey()));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_gift",Integer.class));
    }
    @Test void concurrentRetriesProduceOneCreditAndOneAuditReceipt() throws Exception {
        var preview=ops.preview(owner,credits(100));
        var pool=Executors.newFixedThreadPool(8);
        try {
            var tasks=new ArrayList<Callable<Operation>>();
            for(int n=0;n<16;n++)tasks.add(()->ops.grant("staff","name",owner,preview.requestId(),preview.input(),preview.stateKey()));
            for(var future:pool.invokeAll(tasks))assertEquals(100,future.get(15,TimeUnit.SECONDS).balanceAfter());
            assertEquals(100,ledger.balance(owner));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_user_entitlement_operation",Integer.class));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE entry_type='CREDIT'",Integer.class));
        } finally {pool.shutdownNow();}
    }
    @Test void failedAuditInsertRollsBackTheLedgerCredit() {
        db.execute("ALTER TABLE ops_user_entitlement_operation ADD CONSTRAINT isolated_reject CHECK(amount<50)");
        var failure=assertThrows(org.springframework.dao.DataAccessException.class,()->grant(credits(100)));
        assertTrue(failure.getMessage().toLowerCase(Locale.ROOT).contains("isolated_reject"));
        assertEquals(0,ledger.balance(owner));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM credit_ledger",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch",Integer.class));
        assertTrue(ops.history(owner,0).items().isEmpty());
    }
    @Test void anOperationIdCannotBeReusedForAnotherUserOrStaffMember() {
        var original=grant(credits(100));
        String other=UUID.randomUUID().toString();account(other,"other@example.test");
        var preview=ops.preview(other,credits(100));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ops.grant("staff","name",other,
                original.requestId(),preview.input(),preview.stateKey())).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ops.grant("different-staff","name",owner,
                original.requestId(),preview.input(),preview.stateKey())).getStatusCode().value());
        assertEquals(0,ledger.balance(other));assertEquals(100,ledger.balance(owner));
        assertEquals(1,ops.history(null,0).items().size());
    }
    @Test void concurrentDistinctConfirmationsMustRefreshAfterTheFirstGrant() throws Exception {
        var previews=new ArrayList<Preview>();for(int n=0;n<8;n++)previews.add(ops.preview(owner,credits(50)));
        var pool=Executors.newFixedThreadPool(8);
        try {
            var tasks=new ArrayList<Callable<Boolean>>();
            for(var preview:previews)tasks.add(()->{
                try {ops.grant("staff","name",owner,preview.requestId(),preview.input(),preview.stateKey());return true;}
                catch(ResponseStatusException stale){assertEquals(409,stale.getStatusCode().value());return false;}
            });
            int applied=0;for(var future:pool.invokeAll(tasks))if(future.get(15,TimeUnit.SECONDS))applied++;
            assertEquals(1,applied);assertEquals(50,ledger.balance(owner));
            grant(credits(50));assertEquals(100,ledger.balance(owner));
        } finally {pool.shutdownNow();}
    }
    @Test void aCheckoutWinningTheOwnerLockPreventsTheWaitingMembershipGift() throws Exception {
        var preview=ops.preview(owner,member("basic",30));
        var pool=Executors.newSingleThreadExecutor();var started=new CountDownLatch(1);
        final Future<?>[] waiting=new Future<?>[1];
        try {
            tx.executeWithoutResult(status->{
                db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner);
                subscription(false,"creating");
                waiting[0]=pool.submit(()->{started.countDown();ops.grant("staff","name",owner,preview.requestId(),preview.input(),preview.stateKey());});
                try {assertTrue(started.await(5,TimeUnit.SECONDS));}
                catch(InterruptedException e){throw new IllegalStateException(e);}
                assertThrows(TimeoutException.class,()->waiting[0].get(200,TimeUnit.MILLISECONDS));
            });
            var error=assertThrows(ExecutionException.class,()->waiting[0].get(10,TimeUnit.SECONDS));
            assertInstanceOf(ResponseStatusException.class,error.getCause());
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_gift",Integer.class));
            assertTrue(ops.history(owner,0).items().isEmpty());
        } finally {pool.shutdownNow();}
    }
    @Test void aFailedMembershipInsertAlsoRollsBackItsAuditReceipt() {
        db.execute("ALTER TABLE membership_gift ADD CONSTRAINT isolated_reject_plan CHECK(plan_code<>'premium')");
        var failure=assertThrows(org.springframework.dao.DataAccessException.class,()->grant(member("premium",30)));
        assertTrue(failure.getMessage().toLowerCase(Locale.ROOT).contains("isolated_reject_plan"));
        assertTrue(ops.history(owner,0).items().isEmpty());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_gift",Integer.class));
        assertEquals(0,ledger.balance(owner));
    }
    @Test void validationRejectsInvalidInputsAndAnUnboundVisitor() {
        for(var input:List.of(credits(0),credits(-1),member("unknown",30),member("basic",0),
                new Input(Kind.CREDITS,5,null,0,Reason.OTHER," "),new Input(Kind.MEMBERSHIP,50,"basic",30,Reason.OTHER,"wrong")))
            assertThrows(ResponseStatusException.class,()->ops.preview(owner,input));
        String visitor=UUID.randomUUID().toString();db.update("INSERT INTO creator VALUES(?,CURRENT_TIMESTAMP(6))",visitor);
        assertThrows(ResponseStatusException.class,()->ops.preview(visitor,credits(5)));
        assertThrows(ResponseStatusException.class,()->new UserEntitlementOperations(db,tx,ledger,false,clock).detail(owner));
    }
    protected static class TestClock extends Clock {
        Instant now=Instant.now().truncatedTo(ChronoUnit.SECONDS);
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return now;}
    }
}
