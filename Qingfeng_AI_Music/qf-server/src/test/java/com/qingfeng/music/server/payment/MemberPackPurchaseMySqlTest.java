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
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void refundReturnAndReplacementUseCurrentReadsDespiteAnEarlierSnapshot(boolean fundsReturnFirst) {
        initialize("86");
        var periods=ledger.membershipPeriods();
        var start=Instant.ofEpochSecond(clock.get()).minusSeconds(60);
        var period=new Period("refund-original","stripe-original","basic",start,start.plusSeconds(86400),100,990,"USD");
        var payment=new StripeMembershipFunds.Payment(period.invoice(),buyer.id(),"cus_original","pi_original","ch_original",990);
        var store=new StripeMembershipPayments(db,tx,periods,account,"sandbox");
        var funded=StripeMembershipFunds.Snapshot.funded();
        store.recordInvoice(period,payment,funded,false);
        var evidence=new StripeMembershipFunds.Evidence(Map.of("re_original",990L),Map.of(),Set.of("re_original"),Map.of(),"",null,Map.of(),Map.of());
        store.recordFinancial(store.find(payment.intent()),new StripeMembershipFunds.Snapshot(990,0,"none",true,false,false,evidence));
        var replacement=new Period("replacement","stripe-new","basic",start.plusSeconds(30),period.end().plusSeconds(30),100,990,"USD");
        var worker=Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(status->{
                assertEquals(990,db.queryForObject("SELECT refund_minor FROM stripe_membership_payment WHERE invoice_ref=?",Long.class,period.invoice()));
                try {
                    worker.submit(()->{
                        if(fundsReturnFirst)store.recordFinancial(store.find(payment.intent()),funded);
                        else periods.open(buyer.id(),replacement);
                    }).get(10,TimeUnit.SECONDS);
                } catch(Exception failure) {throw new RuntimeException(failure);}
                if(fundsReturnFirst) {
                    assertTrue(periods.nextNonOverlappingStart(buyer.id()).isPresent());
                    assertThrows(IllegalStateException.class,()->periods.open(buyer.id(),replacement));
                } else assertThrows(IllegalStateException.class,()->store.recordFinancial(store.find(payment.intent()),funded));
                status.setRollbackOnly();
            });
        } finally {worker.shutdownNow();}
        assertEquals(100,ledger.balance(buyer.id()));
        assertEquals(!fundsReturnFirst,db.queryForObject("SELECT unfunded FROM stripe_membership_payment WHERE invoice_ref=?",Boolean.class,period.invoice()));
        assertEquals(fundsReturnFirst?period.invoice():replacement.invoice(),periods.active(buyer.id()).orElseThrow().invoice());
    }

    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void cancelledPaypalPurchasesAndRefundRecoverySurviveMySqlMigrationAndMixedLegacyCollations(boolean mixedCollations) {
        initialize("85");
        if(mixedCollations)db.execute("ALTER TABLE paypal_membership_checkout MODIFY id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL");
        org.flywaydb.core.Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/migration").target("86").load().migrate();
        String id=UUID.randomUUID().toString();var gateway=mock(PayPalCheckoutGateway.class);
        var lifecycle=new PayPalCheckoutLifecycle(db,tx,()->gateway,"merchant","sandbox");
        tx.executeWithoutResult(t->{
            db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",buyer.id());
            db.update("INSERT INTO paypal_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,plan_id,price_minor,monthly_credits,subscription_id,state) VALUES(?,?,?,'merchant','sandbox','basic','P-BASIC',990,100,'I-MEMBER','APPROVAL_PENDING')",id,buyer.id(),buyer.id());
            lifecycle.newPurchase(id,buyer.id());assertTrue(lifecycle.cancelPurchase(id,buyer.id(),false));
        });
        assertNull(db.queryForObject("SELECT active_owner FROM paypal_membership_checkout WHERE id=?",String.class,id));
        assertDoesNotThrow(()->MembershipChannelReservations.requireOtherChannelFree(db,buyer.id(),false));
        Instant paid=Instant.ofEpochSecond(clock.get());
        tx.executeWithoutResult(t->{db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",buyer.id());lifecycle.queueRefund(id,buyer.id(),"I-MEMBER","SALE1",990,paid);});
        var original=json.createObjectNode().put("id","SALE1").put("billing_agreement_id","I-MEMBER").put("state","completed").put("create_time",paid.toString());
        original.putObject("amount").put("currency","USD").put("total","9.90");
        when(gateway.membershipSale("SALE1")).thenReturn(original);var disputes=json.createObjectNode();disputes.putArray("items");when(gateway.disputesForCapture("SALE1")).thenReturn(disputes);
        var refund=json.createObjectNode().put("id","REFUND1").put("sale_id","SALE1").put("state","completed");refund.putObject("amount").put("currency","USD").put("total","9.90");
        when(gateway.refundMembershipSale(org.mockito.ArgumentMatchers.eq("SALE1"),org.mockito.ArgumentMatchers.anyString())).thenReturn(refund);
        lifecycle.reconcileRefunds();new PayPalCheckoutLifecycle(db,tx,()->gateway,"merchant","sandbox").reconcileRefunds();
        assertEquals("REFUNDED",db.queryForObject("SELECT state FROM paypal_checkout_refund WHERE transaction_id='SALE1'",String.class));
        verify(gateway,times(1)).refundMembershipSale(org.mockito.ArgumentMatchers.eq("SALE1"),org.mockito.ArgumentMatchers.anyString());
        assertEquals(0,ledger.balance(buyer.id()));assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_period WHERE owner_id=?",Integer.class,buyer.id()));
        assertEquals(990,new MembershipBillsController(db).list(buyer,0,false,"refund").items().get(0).refundMinor());
        assertEquals("CANCELLED",new MembershipBillsController(db).list(buyer,0,false,"closed").items().get(0).state());
    }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void receiptChecksSurviveRealMySqlMigrationRestartAndEarlierPageBooking(boolean mixedCollations) {
        initialize("85");
        if(mixedCollations)db.execute("ALTER TABLE stripe_membership_receipt_check MODIFY merchant VARCHAR(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL, MODIFY environment VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL, MODIFY invoice_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL");
        db.update("INSERT INTO creator(id,created_at) VALUES ('a',CURRENT_TIMESTAMP),('b',CURRENT_TIMESTAMP)");
        SubscriptionPaymentFollowupTest.assertReceiptProgressAcrossRestart(db,ledger);
    }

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

    @Test void membershipFinancialTrackingSurvivesFullMySqlMigrationAndReturnsOnlyTheOriginalPeriod() {
        initialize("75");
        db.update("INSERT INTO creator(id,created_at) VALUES ('a',CURRENT_TIMESTAMP),('b',CURRENT_TIMESTAMP)");
        new StripeMembershipScenario(db,ledger).refundLifecycle();
    }

    private void initialize(String version) {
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
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target(version).load().migrate();
        // Exercise the additive request journal together with historical credit/pack schemas.
        if(Integer.parseInt(version)>=70 && Integer.parseInt(version)<81)
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V81__stripe_checkout_requests.sql")).execute(source);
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
        String event="evt_packPaid"+session.path("id").asString().substring(3);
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

    private StripeCheckoutGateway gateway() {
        var gateway=spy(new StripeCheckoutGateway(json,this::transport,account,"whsec_test_fixture"));
        // Only the transport is local. Exercise the normal MySQL financial-readiness checks.
        doReturn(false).when(gateway).acceptsLocalCallbacks();
        return gateway;
    }

    private StripePaymentService stripe(StripeCheckoutGateway gateway) {
        var stripe=new StripePaymentService(db,tx,ledger,new PaymentCatalog(settings),gateway,json,new PaymentInbox(db,tx),settings);
        ReflectionTestUtils.setField(stripe,"enabled",true);
        ReflectionTestUtils.setField(stripe,"acceptingNewOrders",true);
        return stripe;
    }

    private PayPalPaymentService paypal(PayPalCheckoutGateway wallet) {
        var paypal=spy(new PayPalPaymentService(db,tx,ledger,new PaymentCatalog(settings),settings));
        doReturn(wallet).when(paypal).gateway(); doReturn(true).when(paypal).ready();
        ReflectionTestUtils.setField(paypal,"environment","sandbox");
        ReflectionTestUtils.setField(paypal,"merchantId","merchant");
        return paypal;
    }

    @Test void debitUsesCurrentBaseFundingEvenAfterAnOlderRepeatableReadSnapshot() throws Exception {
        initialize("70");open("current",clock.get()-10,firstEnd);
        var periods=ledger.membershipPeriods();
        periods.supplement(buyer.id(),"current",com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.TOPUP,"pack",50);
        periods.supplement(buyer.id(),"current",com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement.UPGRADE,"upgrade",25);
        var worker=Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(status->{
                assertEquals(175,ledger.balance(buyer.id())); // Establish an earlier consistent-read snapshot.
                try {worker.submit(()->periods.setStripePaymentUnfunded(buyer.id(),"current",true)).get(5,TimeUnit.SECONDS);}
                catch(Exception failed){throw new AssertionError(failed);}
                assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                    ()->ledger.debit(buyer.id(),1,"blocked-after-refund"));
                status.setRollbackOnly();
            });
            assertEquals(0,ledger.balance(buyer.id()));
            periods.setStripePaymentUnfunded(buyer.id(),"current",false);
            assertEquals(175,ledger.balance(buyer.id()));
            ledger.debit(buyer.id(),175,"restored");assertEquals(0,ledger.balance(buyer.id()));
        }finally{worker.shutdownNow();}
    }

    @Test void songDebitOnlyNeedsReadAccessToMembershipDates() throws SQLException {
        initialize("70");
        open("current", clock.get() - 10, firstEnd);
        String schema = db.queryForObject("SELECT DATABASE()", String.class);
        assertTrue(schema.matches("qf_member_pack_[a-f0-9]{32}"));
        String user = "qf_debit_" + UUID.randomUUID().toString().substring(0, 8);
        String account = "'" + user + "'@'127.0.0.1'";
        String password = UUID.randomUUID().toString();
        db.execute("CREATE USER " + account + " IDENTIFIED BY '" + password + "'");
        try (Connection fixture = db.getDataSource().getConnection()) {
            for (String table : List.of("creator", "credit_account", "credit_ledger",
                    "p0_credit_batch", "p0_credit_allocation")) {
                db.execute("GRANT SELECT, INSERT, UPDATE ON " + schema + "." + table + " TO " + account);
            }
            for (String table : List.of("p0_credit_writer_policy", "p0_credit_cutover_state")) {
                db.execute("GRANT SELECT ON " + schema + "." + table + " TO " + account);
            }
            db.execute("GRANT SELECT (invoice_ref, starts_at, ends_at) ON " + schema + ".membership_period TO " + account);
            var source = new DriverManagerDataSource(fixture.getMetaData().getURL(), user, password);
            var jdbc = new JdbcTemplate(source);
            var transaction = new TransactionTemplate(new JdbcTransactionManager(source));
            var api = new JdbcFencedCreditsLedger(new JdbcCreditsLedger(jdbc, transaction), jdbc, transaction);
            assertTrue(api.hasMembershipPeriods());
            api.debit(buyer.id(), 5, "music:work:same-request");
            api.debit(buyer.id(), 5, "music:work:same-request");
            assertEquals(95, ledger.balance(buyer.id()));
        } finally {
            db.execute("DROP USER " + account);
        }
    }

    @Test void payPalSteppedPackRequiresPaidPeriodAndCanSettleAndRefundPrecisely() {
        initialize("72");
        String gift=UUID.randomUUID().toString();
        db.update("""
            INSERT INTO ops_user_entitlement_operation(request_id,actor_id,actor_name,owner_id,kind,plan_code,days,reason,note,
                    payload_hash,balance_before,balance_after,starts_at,ends_at)
            VALUES(?,'staff','staff',?,'MEMBERSHIP','monthly',1,'gift','test',REPEAT('0',64),0,0,NOW(),NOW()+INTERVAL 1 DAY)
            """,gift,buyer.id());
        db.update("INSERT INTO membership_gift VALUES(?,?,'monthly',NOW(),NOW()+INTERVAL 1 DAY)",gift,buyer.id());
        var wallet=mock(PayPalCheckoutGateway.class);
        var paypal=paypal(wallet);
        String sku="member-pack-v1-13000-r0-USD";
        assertEquals(403,assertThrows(ResponseStatusException.class,()->paypal.create(buyer.id(),sku,"gift")).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
        open("paid",clock.get()-10,firstEnd);
        assertEquals("99999999999999999",paypal.catalog(buyer).get("customPackChannelMaxCents"));
        for (String rejected : List.of("member-pack-v1-100-r0-USD","member-pack-v1-1400-r0-USD","member-pack-v1-14300-r0-USD"))
            assertEquals(400,assertThrows(ResponseStatusException.class,()->paypal.create(buyer.id(),rejected,"paid")).getStatusCode().value());
        verifyNoInteractions(wallet);
        var amount=new BigDecimal("130.00");
        var created=new PayPalCheckoutGateway.Created("PPBIG","https://www.sandbox.paypal.com/checkoutnow?token=PPBIG");
        when(wallet.create(anyString(),anyString(),eq(amount),eq("USD"),anyString(),anyString())).thenReturn(created);
        String id=(String)paypal.create(buyer.id(),sku,"paid").get("orderId");
        var paid=new PayPalCheckoutGateway.Snapshot("PPBIG",id,"COMPLETED","merchant","CAPBIG","COMPLETED",amount,"USD");
        when(wallet.retrieve("PPBIG")).thenReturn(paid);
        assertEquals("PAID",paypal.capture(buyer.id(),id).get("status"));
        assertEquals("PAID",paypal.capture(buyer.id(),id).get("status"));
        long cents=amount.movePointRight(2).longValueExact();
        assertEquals(100+cents/13,ledger.balance(buyer.id()));
        ledger.paymentRefund("PAYPAL","merchant","sandbox","REFBIG",buyer.id(),id,"CAPBIG",cents,"USD");
        assertEquals(100,ledger.balance(buyer.id()));
        assertEquals(0,ledger.membershipPeriods().packRemainder(buyer.id(),"paid",false));
    }

    @Test void v72ReplacesNewFixedOffersAndStillSettlesAFixedCheckoutCreatedAtV70() throws Exception {
        initialize("70");
        open("one",clock.get()-10,firstEnd);
        var stripe = stripe(gateway());
        String historic = (String)stripe.create(buyer,"member-pack-100-USD","card","one").get("orderId");
        Flyway.configure().dataSource(db.getDataSource()).target("72").load().migrate();
        assertEquals("member-pack-v1-1300-r0-USD",json.valueToTree(stripe.catalog(buyer)).at("/packages/0/id").asString());
        var paypal = paypal(mock(PayPalCheckoutGateway.class));
        for (String old : List.of("member-pack-100-USD","member-pack-200-USD")) {
            assertEquals(409,assertThrows(ResponseStatusException.class,()->stripe.create(buyer,old,"card","one")).getStatusCode().value());
            assertEquals(409,assertThrows(ResponseStatusException.class,()->paypal.create(buyer.id(),old,"one")).getStatusCode().value());
        }
        var paid=sessions.get(session(historic));
        paid.put("status","complete").put("payment_status","paid").put("payment_intent","pi_historic");
        deliverPaidTwice(stripe,paid);
        assertEquals("PAID",stripe.order(buyer,historic).get("status"));
        assertEquals(200,ledger.balance(buyer.id()));
        ledger.paymentRefund("STRIPE",account,"sandbox","re_historic",buyer.id(),historic,"pi_historic",1300,"USD");
        assertEquals(100,ledger.balance(buyer.id()));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_pack_payment",Integer.class));
        for (int index : List.of(0,1)) {
            assertEquals(0,json.valueToTree(stripe.catalog(buyer)).at("/topupPeriod/remainderCents").asInt());
            String id = (String)stripe.create(buyer,"member-pack-v1-1300-r0-USD","card","one").get("orderId");
            var session = sessions.get(session(id));
            assertEquals(1300,session.path("amount_total").asInt());
            session.put("status","complete").put("payment_status","paid").put("payment_intent","pi_step"+index);
            deliverPaidTwice(stripe,session);
            assertEquals(100L,stripe.order(buyer,id).get("credits"));
            assertEquals(200L+index*100,ledger.balance(buyer.id()));
        }
        assertEquals(0,json.valueToTree(stripe.catalog(buyer)).at("/topupPeriod/remainderCents").asInt());
    }

    @Test void paymentAndReplayUseTheReservedPeriodAcrossProviders() throws Exception {
        initialize("70");
        var stripe=stripe(gateway());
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

        var wallet=mock(PayPalCheckoutGateway.class);
        var paypal=paypal(wallet);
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
        assertEquals(false,paypal.order(buyer.id(),pp).get("lateTopupReceipt"));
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

    @Test void quotesRemainVisibleButNeitherChannelAcceptsOrdersBeforeV70() throws Exception {
        initialize("64");
        var wallet=mock(PayPalCheckoutGateway.class);
        var gateway=gateway();
        var oldWriter=stripe(gateway);
        for (String version : List.of("64","69")) {
            if ("69".equals(version)) {
                Flyway.configure().dataSource(db.getDataSource()).target(version).load().migrate();
                ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
                open("one",clock.get()-10,firstEnd);
            }
            var stripe=stripe(gateway);
            var paypal=paypal(wallet);
            for (var quote : List.of(stripe.catalog(buyer),paypal.catalog(buyer))) {
                assertEquals(false,quote.get("memberPackSchemaReady"));
                assertEquals(false,quote.get("enabled"));
                assertNull(quote.get("topupPeriod"));
                var packages=json.valueToTree(quote.get("packages"));
                assertEquals(2,packages.size());
                assertEquals(13,packages.get(0).path("amount").asInt());
                assertEquals(26,packages.get(1).path("amount").asInt());
            }
            assertEquals(503,assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-100-USD","card","one")).getStatusCode().value());
            assertEquals(503,assertThrows(ResponseStatusException.class,()->paypal.create(buyer.id(),"member-pack-100-USD","one")).getStatusCode().value());
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
        }
        verifyNoInteractions(wallet);
        Flyway.configure().dataSource(db.getDataSource()).target("70").load().migrate();
        assertEquals(false,oldWriter.catalog(buyer).get("enabled"));
        assertEquals(false,stripe(gateway).catalog(buyer).get("enabled"));
        assertEquals(true,paypal(wallet).catalog(buyer).get("enabled"));
        assertEquals(503,assertThrows(ResponseStatusException.class,
            ()->stripe(gateway).create(buyer,"member-pack-100-USD","card","one")).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
        verify(gateway,never()).frozenCheckout(anyString(),anyString(),any());
        // PayPal retains its V70 behavior; V81 is a Stripe request-journal requirement.
        when(wallet.create(anyString(),anyString(),eq(new BigDecimal("13.00")),eq("USD"),anyString(),anyString()))
            .thenReturn(new PayPalCheckoutGateway.Created("PP_BOUNDARY","https://www.sandbox.paypal.com/checkoutnow?token=PP_BOUNDARY"));
        var paypal=paypal(wallet);
        String pp=(String)paypal.create(buyer.id(),"member-pack-100-USD","one").get("orderId");
        var ppPaid=new PayPalCheckoutGateway.Snapshot("PP_BOUNDARY",pp,"COMPLETED","merchant","CAP_BOUNDARY","COMPLETED",new BigDecimal("13.00"),"USD");
        when(wallet.retrieve("PP_BOUNDARY")).thenReturn(ppPaid);
        assertEquals("PAID",paypal.recover(buyer.id(),pp,"PP_BOUNDARY").get("status"));
        assertEquals("PAID",paypal.recover(buyer.id(),pp,"PP_BOUNDARY").get("status"));
        verify(wallet,times(1)).create(anyString(),anyString(),any(),anyString(),anyString(),anyString());
        assertEquals(200,ledger.balance(buyer.id()));

        // A historical V70 order predates request snapshots. Seed only its original reservation,
        // then exercise the normal recovery APIs (never create a production fixture).
        String legacy=UUID.randomUUID().toString();
        tx.executeWithoutResult(state->{
            db.update("INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,status,created_at,provider) VALUES(?,?,?,13.00,'USD',100,'CREATING',CURRENT_TIMESTAMP(6),?)",
                legacy,buyer.id(),"member-pack-100-USD",gateway.provider());
            new MemberPackOrders(db,ledger).reserve(buyer.id(),legacy,"member-pack-100-USD","one",MemberPackOrders.STRIPE_WINDOW);
        });
        var legacyService=stripe(gateway);
        String legacySession=(String)legacyService.resume(buyer,legacy).get("orderId");
        assertEquals(legacy,legacySession);
        assertEquals(legacy,legacyService.resume(buyer,legacy).get("orderId"));
        assertEquals("PENDING",legacyService.order(buyer,legacy).get("status"));
        assertEquals(1,sessions.size());
        verify(gateway,times(1)).createPackSession(eq(legacy),anyString(),eq(new BigDecimal("13.00")),
            eq("USD"),eq("card"),eq("one"),anyLong());
        for(String version:List.of("71","78","80")){
            Flyway.configure().dataSource(db.getDataSource()).target(version).load().migrate();
            assertEquals(version,db.queryForObject("SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1",String.class));
            var current=stripe(gateway);
            assertEquals(false,current.catalog(buyer).get("enabled"));
            String sku=Integer.parseInt(version)>=72?"member-pack-v1-1300-r0-USD":"member-pack-100-USD";
            assertEquals(503,assertThrows(ResponseStatusException.class,()->current.create(buyer,sku,"card","one")).getStatusCode().value());
            assertEquals(legacy,current.resume(buyer,legacy).get("orderId"));
            assertEquals("PAID",paypal(wallet).recover(buyer.id(),pp,"PP_BOUNDARY").get("status"));
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
            assertEquals(200,ledger.balance(buyer.id()));
        }
        Flyway.configure().dataSource(db.getDataSource()).target("81").load().migrate();
        assertEquals("81",db.queryForObject("SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1",String.class));
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        var stripe=stripe(gateway);
        var oldPaid=sessions.get(session(legacy));
        oldPaid.put("status","complete").put("payment_status","paid").put("payment_intent","pi_boundary_old");
        assertEquals("PAID",stripe.resume(buyer,legacy).get("status"));
        assertEquals("PAID",stripe.order(buyer,legacy).get("status"));
        assertEquals(300,ledger.balance(buyer.id()));
        assertEquals(true,stripe.catalog(buyer).get("enabled"));
        String id=(String)stripe.create(buyer,"member-pack-v1-1300-r0-USD","card","one").get("orderId");
        assertEquals(id,stripe.resume(buyer,id).get("orderId"));
        assertEquals(id,stripe.resume(buyer,id).get("orderId"));
        assertThrows(ResponseStatusException.class,()->stripe.create(buyer,"member-pack-v1-1300-r0-USD","card","one"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_checkout_request WHERE reference_id=?",Integer.class,id));
        verify(gateway,times(1)).frozenCheckout(eq(StripeCheckoutRequests.PACK),eq(id),any());
        var paid=sessions.get(session(id));
        paid.put("status","complete").put("payment_status","paid").put("payment_intent","pi_boundary_new");
        deliverPaidTwice(stripe,paid);
        assertEquals("PAID",stripe.resume(buyer,id).get("status"));
        assertEquals(400,ledger.balance(buyer.id()));
        Flyway.configure().dataSource(db.getDataSource()).target("84").load().migrate();
        Flyway.configure().dataSource(db.getDataSource()).target("84").load().validate();
        assertEquals("PAID",stripe(gateway).order(buyer,legacy).get("status"));
        assertEquals("PAID",paypal(wallet).recover(buyer.id(),pp,"PP_BOUNDARY").get("status"));
        assertEquals(400,ledger.balance(buyer.id()));
    }

    @Test void recoveringAnAlreadyPaidPaypalOrderRetainsRefundReviewAndVerifiedRefund() {
        initialize("70");
        open("one",clock.get()-10,firstEnd);
        var wallet=mock(PayPalCheckoutGateway.class);
        var paypal=paypal(wallet);
        when(wallet.create(anyString(),anyString(),any(),eq("USD"),anyString(),anyString()))
            .thenReturn(new PayPalCheckoutGateway.Created("PP1","https://www.sandbox.paypal.com/checkoutnow?token=PP1"));
        String id=(String)paypal.create(buyer.id(),"member-pack-100-USD","one").get("orderId");
        var receipt=new PayPalCheckoutGateway.Snapshot("PP1",id,"COMPLETED","merchant","PC1","COMPLETED",new BigDecimal("13.00"),"USD");
        when(wallet.retrieve("PP1")).thenReturn(receipt);
        clock.set(firstEnd);
        paypal.settle(id,receipt);
        assertEquals("REVIEW",paypal.recover(buyer.id(),id,"PP1").get("topupRefundStatus"));
        assertEquals("REVIEW",paypal.recover(buyer.id(),id,"PP1").get("topupRefundStatus"));
        assertEquals(MemberPackOrders.LATE_RECEIPT,db.queryForObject("SELECT failure_code FROM payment_order WHERE id=?",String.class,id));
        db.update("UPDATE payment_order SET failure_code=NULL WHERE id=?",id);
        assertEquals("REVIEW",paypal.order(buyer.id(),id).get("topupRefundStatus"));
        assertEquals("REVIEW",json.valueToTree(paypal.orders(buyer.id())).at("/orders/0/topupRefundStatus").asString());
        ledger.paymentRefund("PAYPAL","merchant","sandbox","RE1",buyer.id(),id,"PC1",1300,"USD");
        assertEquals("REFUNDED",paypal.recover(buyer.id(),id,"PP1").get("topupRefundStatus"));
        assertEquals(0,ledger.balance(buyer.id()));
    }

    @Test void onlyACompleteOriginalMerchantSearchCanCloseAnUnlinkedExpiredPack() {
        initialize("70");
        open("one",clock.get()-10,firstEnd);
        var gateway=gateway();
        var stripe=stripe(gateway);
        // This interruption leaves the durable reservation without a provider session.
        doThrow(new IllegalStateException("interrupted before Checkout")).when(gateway)
            .frozenCheckout(eq(StripeCheckoutRequests.PACK),anyString(),any());
        assertThrows(IllegalStateException.class,()->stripe.create(buyer,"member-pack-100-USD","card","one"));
        String id=db.queryForObject("SELECT id FROM payment_order",String.class);
        var page=json.createObjectNode().put("object","list").put("has_more",false);
        page.putArray("data");
        doReturn(page).when(gateway).sessionsCreatedBetween(any(),nullable(String.class));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->stripe.cancel(buyer,id)).getStatusCode().value());
        verify(gateway,never()).sessionsCreatedBetween(any(),any());
        clock.set(firstEnd+1);
        ReflectionTestUtils.setField(stripe,"reconciliationClock",java.time.Clock.fixed(Instant.ofEpochSecond(clock.get()),java.time.ZoneOffset.UTC));
        open("two",firstEnd,firstEnd+86400);
        var entry=page.withArray("data").addObject().put("id","cs_other");
        // Missing identities cannot be used as proof that the order is absent.
        assertEquals(409,assertThrows(ResponseStatusException.class,()->stripe.cancel(buyer,id)).getStatusCode().value());
        assertEquals("CREATING",db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
        entry.put("livemode",false).putNull("client_reference_id").putObject("metadata");
        assertEquals("CANCELLED",stripe.cancel(buyer,id).get("status"));
        assertEquals("CANCELLED",stripe.order(buyer,id).get("status"));
        var wallet=mock(PayPalCheckoutGateway.class);
        when(wallet.create(anyString(),anyString(),any(),eq("USD"),anyString(),anyString()))
            .thenReturn(new PayPalCheckoutGateway.Created("PP2","https://www.sandbox.paypal.com/checkoutnow?token=PP2"));
        assertNotNull(paypal(wallet).create(buyer.id(),"member-pack-100-USD","two").get("orderId"));
        assertEquals(100,ledger.balance(buyer.id()));
    }

    @Test void backgroundRecoveryRestartsAPartialScanAndSettlesALostPaidSession() {
        initialize("70");
        open("one",clock.get()-10,firstEnd);
        var gateway=gateway();
        var stripe=stripe(gateway);
        doAnswer(call->{
            call.callRealMethod();
            throw new IllegalStateException("lost provider response");
        }).when(gateway).frozenCheckout(eq(StripeCheckoutRequests.PACK),anyString(),any());
        assertThrows(IllegalStateException.class,()->stripe.create(buyer,"member-pack-100-USD","card","one"));
        String id=db.queryForObject("SELECT id FROM payment_order",String.class);
        var session=sessions.values().iterator().next();
        var pages=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call->{
            var range=call.getArgument(0,StripeCheckoutGateway.InstantRange.class);
            var page=json.createObjectNode().put("object","list");
            var data=page.putArray("data");
            if (range.until()<firstEnd) {
                data.addObject().put("id","cs_page"+pages.incrementAndGet());
                return page.put("has_more",true);
            }
            assertEquals(firstEnd-86400,range.from());
            assertEquals(firstEnd,range.until());
            assertNull(call.getArgument(1),"post-expiry scan must start at the first page");
            data.add(session); return page.put("has_more",false);
        }).when(gateway).sessionsCreatedBetween(any(),nullable(String.class));
        clock.addAndGet(600);
        ReflectionTestUtils.setField(stripe,"reconciliationClock",java.time.Clock.fixed(Instant.ofEpochSecond(clock.get()),java.time.ZoneOffset.UTC));
        assertTrue(stripe.processNextEvent());
        assertEquals(3,pages.get());
        assertEquals("CREATION_UNKNOWN",db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
        session.put("status","complete").put("payment_status","paid").put("payment_intent","pi_missing_response");
        clock.set(firstEnd+1);
        ReflectionTestUtils.setField(stripe,"reconciliationClock",java.time.Clock.fixed(Instant.ofEpochSecond(clock.get()),java.time.ZoneOffset.UTC));
        assertTrue(stripe.processNextEvent());
        assertEquals("PAID",db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
        assertEquals("REVIEW",stripe.order(buyer,id).get("topupRefundStatus"));
        assertEquals(0,ledger.balance(buyer.id()));
    }
}
