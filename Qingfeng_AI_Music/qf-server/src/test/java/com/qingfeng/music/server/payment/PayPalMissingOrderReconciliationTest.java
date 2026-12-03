package com.qingfeng.music.server.payment;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.qingfeng.music.credits.CreditsLedger;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PayPalMissingOrderReconciliationTest {
    @Test void onlyOldUncaptured404sBackOffWithoutClosingOrGrantingAndManualLookupCanRecover() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE","sa","");
        // Keep this isolated database alive across the service's separate connections.
        source.setUrl(source.getUrl()+";DB_CLOSE_DELAY=-1");
        var db=new JdbcTemplate(source);var tx=new TransactionTemplate(new JdbcTransactionManager(source));
        db.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),package_id VARCHAR(80),amount DECIMAL(18,2),currency VARCHAR(3),credits BIGINT,status VARCHAR(24),created_at TIMESTAMP(6),provider VARCHAR(24),provider_link_id VARCHAR(128),provider_capture_id VARCHAR(128),failure_code VARCHAR(80),reconcile_after TIMESTAMP(6))");
        var gateway=mock(PayPalCheckoutGateway.class);var ledger=mock(CreditsLedger.class);var env=new MockEnvironment();
        var service=spy(new PayPalPaymentService(db,tx,ledger,new PaymentCatalog(env),env));
        for(var field:Map.<String,Object>of("enabled",true,"environment","sandbox","clientId","fixture","clientSecret","fixture","merchantId","MERCHANT","webhookId","fixture").entrySet())
            ReflectionTestUtils.setField(service,field.getKey(),field.getValue());
        doReturn(gateway).when(service).gateway();
        for(String id:new String[]{"old-pending","old-cancelled","recent","transient","auth","settled-race"}) {
            db.update("INSERT INTO payment_order VALUES(?,'owner','starter-USD',9.90,'USD',100,?,TIMESTAMPADD(DAY,-2,CURRENT_TIMESTAMP),'PAYPAL_SANDBOX',?,NULL,NULL,NULL)",id,id.equals("old-cancelled")?"CANCELLED":"PENDING",id);
            when(gateway.retrieve(id)).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(id.equals("transient")?503:id.equals("auth")?401:404));
        }
        db.update("UPDATE payment_order SET created_at=CURRENT_TIMESTAMP WHERE id='recent'");
        doAnswer(call->{db.update("UPDATE payment_order SET status='PAID',provider_capture_id='verified-capture' WHERE id='settled-race'");throw new PayPalCheckoutGateway.ProviderHttpException(404);}).when(gateway).retrieve("settled-race");
        var logger=(Logger)LoggerFactory.getLogger(PayPalPaymentService.class);var logs=new ListAppender<ILoggingEvent>();
        logs.start();logger.addAppender(logs);
        try {
            service.reconcileOrders();
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE reconcile_after>TIMESTAMPADD(HOUR,23,CURRENT_TIMESTAMP)",Integer.class));
            assertEquals("CANCELLED",db.queryForObject("SELECT status FROM payment_order WHERE id='old-cancelled'",String.class));
            assertEquals("PAYPAL_ORDER_LOOKUP_UNCONFIRMED",db.queryForObject("SELECT failure_code FROM payment_order WHERE id='old-pending'",String.class));
            for(String id:new String[]{"recent","transient","auth","settled-race"})
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE id=? AND reconcile_after<TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP)",Integer.class,id));
            assertEquals("PAID",db.queryForObject("SELECT status FROM payment_order WHERE id='settled-race'",String.class));
            assertNull(db.queryForObject("SELECT failure_code FROM payment_order WHERE id='settled-race'",String.class));
            String warning=logs.list.stream().filter(e->e.getFormattedMessage().startsWith("payment_reconciliation_incomplete")).findFirst().orElseThrow().getFormattedMessage();
            assertTrue(warning.contains("ORDER_LOOKUP/ProviderHttpException/HTTP_404=4"));
            assertTrue(warning.contains("HTTP_401=1"));assertTrue(warning.contains("HTTP_503=1"));
            assertFalse(warning.contains("old-pending"));assertNull(logs.list.get(0).getThrowableProxy());
            service.reconcileOrders();verify(gateway,times(1)).retrieve("old-pending");
            // Explicit user lookup bypasses the worker cadence and clears review on verified recovery.
            doReturn(new PayPalCheckoutGateway.Snapshot("old-pending","old-pending","CREATED","MERCHANT","","",new BigDecimal("9.90"),"USD")).when(gateway).retrieve("old-pending");
            assertEquals(false,service.order("owner","old-pending").get("paymentReviewRequired"));
            assertEquals("PENDING",db.queryForObject("SELECT status FROM payment_order WHERE id='old-pending'",String.class));
            // A scheduled retry also honors an explicit cancellation after PayPal becomes reachable.
            assertEquals(true,service.close("owner","auth").get("cancellationRequested"));
            doReturn(new PayPalCheckoutGateway.Snapshot("auth","auth","CREATED","MERCHANT","","",new BigDecimal("9.90"),"USD")).when(gateway).retrieve("auth");
            db.update("UPDATE payment_order SET reconcile_after=NULL WHERE id='auth'");
            service.reconcileOrders();
            assertEquals("CANCELLED",db.queryForObject("SELECT status FROM payment_order WHERE id='auth'",String.class));
            verifyNoInteractions(ledger);verify(gateway,never()).capture(anyString(),anyString());
        } finally {logger.detachAppender(logs);logs.stop();db.execute("SHUTDOWN");}
    }
}
