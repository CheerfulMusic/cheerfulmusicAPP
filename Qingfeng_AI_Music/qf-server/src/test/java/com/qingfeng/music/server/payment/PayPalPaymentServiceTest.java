package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.identity.api.IdentityApi;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:paypal_service;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","qingfeng.paypal.merchant-id=TESTMERCHANT"})
@ActiveProfiles("test")
class PayPalPaymentServiceTest {
    @Autowired PayPalPaymentService service; @Autowired IdentityApi identity; @Autowired JdbcTemplate db; @Autowired CreditsLedger ledger;
    @Test void settlementRequiresMatchingCompletedCaptureAndIsIdempotent(){
        String owner=identity.create().creatorId(), id=UUID.randomUUID().toString();
        db.update("INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,provider_link_id,status,created_at,provider) VALUES(?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,?)",id,owner,"starter-GBP",new BigDecimal("4.99"),"GBP",100,"REMOTE123","PENDING","PAYPAL_SANDBOX");
        var wrong=new PayPalCheckoutGateway.Snapshot("REMOTE123",id,"COMPLETED","TESTMERCHANT","CAP1","COMPLETED",new BigDecimal("0.01"),"GBP");
        assertThrows(ResponseStatusException.class,()->service.settle(id,wrong)); assertEquals(0,ledger.balance(owner));
        var incomplete=new PayPalCheckoutGateway.Snapshot("REMOTE123",id,"COMPLETED","TESTMERCHANT","CAP1","PENDING",new BigDecimal("4.99"),"GBP");
        assertThrows(ResponseStatusException.class,()->service.settle(id,incomplete)); assertEquals(0,ledger.balance(owner));
        var valid=new PayPalCheckoutGateway.Snapshot("REMOTE123",id,"COMPLETED","TESTMERCHANT","CAP1","COMPLETED",new BigDecimal("4.99"),"GBP");
        service.settle(id,valid);service.settle(id,valid);assertEquals(100,ledger.balance(owner));
        assertEquals("PAID",service.order(owner,id).get("status"));
        assertThrows(ResponseStatusException.class,()->service.order(identity.create().creatorId(),id));
    }

    @Autowired PlatformTransactionManager transactions;

