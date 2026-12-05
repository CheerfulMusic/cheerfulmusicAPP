package com.qingfeng.music.server.operations;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class MembershipFinanceControllerTest {
    @Test void financeListAndAppendOnlyReviewEnforcePermissionVersionAndConcurrentUniqueness() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        db.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(120) PRIMARY KEY, owner_id VARCHAR(36), price_minor BIGINT, currency CHAR(3), UNIQUE(invoice_ref,owner_id))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V75__stripe_membership_payment.sql")).execute(source);
        db.update("INSERT INTO creator VALUES ('a')");
        String invoice = "acct_member:sandbox:in_paid";
        db.update("INSERT INTO membership_period VALUES(?,'a',990,'USD')",invoice);
        db.update("""
                INSERT INTO stripe_membership_payment(merchant,environment,payment_intent_id,charge_id,customer_id,
                    invoice_ref,owner_id,refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence,revision)
                VALUES('acct_member','sandbox','pi_paid','ch_paid','cus_member',?,'a',200,50,'under_review',FALSE,TRUE,?,7)
                """,invoice,"{\"disputes\":{\"du_known\":\"under_review:300\"}}");
        var staff = mock(OpsStaff.class);
        var viewer = mock(Authentication.class);
        var first = mock(Authentication.class);
        var second = mock(Authentication.class);
        when(staff.require(viewer)).thenReturn(profile("viewer", false));
        when(staff.require(first)).thenReturn(profile("first", true));
        when(staff.require(second)).thenReturn(profile("second", true));
        var controller = new MembershipFinanceController(staff, db, new TransactionTemplate(new JdbcTransactionManager(source)));
        var recovery=mock(com.qingfeng.music.server.payment.MembershipRecoveryService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"recovery",recovery);
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.recovery(viewer,"INBOX",0)).getStatusCode().value());
        var recoverBody=new MembershipFinanceController.RecoveryRequest("INBOX","evt_original",8,"invoice.paid","a".repeat(64),null,"核实渠道原始账单后重新处理此回调");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.recover(viewer,recoverBody)).getStatusCode().value());
        verifyNoInteractions(recovery);
        controller.recover(first,recoverBody);
        verify(recovery).recover("INBOX","evt_original",8,"invoice.paid","a".repeat(64),null,"first",recoverBody.note());
        assertEquals(403,assertThrows(ResponseStatusException.class,() -> controller.list(viewer,0,false)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,() -> controller.review(viewer,invoice,
                new MembershipFinanceController.RecordReview(7L,"Cannot create an audit record."))).getStatusCode().value());
        var row = controller.list(first,0,false).items().get(0);
        assertEquals(200,row.refundMinor());
        assertEquals(50,row.refundReviewMinor());
        assertEquals(300,row.disputes().get(0).amountMinor());
        assertEquals(409,assertThrows(ResponseStatusException.class,() -> controller.review(first,invoice,
                new MembershipFinanceController.RecordReview(6L,"An older financial state."))).getStatusCode().value());
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        String note = "Verified refund and original invoice.";
        try {
            var a = workers.submit(review(controller,first,start,invoice,note));
            var b = workers.submit(review(controller,second,start,invoice,note));
            start.countDown();
            assertEquals(java.util.Set.of(204,409), java.util.Set.of(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS)));
        } finally { workers.shutdownNow(); }
        assertTrue(controller.list(first,0,false).items().isEmpty());
        var entry = controller.list(first,0,true).items().get(0).latestReview();
        assertEquals(note,entry.note());
        controller.review("first".equals(entry.employee())?first:second,invoice,new MembershipFinanceController.RecordReview(7L,note));
        assertEquals(1,controller.history(first,invoice).size());
        assertEquals(200,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment", Long.class));
        db.update("UPDATE stripe_membership_payment SET revision=8 WHERE invoice_ref=?",invoice);
        assertEquals(8,controller.list(first,0,false).items().get(0).revision());
        db.update("UPDATE stripe_membership_payment SET review_required=FALSE,revision=9 WHERE invoice_ref=?",invoice);
        assertTrue(controller.list(first,0,false).items().isEmpty());
        assertEquals(entry,controller.list(first,0,true).items().get(0).latestReview());
    }

    private static Callable<Integer> review(MembershipFinanceController controller, Authentication auth,
                                            CountDownLatch start, String invoice, String note) {
        return () -> {
            start.await(5,TimeUnit.SECONDS);
            try {
                controller.review(auth,invoice,new MembershipFinanceController.RecordReview(7L,note));
                return 204;
            } catch (ResponseStatusException error) {
                return error.getStatusCode().value();
            }
        };
    }

    private static OpsStaff.Profile profile(String id, boolean finance) {
        return new OpsStaff.Profile(id,id,false,false,true,false,true,false,false,finance,false,false,false,false);
    }
}
