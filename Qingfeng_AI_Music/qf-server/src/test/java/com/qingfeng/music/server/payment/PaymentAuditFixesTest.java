package com.qingfeng.music.server.payment;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.sql.Timestamp;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentAuditFixesTest {
    @Test void latePaidPackRemainsRecordedButCannotBeSpentUntilBaseFundingReturns() {
        var f=new PayPalMembershipsTest();f.setup();f.service.create(f.owner,"basic");f.state="ACTIVE";f.paid=true;
        f.db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP");f.service.reconcileDue();
        var period=f.ledger.membershipPeriods().active("owner").orElseThrow();
        f.db.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),package_id VARCHAR(96),amount DECIMAL(20,2),currency VARCHAR(3),credits BIGINT,topup_period_ref VARCHAR(120),topup_ends_at TIMESTAMP(6),status VARCHAR(24))");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V72__member_pack_cent_carry.sql")).execute(f.db.getDataSource());
        String order=UUID.randomUUID().toString();
        f.db.update("INSERT INTO payment_order VALUES(?,?,'member-pack-v1-1300-r0-USD',13.00,'USD',100,?,?,'PENDING')",order,"owner",period.invoice(),Timestamp.from(period.end()));
        f.db.execute("ALTER TABLE payment_order ADD COLUMN failure_code VARCHAR(160)");
        f.db.update("UPDATE paypal_membership_payment SET unfunded=TRUE WHERE owner_id='owner'");
        f.ledger.membershipPeriods().setStripePaymentUnfunded("owner",period.invoice(),true);
        var packs=new MemberPackOrders(f.db,f.ledger);var row=f.db.queryForMap("SELECT * FROM payment_order WHERE id=?",order);
        packs.credit(row);packs.credit(row);
        assertEquals(0,f.ledger.balance("owner"));
        assertThrows(DomainException.class,()->f.ledger.debit("owner",1,"blocked"));
        assertEquals(1,f.db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE source_type='TOPUP'",Integer.class));
        f.db.update("UPDATE paypal_membership_payment SET unfunded=FALSE WHERE owner_id='owner'");
        f.ledger.membershipPeriods().setStripePaymentUnfunded("owner",period.invoice(),false);
        assertEquals(200,f.ledger.balance("owner"));
        f.ledger.debit("owner",10,"once");f.ledger.debit("owner",10,"once");assertEquals(190,f.ledger.balance("owner"));
        f.ledger.membershipPeriods().setStripePaymentUnfunded("owner",period.invoice(),true);
        assertEquals(0,f.ledger.balance("owner"));
        // Independent pack review/refund holds must survive a subsequent base-payment recovery.
        f.db.update("UPDATE p0_credit_batch SET held=20 WHERE source_type='TOPUP'");
        f.ledger.membershipPeriods().setStripePaymentUnfunded("owner",period.invoice(),false);
        assertEquals(90,f.ledger.balance("owner"));
        assertThrows(DomainException.class,()->f.ledger.debit("owner",91,"still-held"));
    }

    @Test void pausedHttpCheckoutResumesOnlyTheOriginalOwnerPlanAndMethod() throws Exception {
        var f=new MembershipCreditPeriodsTest();f.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(f,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(f,"ledger");
        StripeMemberships service=ReflectionTestUtils.invokeMethod(new StripeMembershipScenario(db,ledger),"service");
        var owner=new CreatorPrincipal("a");
        assertEquals(503,assertThrows(ResponseStatusException.class,()->service.create(owner,"basic","card",false)).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        var original=service.create(owner,"basic","card");
        var payments=mock(StripePaymentService.class);when(payments.membershipSalesAllowed(owner)).thenReturn(false);
        var controller=new StripePaymentController(payments);ReflectionTestUtils.setField(controller,"memberships",service);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(new org.springframework.web.method.support.HandlerMethodArgumentResolver(){
                public boolean supportsParameter(org.springframework.core.MethodParameter p){return p.getParameterType()==CreatorPrincipal.class;}
                public Object resolveArgument(org.springframework.core.MethodParameter p,org.springframework.web.method.support.ModelAndViewContainer m,
                    org.springframework.web.context.request.NativeWebRequest r,org.springframework.web.bind.support.WebDataBinderFactory b){return owner;}
            }).build();
        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/app/stripe/membership/checkout")
            .contentType("application/json").content("{\"plan\":\"basic\",\"paymentMethod\":\"card\"}"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
        assertTrue(response.getResponse().getContentAsString().contains(original.get("checkoutUrl")));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"standard","card",false)).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"basic","apple_pay",false)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->service.create(new CreatorPrincipal("b"),"basic","card",false)).getStatusCode().value());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
    }

    @Test void providerOutageCanRecoverBeyondEightAttemptsWithoutDoubleSettlement() {
        var f=new PaymentInboxScopeTest();f.isolatedFixture();f.accept("outage");
        for(int i=0;i<12;i++){f.due("outage");f.inbox.retry(f.claim(),new StripeCheckoutGateway.StripeRemoteException(503));}
        assertEquals("PENDING",f.state("outage"));f.accept("outage");f.due("outage");
        var delivery=f.claim();f.inbox.completeOwned(delivery,PaymentInboxScopeTest.OWNER,()->f.db.update("UPDATE creator SET balance=balance+10"),"provider-verified");
        f.inbox.completeOwned(delivery,PaymentInboxScopeTest.OWNER,()->fail("Duplicate mutation"),"provider-verified");
        assertEquals(110,f.balance());assertEquals("DONE",f.state("outage"));
    }
    @Test void recoveryDeadlineAndPoisonFailuresStillRequireExplicitReview() {
        var f=new PaymentInboxScopeTest();f.isolatedFixture();f.accept("expired");var d=f.claim();
        f.db.update("UPDATE payment_webhook_inbox SET created_at=TIMESTAMPADD(HOUR,-73,CURRENT_TIMESTAMP)");
        f.inbox.retry(d,new IllegalStateException(new java.io.IOException("offline")));
        assertEquals("MANUAL",f.state("expired"));f.accept("expired");f.due("expired");
        assertTrue(f.inbox.claim(PaymentInboxScopeTest.PROVIDER,PaymentInboxScopeTest.MERCHANT,PaymentInboxScopeTest.ENV).isEmpty());
        f.accept("mismatch");
        for(int i=0;i<8;i++){f.due("mismatch");f.inbox.retry(f.claim(),new IllegalStateException("Amount mismatch"));}
        assertEquals("MANUAL",f.state("mismatch"));assertEquals(100,f.balance());
    }
    @Test void classificationDoesNotRetryValidationOrPermissionFailuresAsOutages() {
        for(int code:new int[]{0,408,429,500,503})assertTrue(PaymentRetryPolicy.transientFailure(new StripeCheckoutGateway.StripeRemoteException(code)));
        for(int code:new int[]{-1,400,401,403,404,422})assertFalse(PaymentRetryPolicy.transientFailure(new StripeCheckoutGateway.StripeRemoteException(code)));
        assertTrue(PaymentRetryPolicy.transientFailure(new PayPalCheckoutGateway.ProviderHttpException(503)));
        assertTrue(PaymentRetryPolicy.transientFailure(new PayPalCheckoutGateway.ProviderBusy()));
        assertFalse(PaymentRetryPolicy.transientFailure(new PayPalCheckoutGateway.ProviderHttpException(403)));
        assertFalse(PaymentRetryPolicy.transientFailure(new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)));
        assertTrue(PaymentRetryPolicy.transientFailure(new PayPalReportingGateway.Unavailable("REPORTING_PROVIDER_UNAVAILABLE",new PayPalCheckoutGateway.ProviderHttpException(503))));
        assertFalse(PaymentRetryPolicy.transientFailure(new PayPalReportingGateway.Unavailable("REPORTING_PERMISSION_REQUIRED",new PayPalCheckoutGateway.ProviderHttpException(403))));
    }

    @Test void recoveryAlertWaitsForCommitAndAnExpiredWorkerLeaseRemainsRecoverable() {
        var f=new PaymentInboxScopeTest();f.isolatedFixture();f.accept("retry-alert");
        f.db.update("UPDATE payment_webhook_inbox SET attempts=7");var d=f.claim();
        var logger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(PaymentInbox.class);
        var appender=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();appender.start();logger.addAppender(appender);
        try {
            var offline=new StripeCheckoutGateway.StripeRemoteException(503);
            f.tx.executeWithoutResult(status->{f.inbox.retry(d,offline);status.setRollbackOnly();});
            assertTrue(appender.list.isEmpty());assertEquals("PROCESSING",f.state("retry-alert"));
            f.inbox.retry(d,offline);assertEquals(1,appender.list.size());assertEquals("PENDING",f.state("retry-alert"));
            f.due("retry-alert");assertEquals(9,f.claim().attempt());
            f.db.update("UPDATE payment_webhook_inbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
            var recovered=f.claim();assertEquals(10,recovered.attempt());
            f.inbox.completeOwned(recovered,PaymentInboxScopeTest.OWNER,()->{},"verified-after-worker-restart");
            assertEquals("DONE",f.state("retry-alert"));
        }finally{logger.detachAppender(appender);appender.stop();}
    }
}
