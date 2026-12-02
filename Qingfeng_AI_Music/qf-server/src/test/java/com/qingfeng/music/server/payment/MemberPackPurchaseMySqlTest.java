package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real migrations, ledger, orders, refunds and concurrency. Only the provider transport is local. */
@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT", matches="57346")
class MemberPackPurchaseMySqlTest {
    private final String account="acct_offline12345678";
    private final CreatorPrincipal buyer=new CreatorPrincipal(UUID.randomUUID().toString());
    private final ObjectMapper json=new ObjectMapper();
    private final Map<String,ObjectNode> sessions=new ConcurrentHashMap<>();
    private final AtomicLong clock=new AtomicLong(Instant.now().getEpochSecond());
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private JdbcFencedCreditsLedger ledger;
    private final MockEnvironment settings=new MockEnvironment().withProperty("qingfeng.membership.packs-enabled","true");
    private final long firstEnd=clock.get()+7200;

    private void initialize() {
        String url="jdbc:mysql://127.0.0.1:57346/";
        String options="?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var bootstrap=new JdbcTemplate(new DriverManagerDataSource(url+options,"root",""));
        String uuid=System.getenv("QF_EXECUTION_MYSQL_TEST_UUID");
        assertNotNull(uuid);
        assertEquals(uuid,bootstrap.queryForObject("SELECT @@server_uuid",String.class));
        String schema="qf_member_pack_"+UUID.randomUUID().toString().replace("-","");
        bootstrap.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4");
        var source=new DelegatingDataSource(new DriverManagerDataSource(url+schema+options,"root","")) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection=super.getConnection();
                try (var statement=connection.prepareStatement("SET timestamp = ?")) {
                    statement.setLong(1,clock.get()); statement.execute();
                }
                return connection;
            }
        };
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("70").load().migrate();
        db=new JdbcTemplate(source);
        tx=new TransactionTemplate(new JdbcTransactionManager(source));
        db.update("UPDATE p0_credit_cutover_state SET status='ACTIVE',activated_at=CURRENT_TIMESTAMP,evidence='isolated new schema' WHERE id=1 AND status='PREPARING'");
        db.update("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",buyer.id());
        db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at) VALUES(?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",UUID.randomUUID().toString(),buyer.id());
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
    }

    private JsonNode transport(String method,String path,Map<String,String> fields) {
        if (path.equals("/account")) return json.createObjectNode().put("id",account).put("country","US").put("charges_enabled",true);
        if (path.equals("/checkout/sessions") && method.equals("POST")) {
            String order=fields.get("client_reference_id"), id="cs_"+order.replace("-","");
            assertEquals("payment",fields.get("mode"));assertEquals("card",fields.get("payment_method_types[0]"));
            assertEquals(order,fields.get("metadata[order_id]")); assertEquals("one",fields.get("metadata[member_pack_period]"));
            assertEquals(Long.toString(firstEnd),fields.get("expires_at"));
            assertEquals(fields.get("metadata[member_pack_period]"),fields.get("payment_intent_data[metadata][member_pack_period]"));
            var session=json.createObjectNode().put("id",id).put("url","https://checkout.stripe.com/c/pay/"+id)
                .put("mode","payment").put("client_reference_id",order).put("livemode",false)
                .put("payment_status","unpaid").put("status","open").put("currency","usd")
                .put("amount_total",Long.parseLong(fields.get("line_items[0][price_data][unit_amount]")));
            session.putObject("metadata").put("order_id",order).put("member_pack_period","one");
            sessions.put(id,session);
            return session;
        }
        if (method.equals("GET") && path.startsWith("/checkout/sessions/")) return sessions.get(path.substring("/checkout/sessions/".length())).deepCopy();
        throw new AssertionError(method+" "+path);
    }

    private void deliverPaidTwice(StripePaymentService stripe, ObjectNode session) throws Exception {
        String event="evt_packPaid0001";
        var notice=json.createObjectNode().put("id",event).put("object","event").put("type","checkout.session.completed").put("livemode",false);
        notice.putObject("data").putObject("object").put("id",session.path("id").asString()).put("object","checkout.session").put("mode","payment");
        byte[] body=json.writeValueAsBytes(notice);
        long time=Instant.now().getEpochSecond();
        var mac=javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec("whsec_test_fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8),"HmacSHA256"));
        mac.update((time+".").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String signature="t="+time+",v1="+HexFormat.of().formatHex(mac.doFinal(body));
        for(int replay=0;replay<2;replay++) assertEquals(true,stripe.webhook(signature,body).get("received"));
        for(int i=0;i<8 && stripe.processNextEvent();i++) { /* Drain this fixture's durable events. */ }
        assertEquals("DONE",db.queryForObject("SELECT status FROM payment_webhook_inbox WHERE event_id=?",String.class,event));
    }

    private void open(String invoice,long start,long end) {
        ledger.membershipPeriods().open(buyer.id(),new Period(invoice,"subscription","basic",Instant.ofEpochSecond(start),
            Instant.ofEpochSecond(end),100,990,"USD"));
    }

    private String session(String id) {
        return db.queryForObject("SELECT provider_link_id FROM payment_order WHERE id=?",String.class,id);
    }

    @Test void paymentAndReplayUseTheReservedPeriodAcrossProviders() throws Exception {
        initialize();
        var gateway=spy(new StripeCheckoutGateway(json,this::transport,account,"whsec_test_fixture"));
        // Only the transport is local. Exercise the normal MySQL financial-readiness checks.
        doReturn(false).when(gateway).acceptsLocalCallbacks();
        var catalog=new PaymentCatalog(settings);
        var stripe=new StripePaymentService(db,tx,ledger,catalog,gateway,json,new PaymentInbox(db,tx),settings);
        ReflectionTestUtils.setField(stripe,"enabled",true);
        ReflectionTestUtils.setField(stripe,"acceptingNewOrders",true);
        assertFalse((Boolean)stripe.catalog(buyer).get("enabled"));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-100-USD","card","one")).getStatusCode().value());
        open("one",clock.get()-10,firstEnd);
        assertEquals(true,stripe.catalog(buyer).get("enabled"));
        assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"starter-USD","card","one"));
        assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-100-USD","card","old-period"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));

        String first=(String)stripe.create(buyer,"member-pack-100-USD","card","one").get("orderId");
        assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-200-USD","card","one"));
        assertEquals(100,ledger.balance(buyer.id()));
        var paid=sessions.get(session(first));
        paid.put("status","complete").put("payment_status","paid").put("payment_intent","pi_first").put("amount_total",1299);
        assertThrows(ResponseStatusException.class,()->stripe.order(buyer,first));
        paid.put("amount_total",1300);
        paid.withObject("/metadata").put("member_pack_period","another");
        assertThrows(ResponseStatusException.class,()->stripe.order(buyer,first));
        paid.withObject("/metadata").put("member_pack_period","one");
        var pool=Executors.newFixedThreadPool(4);
        try {
            var start=new CountDownLatch(1);
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<4;i++) jobs.add(pool.submit(()->{ start.await(); return stripe.order(buyer,first); }));
            start.countDown();
            for(var job:jobs) job.get(30,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
        assertEquals(200,ledger.balance(buyer.id()));
        assertEquals("one",db.queryForObject("SELECT membership_period_ref FROM p0_credit_batch WHERE reference=?",String.class,"payment:"+first));
        ledger.paymentRefund("STRIPE",account,"sandbox","re_half",buyer.id(),first,"pi_first",650,"USD");
        assertEquals(150,ledger.balance(buyer.id()));

        var paypal=spy(new PayPalPaymentService(db,tx,ledger,catalog,settings));
        var wallet=mock(PayPalCheckoutGateway.class);
        doReturn(wallet).when(paypal).gateway(); doReturn(true).when(paypal).ready();
        ReflectionTestUtils.setField(paypal,"environment","sandbox");
        ReflectionTestUtils.setField(paypal,"merchantId","merchant");
        when(wallet.create(anyString(),anyString(),eq(new BigDecimal("26.00")),eq("USD"),anyString(),anyString()))
            .thenReturn(new PayPalCheckoutGateway.Created("PP1","https://www.sandbox.paypal.com/checkoutnow?token=PP1"));
        String pp=(String)paypal.create(buyer.id(),"member-pack-200-USD","one").get("orderId");
        var capture=new PayPalCheckoutGateway.Snapshot("PP1",pp,"COMPLETED","merchant","PC1","COMPLETED",new BigDecimal("26.00"),"USD");
        paypal.settle(pp,capture);paypal.settle(pp,capture);
        assertEquals(350,ledger.balance(buyer.id()));
        String late=(String)stripe.create(buyer,"member-pack-200-USD","card","one").get("orderId");
        clock.set(firstEnd-1200);
        assertFalse((Boolean)stripe.catalog(buyer).get("enabled"));
        assertTrue((Boolean)paypal.catalog(buyer).get("enabled"));
        clock.set(firstEnd);
        assertEquals(0,ledger.balance(buyer.id()));
        open("two",firstEnd,firstEnd+86400);
        assertEquals(100,ledger.balance(buyer.id()));
        var after=sessions.get(session(late));
        after.put("status","complete").put("payment_status","paid").put("payment_intent","pi_late");
        deliverPaidTwice(stripe,after);
        assertEquals("PAID",db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,late));
        var result=stripe.order(buyer,late);
        assertEquals(true,result.get("lateTopupReceipt"));
        assertEquals("REVIEW",result.get("topupRefundStatus"));
        assertEquals(Instant.ofEpochSecond(firstEnd).toString(),result.get("topupEndsAt"));
        assertEquals(100,ledger.balance(buyer.id()));
        assertEquals(false,stripe.order(buyer,first).get("lateTopupReceipt"));
        assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-100-USD","card","one"));
        ledger.paymentRefund("STRIPE",account,"sandbox","re_late",buyer.id(),late,"pi_late",2600,"USD");
        assertEquals("REFUNDED",stripe.order(buyer,late).get("topupRefundStatus"));
        assertEquals(100,ledger.balance(buyer.id()));

        when(wallet.create(anyString(),anyString(),eq(new BigDecimal("13.00")),eq("USD"),anyString(),anyString()))
            .thenReturn(new PayPalCheckoutGateway.Created("PP2","https://www.sandbox.paypal.com/checkoutnow?token=PP2"));
        String unpaid=(String)paypal.create(buyer.id(),"member-pack-100-USD","two").get("orderId");
        clock.set(firstEnd+86400);
        when(wallet.retrieve("PP2")).thenReturn(new PayPalCheckoutGateway.Snapshot("PP2",unpaid,"APPROVED","merchant","","",new BigDecimal("13.00"),"USD"));
        assertEquals("CANCELLED",paypal.capture(buyer.id(),unpaid).get("status"));
        verify(wallet,never()).capture(anyString(),anyString());
        assertEquals(0,ledger.balance(buyer.id()));
    }
}
