package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentOrderPaginationTest {
    JdbcTemplate db; TransactionTemplate tx; CreditsLedger ledger; PaymentCatalog catalog;
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:order_pages_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(ds);tx=new TransactionTemplate(new JdbcTransactionManager(ds));ledger=mock(CreditsLedger.class);catalog=new PaymentCatalog(new MockEnvironment());
        db.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),package_id VARCHAR(120),amount DECIMAL(18,2),currency VARCHAR(3),credits BIGINT,status VARCHAR(24),created_at TIMESTAMP(6),provider VARCHAR(24),failure_code VARCHAR(64))");
        for(String provider:List.of("STRIPE_SANDBOX","PAYPAL_SANDBOX","AIRWALLEX"))for(int i=0;i<57;i++)
            db.update("INSERT INTO payment_order VALUES(?,?,?,?,?,?,?,?,?,NULL)",UUID.randomUUID().toString(),"owner","starter-USD",new BigDecimal("9.90"),"USD",100,"PAID",Timestamp.from(Instant.parse("2026-12-01T00:00:00Z").plusSeconds(i)),provider);
        db.update("INSERT INTO payment_order VALUES(?,?,?,?,?,?,?,?,?,NULL)",UUID.randomUUID().toString(),"other","starter-USD",new BigDecimal("9.90"),"USD",100,"PAID",Timestamp.from(Instant.parse("2099-12-01T00:00:00Z")),"STRIPE_SANDBOX");
    }
    @SuppressWarnings("unchecked") void check(java.util.function.IntFunction<Map<String,Object>> list) {
        var first=list.apply(0);var second=list.apply(1);var last=list.apply(2);
        var a=(List<Map<String,Object>>)first.get("orders");var b=(List<Map<String,Object>>)second.get("orders");
        assertEquals(50,a.size());assertEquals(7,b.size());assertEquals(true,first.get("hasMore"));assertEquals(false,second.get("hasMore"));
        assertTrue(((List<?>)last.get("orders")).isEmpty());
        var ids=new HashSet<Object>();a.forEach(row->assertTrue(ids.add(row.get("orderId"))));b.forEach(row->assertTrue(ids.add(row.get("orderId"))));
        assertEquals(57,ids.size());assertThrows(ResponseStatusException.class,()->list.apply(-1));assertThrows(ResponseStatusException.class,()->list.apply(100_001));
        assertTrue(a.get(0).get("createdAt").toString().compareTo(b.get(0).get("createdAt").toString())>0);
    }
    @Test void stripeHistoryPagesPreserveOwnerAndNeverCallProvider() {
        var gateway=mock(StripeCheckoutGateway.class);when(gateway.provider()).thenReturn("STRIPE_SANDBOX");
        var service=new StripePaymentService(db,tx,ledger,catalog,gateway,new ObjectMapper());
        check(page->service.orders(new CreatorPrincipal("owner"),page));
        verify(gateway,never()).retrieveSession(anyString());
    }
    @Test void paypalHistoryPagesPreserveOwnerAndNeverCapture() {
        var service=new PayPalPaymentService(db,tx,ledger,catalog,new MockEnvironment());
        ReflectionTestUtils.setField(service,"environment","sandbox");check(page->service.orders("owner",page));
    }
    @Test void airwallexHistoryPagesPreserveOwnerAndNeverCallProvider() {
        var gateway=mock(PaymentGateway.class);var service=new PaymentService(db,tx,ledger,gateway,catalog);
        check(page->service.orders(new CreatorPrincipal("owner"),page));verifyNoInteractions(gateway);
    }
}