    @Test void missingProviderOrderAndDeniedLookupKeepOnlyThatOrderInReview() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId();
        String id = pendingOrder(owner, "REVIEW404");
        String other = pendingOrder(owner, "OTHER123");
        when(gateway.retrieve("REVIEW404")).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(404),
                new PayPalCheckoutGateway.ProviderHttpException(403));
        assertEquals(true, payments.order(owner,id).get("paymentReviewRequired"));
        assertThrows(ResponseStatusException.class, () -> payments.close(identity.create().creatorId(),id));
        assertEquals(true, payments.close(owner,id).get("cancellationRequested"));
        assertEquals(true, payments.close(owner,id).get("cancellationRequested"));
        assertEquals(true, payments.resume(owner,id).get("cancellationRequested"));
        assertEquals(true, payments.capture(owner,id).get("cancellationRequested"));
        List<?> history = (List<?>) payments.orders(owner).get("orders");
        var reviewed = history.stream().map(Map.class::cast).filter(row -> id.equals(row.get("orderId"))).findFirst().orElseThrow();
        assertEquals(true, reviewed.get("paymentReviewRequired"));
        assertEquals(true, reviewed.get("cancellationRequested"));
        assertEquals(new BigDecimal("9.90"), reviewed.get("amount"));
        assertEquals("USD", reviewed.get("currency"));
        assertTrue(history.stream().map(Map.class::cast).anyMatch(row -> other.equals(row.get("orderId")) && row.get("paymentReviewRequired")==null));
        assertEquals("PENDING", db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
        assertEquals(0, ledger.balance(owner));
        verify(gateway,never()).capture(anyString(),anyString());
        verify(gateway,never()).retrieveCheckout(anyString());
    }

    @Test void reviewClosesOnlyOnAConfirmedVoidedAndUncapturedOrder() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId();
        String id = pendingOrder(owner,"REVIEWVOID");
        when(gateway.retrieve("REVIEWVOID")).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(404))
                .thenReturn(snapshot("REVIEWVOID",id,"APPROVED","",""),
                        snapshot("REVIEWVOID",id,"VOIDED","",""));
        assertEquals(true, payments.order(owner,id).get("paymentReviewRequired"));
        assertEquals(true, payments.order(owner,id).get("paymentReviewRequired"));
        assertEquals("CANCELLED", payments.order(owner,id).get("status"));
        assertEquals("CANCELLED", payments.close(owner,id).get("status"));
        assertEquals(0, ledger.balance(owner));
        verify(gateway,never()).capture(anyString(),anyString());
    }

    @Test void recoveredCheckoutClearsTheReviewWithoutCancelling() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId();
        String id = pendingOrder(owner,"REVIEWOPEN");
        when(gateway.retrieve("REVIEWOPEN")).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(404))
                .thenReturn(snapshot("REVIEWOPEN",id,"CREATED","",""));
        assertEquals(true, payments.order(owner,id).get("paymentReviewRequired"));
        var reopened = payments.order(owner,id);
        assertEquals("PENDING", reopened.get("status"));
        assertEquals(false, reopened.get("paymentReviewRequired"));
        assertEquals(false, reopened.get("cancellationRequested"));
        assertEquals(0, ledger.balance(owner));
    }

    @Test void laterVerifiedUnpaidCheckoutHonorsAnEarlierRequestToCancel() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId(), id = pendingOrder(owner,"CANCELWAIT");
        when(gateway.retrieve("CANCELWAIT")).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(404))
                .thenReturn(snapshot("CANCELWAIT",id,"APPROVED","",""),
                        snapshot("CANCELWAIT",id,"COMPLETED","CAPINFLIGHT","PENDING"),
                        snapshot("CANCELWAIT",id,"PAYER_ACTION_REQUIRED","",""));
        assertEquals(true, payments.close(owner,id).get("cancellationRequested"));
        assertEquals(true, payments.capture(owner,id).get("cancellationRequested"));
        assertEquals(true, payments.resume(owner,id).get("cancellationRequested"));
        var closed = payments.order(owner,id);
        assertEquals("CANCELLED", closed.get("status"));
        assertEquals(false, closed.get("cancellationRequested"));
        assertEquals(0, ledger.balance(owner));
        verify(gateway,never()).capture(anyString(),anyString());
    }

    @Test void completedReceiptDuringCancellationIsCreditedExactlyOnce() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId(), id = pendingOrder(owner,"CANCELPAID");
        when(gateway.retrieve("CANCELPAID")).thenThrow(new PayPalCheckoutGateway.ProviderHttpException(404))
                .thenReturn(snapshot("CANCELPAID",id,"COMPLETED","REALRECEIPT","COMPLETED"));
        assertEquals(true, payments.close(owner,id).get("cancellationRequested"));
        assertEquals("PAID", payments.order(owner,id).get("status"));
        assertEquals(false, payments.close(owner,id).get("cancellationRequested"));
        assertNull(db.queryForObject("SELECT failure_code FROM payment_order WHERE id=?",String.class,id));
        assertEquals(100, ledger.balance(owner));
        verify(gateway,never()).capture(anyString(),anyString());
    }

    @Test void settlementWinningTheRaceCannotBeOverwrittenByClose() {
        var gateway = mock(PayPalCheckoutGateway.class);
        var payments = withGateway(gateway);
        String owner = identity.create().creatorId();
        String id = pendingOrder(owner,"REVIEWRACE");
        var capture = snapshot("REVIEWRACE",id,"COMPLETED","TESTCAPTURE","COMPLETED");
        when(gateway.retrieve("REVIEWRACE")).thenAnswer(call -> {
            payments.settle(id,capture);
            return snapshot("REVIEWRACE",id,"VOIDED","","");
        });
        assertEquals("PAID", payments.close(owner,id).get("status"));
        payments.settle(id,capture);
        assertEquals("PAID", payments.order(owner,id).get("status"));
        assertEquals(100, ledger.balance(owner));
    }

    private PayPalPaymentService withGateway(PayPalCheckoutGateway gateway) {
        var env = new MockEnvironment();
        var payments = new PayPalPaymentService(db,new TransactionTemplate(transactions),ledger,new PaymentCatalog(env),env);
        ReflectionTestUtils.setField(payments,"sharedGateway",gateway);
        ReflectionTestUtils.setField(payments,"enabled",true);
        ReflectionTestUtils.setField(payments,"environment","sandbox");
        ReflectionTestUtils.setField(payments,"clientId","fixture-client");
        ReflectionTestUtils.setField(payments,"clientSecret","fixture-secret");
        ReflectionTestUtils.setField(payments,"webhookId","fixture-webhook");
        ReflectionTestUtils.setField(payments,"merchantId","TESTMERCHANT");
        return payments;
    }

    private String pendingOrder(String owner,String remote) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,provider_link_id,status,created_at,provider) VALUES(?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,?)",
                id,owner,"starter-USD",new BigDecimal("9.90"),"USD",100,remote,"PENDING","PAYPAL_SANDBOX");
        return id;
    }

    private PayPalCheckoutGateway.Snapshot snapshot(String remote,String id,String orderStatus,String capture,String captureStatus) {
        return new PayPalCheckoutGateway.Snapshot(remote,id,orderStatus,"TESTMERCHANT",capture,captureStatus,new BigDecimal("9.90"),"USD");
    }

    @Test void disabledDoesNotAcceptWebhookOrOrders(){
        assertEquals(false,service.catalog().get("enabled"));
        assertEquals(false,service.sdkConfig().get("enabled"));
        assertEquals("",service.sdkConfig().get("clientId"));
        assertThrows(ResponseStatusException.class,()->service.webhook(null,new byte[0]));
        assertThrows(ResponseStatusException.class,()->service.create(identity.create().creatorId(),"starter-GBP"));
    }
}
