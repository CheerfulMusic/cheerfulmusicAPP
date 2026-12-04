package com.qingfeng.music.server.payment;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MembershipRecoveryServiceTest {
    @Test void reviewedInboxIsScopedToTheConfiguredMerchantAndNeverExposesItsPayload() {
        var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa",""));
        db.execute("CREATE TABLE payment_webhook_inbox(provider VARCHAR(32),merchant_scope VARCHAR(80),env_scope VARCHAR(16),event_id VARCHAR(128),event_type VARCHAR(96),payload TEXT,payload_hash VARCHAR(64),status VARCHAR(16),attempts INT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        String hash="a".repeat(64);
        for(String merchant:new String[]{"acct_current","acct_other"})db.update("INSERT INTO payment_webhook_inbox(provider,merchant_scope,env_scope,event_id,event_type,payload,payload_hash,status,attempts) VALUES('STRIPE_SANDBOX',?,'sandbox','evt_original','invoice.paid','PRIVATE_PROVIDER_PAYLOAD',?,'MANUAL',8)",merchant,hash);
        var gateway=mock(StripeCheckoutGateway.class);when(gateway.merchantId()).thenReturn("acct_current");when(gateway.environment()).thenReturn("sandbox");
        var inbox=mock(PaymentInbox.class);
        var service=new MembershipRecoveryService(db,inbox,mock(StripeMemberships.class),mock(PayPalMemberships.class),gateway,new MockEnvironment());
        var page=service.list("INBOX",0);assertEquals(1,page.items().size());
        assertEquals(hash,page.items().get(0).fingerprint());assertFalse(page.toString().contains("PRIVATE_PROVIDER_PAYLOAD"));
        assertThrows(ResponseStatusException.class,()->service.recover("INBOX","evt_original",8,"invoice.paid",hash,null,"finance","short"));
        verifyNoInteractions(inbox);
        service.recover("INBOX","evt_original",8,"invoice.paid",hash,null,"finance","Checked original invoice and current funds");
        verify(inbox).resumeReviewed("STRIPE_SANDBOX","acct_current","sandbox","evt_original","invoice.paid",hash,"finance","Checked original invoice and current funds");
        assertThrows(ResponseStatusException.class,()->service.list("arbitrary_table",0));
    }
}
