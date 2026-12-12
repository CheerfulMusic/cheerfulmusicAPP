package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeChatPurchasesTest {
    JdbcTemplate db;TransactionTemplate tx;JdbcFencedCreditsLedger ledger;WeChatPurchases purchases;
    StripeCheckoutGateway gateway;WeChatExchangeRates rates;MockEnvironment env;
    java.sql.Connection schemaConnection;
    ObjectMapper json=new ObjectMapper();CreatorPrincipal a=new CreatorPrincipal("a");
    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:wechat_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(ds);tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        schemaConnection=ds.getConnection();
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");db.update("INSERT INTO creator VALUES('a'),('b')");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        migrate("V15__credits_ledger.sql");
        db.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY,owner_id VARCHAR(36),source_type VARCHAR(24),source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))");
        db.execute("CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))");
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");db.update("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");db.update("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        db.execute("CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),package_id VARCHAR(120),amount DECIMAL(18,2),currency VARCHAR(3),credits BIGINT,status VARCHAR(24),created_at TIMESTAMP(6),provider VARCHAR(24),provider_link_id VARCHAR(128),provider_capture_id VARCHAR(128),topup_period_ref VARCHAR(120),topup_ends_at TIMESTAMP(6),failure_code VARCHAR(64),reconcile_after TIMESTAMP(6))");
        migrate("V68__membership_credit_periods.sql","V69__stripe_membership_checkout.sql","V72__member_pack_cent_carry.sql","V81__stripe_checkout_requests.sql","V83__wechat_month_pass_quotes.sql");
        for(String table:List.of("creator_google_identity","creator_oidc_identity","creator_authing_identity"))db.execute("CREATE TABLE "+table+"(creator_id VARCHAR(36))");
        db.update("INSERT INTO creator_google_identity VALUES('a'),('b')");
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        gateway=mock(StripeCheckoutGateway.class);rates=mock(WeChatExchangeRates.class);
        when(gateway.merchantId()).thenReturn("acct_wechat_fixture");when(gateway.environment()).thenReturn("sandbox");when(gateway.provider()).thenReturn("STRIPE_SANDBOX");
        when(gateway.retrievePaymentIntent(anyString())).thenAnswer(i->nativePayment(i.getArgument(0),0));
        when(gateway.retrieveCharge(startsWith("ch_"))).thenAnswer(i->nativePayment("pi_"+((String)i.getArgument(0)).substring(3),0).path("latest_charge"));
        doCallRealMethod().when(gateway).packRequest(anyString(),anyString(),any(BigDecimal.class),anyString(),anyString(),anyString(),anyLong());
        when(rates.current()).thenReturn(new WeChatExchangeRates.Rate(new BigDecimal("7.20000000"),Instant.now().minusSeconds(60)));
        env=new MockEnvironment().withProperty("qingfeng.wechat.month-passes-enabled","true").withProperty("qingfeng.stripe.payment-methods.wechat-pay.enabled","true").withProperty("qingfeng.membership.packs-enabled","true");
        purchases=new WeChatPurchases(db,tx,ledger,gateway,rates,new PaymentCatalog(env),env);
        var packs=spy(new MemberPackOrders(db,ledger));doReturn(true).when(packs).schemaReady();doReturn(true).when(packs).customReady();
        ReflectionTestUtils.setField(purchases,"packOrders",packs);
    }
    // H2 2.4 retains a DDL session in constant-set CHECKs; keep that session alive for the test.
    void migrate(String... files) throws Exception {
        for (String name : files) {
            var migration = new ClassPathResource("db/migration/" + name);
            if (name.equals("V92__usd_membership_passes.sql")) {
                // H2 has a single collation. Run the same ALTERs and unwrap the MySQL prepared DDL.
                String sql = migration.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                int table = sql.indexOf("CREATE TABLE membership_pass_refund");
                String ddl = sql.substring(0, sql.indexOf("SET @qf_pass_refund_ddl"))
                        + sql.substring(table, sql.indexOf(" DEFAULT CHARACTER SET", table)) + ";";
                new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                        ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8))).populate(schemaConnection);
            } else {
                new ResourceDatabasePopulator(migration).populate(schemaConnection);
            }
        }
    }
    @AfterEach void closeSchemaConnection() throws Exception { if(schemaConnection!=null)schemaConnection.close(); }
    Map<String,Object> quote(String kind,String plan,String sku,String period) { return purchases.quote(a,kind,plan,sku,period); }
    String reserve(Map<String,Object> quote) { return purchases.reserve(a,(String)quote.get("quoteId")); }
    ObjectNode session(String id) {
        var q=db.queryForMap("SELECT * FROM wechat_payment_quote WHERE order_id=?",id);
        return (ObjectNode)json.readTree("{\"id\":\"cs_fixture\",\"metadata\":{\"order_id\":\""+id+"\",\"member_pack_period\":\""+q.get("period_ref")+"\"},\"client_reference_id\":\""+id+"\",\"mode\":\"payment\",\"currency\":\"cny\",\"amount_total\":"+q.get("cny_minor")+",\"livemode\":false,\"payment_method_types\":[\"wechat_pay\"],\"status\":\"complete\",\"payment_status\":\"paid\",\"payment_intent\":\"pi_"+id.replace("-","")+"\"}");
    }
    void paid(String id) {
        var initial=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var receipt="PAID".equals(initial.get("status"))?null:purchases.prepareReceipt(initial,session(id));
        tx.executeWithoutResult(t->{
            var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            if(!"PAID".equals(row.get("status")))purchases.credit(row,session(id),receipt);
            db.update("UPDATE payment_order SET status='PAID',provider_capture_id=? WHERE id=?",session(id).path("payment_intent").asString(),id);
        });
    }
    ObjectNode nativePayment(String intent,long refunded) {
        var q=db.queryForMap("SELECT * FROM wechat_payment_quote WHERE REPLACE(order_id,'-','')=?",intent.substring(3));
        boolean usd=q.get("pass_method")!=null;
        long amount=((Number)q.get(usd?"usd_minor":"cny_minor")).longValue();
        var result=json.createObjectNode().put("id",intent).put("status","succeeded").put("currency",usd?"usd":"cny")
            .put("amount_received",amount).put("livemode",false);
        var charge=result.putObject("latest_charge").put("object","charge").put("id","ch_"+intent.substring(3))
            .put("payment_intent",intent).put("status","succeeded").put("paid",true).put("captured",true).put("livemode",false)
            .put("currency",usd?"usd":"cny").put("amount",amount).put("amount_captured",amount).put("amount_refunded",refunded).put("refunded",refunded==amount);
        charge.putObject("payment_method_details").put("type",usd?"card":"wechat_pay");return result;
    }
    @Test void allTiersOfferTheSameQuarterlyDiscountAcrossMethods() throws Exception {
        migrate("V84__annual_membership_credit_windows.sql","V92__usd_membership_passes.sql");
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        purchases=new WeChatPurchases(db,tx,ledger,gateway,rates,new PaymentCatalog(env),env);
        for(var tier:Map.of("basic",2822,"standard",7382,"premium",14222).entrySet()) {
            String code=tier.getKey()+"-quarterly";
            assertEquals(tier.getValue().longValue(),quote("MONTH",code,null,null).get("usdMinor"));
            for(String method:List.of("card","apple_pay","paypal")) {
                boolean paypal="paypal".equals(method);
                var request=new WeChatPurchases.Pass(code,method,false,tier.getValue(),null);
                var order=purchases.reservePass(a,request,paypal?"PAYPAL_SANDBOX":gateway.provider(),
                    paypal?"merchant":gateway.merchantId(),"sandbox",r->{});
                assertEquals(BigDecimal.valueOf(tier.getValue(),2),order.amount());
                db.update("UPDATE payment_order SET status='CANCELLED' WHERE id=?",order.id());
            }
        }
    }
    @ParameterizedTest @ValueSource(strings={"card","apple_pay","paypal"})
    void usdPassReservedAndSettledOnce(String method) throws Exception {
        migrate("V84__annual_membership_credit_windows.sql","V92__usd_membership_passes.sql");
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        purchases=new WeChatPurchases(db,tx,ledger,gateway,rates,new PaymentCatalog(env),env);
        buy();
        Instant boundary=ledger.membershipPeriods().active("a").orElseThrow().end();
        boolean paypal=method.equals("paypal");
        String provider=paypal?"PAYPAL_SANDBOX":gateway.provider(),merchant=paypal?"merchant":gateway.merchantId();
        assertThrows(ResponseStatusException.class,()->purchases.reservePass(a,new WeChatPurchases.Pass(
            "basic-quarterly",method,false,1,boundary.toString()),provider,merchant,"sandbox",r->{}));
        var request=new WeChatPurchases.Pass("basic-quarterly",method,false,2822,boundary.toString());
        String id=purchases.reservePass(a,request,provider,merchant,"sandbox",r->{}).id();
        assertThrows(ResponseStatusException.class,()->purchases.reservePass(a,request,provider,merchant,"sandbox",r->{}));
        var order=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        assertEquals(new BigDecimal("28.22"),order.get("amount"));
        if(paypal) {
            assertThrows(RuntimeException.class,()->purchases.paypalCredit(order,"wrong","sandbox"));
            settlePayPal(id,new BigDecimal("28.22"));
        } else {
            var session=session(id).put("currency","usd").put("amount_total",2822);
            assertThrows(ResponseStatusException.class,()->purchases.prepareReceipt(order,session));
            session.putArray("payment_method_types").add("card");
            var receipt=purchases.prepareReceipt(order,session);
            tx.executeWithoutResult(t->purchases.credit(order,session,receipt));
        }
        db.update("UPDATE payment_order SET status='PAID',provider_capture_id='CAP' WHERE id=?",id);
        assertEquals(100,ledger.balance("a"));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE membership_period_ref LIKE ?",Integer.class,"%:"+id));
        if(paypal) {
            var settled=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            var refund=new PayPalEntitlementAdapter.Fact("R1","CAP","USD",1400,0,"COMPLETED");
            tx.executeWithoutResult(t->{
                purchases.paypalCredit(settled,merchant,"sandbox");
                for(int i=0;i<2;i++)purchases.paypalRisk(settled,merchant,"sandbox","PARTIALLY_REFUNDED",refund);
                assertEquals(1400,db.queryForObject("SELECT refund_minor FROM wechat_payment_quote WHERE id=?",Integer.class,id));
                purchases.paypalRisk(settled,merchant,"sandbox","REFUNDED",null);
            });
            assertEquals(boundary,ledger.membershipPeriods().nextNonOverlappingStart("a").orElseThrow());
            var view=new HashMap<String,Object>();
            purchases.enrich("a",view,true);
            assertTrue(view.containsKey("wechatQuarterlyPlans"));
            assertFalse(view.containsKey("wechatNextPeriod"));
            assertEquals(1600L,quote("UPGRADE","standard",null,ledger.membershipPeriods().active("a").orElseThrow().invoice()).get("usdMinor"));
        }
    }
    void settlePayPal(String id,BigDecimal amount) {
        var payments=new PayPalPaymentService(db,tx,ledger,new PaymentCatalog(env),env);
        ReflectionTestUtils.setField(payments,"passes",purchases);
        ReflectionTestUtils.setField(payments,"environment","sandbox");
        ReflectionTestUtils.setField(payments,"merchantId","merchant");
        db.update("UPDATE payment_order SET provider_link_id='PP',status='PENDING' WHERE id=?",id);
        assertThrows(ResponseStatusException.class,()->payments.settle(id,new PayPalCheckoutGateway.Snapshot(
            "PP",id,"COMPLETED","merchant","CAP","COMPLETED",BigDecimal.ONE,"USD")));
        var snapshot=new PayPalCheckoutGateway.Snapshot("PP",id,"COMPLETED","merchant","CAP","COMPLETED",amount,"USD");
        payments.settle(id,snapshot);
        payments.settle(id,snapshot);
        assertEquals("PAID",db.queryForObject("SELECT status FROM payment_order WHERE id=?",String.class,id));
    }
    String buy() { String id=reserve(quote("MONTH","basic",null,null));paid(id);return id; }
    @Test void cnyQuotePreservesUsdCatalogAndFrozenRequestAcrossRateChanges() {
        var q=quote("MONTH","basic",null,null);
        assertEquals(990L,q.get("usdMinor"));assertEquals(7128L,q.get("cnyMinor"));
        when(rates.current()).thenReturn(new WeChatExchangeRates.Rate(new BigDecimal("8"),Instant.now()));
        String id=reserve(q);assertEquals(id,reserve(q));
        assertEquals(new BigDecimal("71.28"),db.queryForObject("SELECT amount FROM payment_order WHERE id=?",BigDecimal.class,id));
        var frozen=new StripeCheckoutRequests(db,gateway).find(StripeCheckoutRequests.PACK,id);
        assertEquals("payment",frozen.get("mode"));assertEquals("wechat_pay",frozen.get("payment_method_types[0]"));
        assertEquals("7128",frozen.get("line_items[0][price_data][unit_amount]"));assertFalse(frozen.keySet().stream().anyMatch(k->k.startsWith("subscription_data")));
        paid(id);paid(id);assertEquals(100,ledger.balance("a"));
        var status=new LinkedHashMap<String,Object>();purchases.enrich("a",status,true);
        assertEquals("wechat",status.get("provider"));assertEquals("basic",status.get("plan"));assertEquals(false,status.get("canStop"));
    }
    @Test void aQuoteIsOwnerScopedAndExpiresBeforeAnyProviderCreate() {
        var q=quote("MONTH","basic",null,null);String id=(String)q.get("quoteId");
        assertThrows(ResponseStatusException.class,()->purchases.reserve(new CreatorPrincipal("b"),id));
        db.update("UPDATE wechat_payment_quote SET expires_at=TIMESTAMPADD(MINUTE,20,CURRENT_TIMESTAMP(6)) WHERE id=?",id);
        assertThrows(ResponseStatusException.class,()->reserve(q));assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
        verify(gateway,never()).frozenCheckout(any(),any(),any());
    }
    @Test void h5ReservationIsOwnerScopedAtomicAndKeepsTheFirstPaymentProvider() {
        String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        assertThrows(ResponseStatusException.class,()->purchases.reserveH5(new CreatorPrincipal("b"),id,"AIRWALLEX_SANDBOX",
            row->fail("Another creator's quote must not reach the provider")));
        assertThrows(IllegalStateException.class,()->purchases.reserveH5(a,id,"AIRWALLEX_SANDBOX",row->{
            throw new IllegalStateException("Reservation failed");
        }));
        assertNull(db.queryForObject("SELECT order_id FROM wechat_payment_quote WHERE id=?",String.class,id));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));

        var callbacks=new ArrayList<String>();
        java.util.function.Consumer<Map<String,Object>> register=row->{
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("AIRWALLEX_SANDBOX",row.get("provider"));
            assertEquals(new BigDecimal("71.28"),row.get("amount"));
            callbacks.add((String)row.get("id"));
        };
        assertEquals(id,purchases.reserveH5(a,id,"AIRWALLEX_SANDBOX",register));
        assertEquals(id,purchases.reserveH5(a,id,"AIRWALLEX_SANDBOX",register));
        assertEquals(List.of(id,id),callbacks);
        verify(gateway,times(1)).verifyNewPurchase("wechat_pay","CNY"); // Quote only.
        assertEquals(id,purchases.reserveQr(a,id,row->fail("An existing H5 order must never reach Stripe")));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_checkout_request",Integer.class));

        var b=new CreatorPrincipal("b");
        String qrId=(String)purchases.quote(b,"MONTH","basic",null,null).get("quoteId");
        purchases.reserveQr(b,qrId,row->{});
        assertEquals(qrId,purchases.reserveH5(b,qrId,"AIRWALLEX_SANDBOX",
            row->fail("An existing Stripe QR order must never reach Airwallex")));
        assertNotNull(new StripeCheckoutRequests(db,gateway).find(StripeCheckoutRequests.WECHAT_QR,qrId));
    }

    @Test void h5MembershipUsesVerifiedCnyAndKeepsRefundsOutOfTheStripeScan() {
        String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        purchases.reserveH5(a,id,"AIRWALLEX_SANDBOX",row->{});
        String intent="int_fixture";
        var receipt=new WeChatPurchases.Receipt(id,"a",intent,"att_fixture",7128,0,Map.of());
        var initial=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var wrongReceipt=new WeChatPurchases.Receipt(id,"b",intent,"att_fixture",7128,0,Map.of());
        assertThrows(ResponseStatusException.class,()->tx.executeWithoutResult(t->purchases.creditH5(initial,wrongReceipt)));
        assertEquals(0,ledger.balance("a"));

        tx.executeWithoutResult(t->{
            assertTrue(purchases.creditH5(initial,receipt));
            db.update("UPDATE payment_order SET status='PAID',provider_capture_id=? WHERE id=?",intent,id);
            var paid=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            purchases.applyH5Refunds(paid,receipt,"airwallex_fixture","sandbox");
        });
        assertEquals(100,ledger.balance("a"));
        purchases.reconcileRefunds((ref,refund)->fail("An Airwallex payment must not enqueue Stripe reconciliation"));
        verify(gateway,never()).retrievePaymentIntent(intent);

        var refunded=new WeChatPurchases.Receipt(id,"a",intent,"att_fixture",7128,7128,Map.of());
        tx.executeWithoutResult(t->{
            var paid=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            purchases.applyH5Refunds(paid,refunded,"airwallex_fixture","sandbox");
            purchases.applyH5Refunds(paid,refunded,"airwallex_fixture","sandbox");
        });
        assertEquals(0,ledger.balance("a"));
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());
        assertEquals(7128L,db.queryForObject("SELECT refund_minor FROM wechat_payment_quote WHERE id=?",Long.class,id));
    }
    @Test void earlyRenewalPreservesCurrentCreditsAndOnlyAllowsOneFutureCycle() {
        buy();var current=ledger.membershipPeriods().active("a").orElseThrow();
        String next=reserve(quote("MONTH","basic",null,null));paid(next);
        assertEquals(100,ledger.balance("a"));assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(current.end(),db.queryForObject("SELECT starts_at FROM wechat_payment_quote WHERE id=?",Timestamp.class,next).toInstant());
        assertThrows(ResponseStatusException.class,()->quote("MONTH","basic",null,null));
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref=?",current.invoice());
        assertEquals(0,ledger.balance("a")); // No future credits become spendable early.
    }
    @Test void quarterlyPrepurchaseStartsAtTheCurrentExpiryAndUsesThreeMonthlyCreditWindows() throws Exception {
        migrate("V84__annual_membership_credit_windows.sql");
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        purchases=new WeChatPurchases(db,tx,ledger,gateway,rates,new PaymentCatalog(env),env);
        buy();
        var current=ledger.membershipPeriods().active("a").orElseThrow();
        var offer=quote("MONTH","basic-quarterly",null,null);
        assertEquals(2822L,offer.get("usdMinor"));
        assertEquals(3,offer.get("months"));
        assertEquals(current.end(),Instant.parse((String)offer.get("startsAt")));
        var id=reserve(offer);
        paid(id);
        paid(id);
        assertEquals(100,ledger.balance("a"));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE membership_period_ref LIKE ?",Integer.class,"%:"+id));
        assertEquals(current.end().atOffset(ZoneOffset.UTC).plusMonths(3).toInstant(),Instant.parse((String)offer.get("endsAt")));
        assertThrows(ResponseStatusException.class,()->quote("MONTH","basic-quarterly",null,null));
    }

    private void installBasicGift() throws Exception {
        migrate("V92__usd_membership_passes.sql");
        migrate("V71__manual_user_entitlements.sql");
        db.update("""
            INSERT INTO ops_user_entitlement_operation(request_id,actor_id,actor_name,owner_id,kind,plan_code,days,reason,note,
                payload_hash,balance_before,balance_after,starts_at,ends_at)
            VALUES('gift','ops','Operations','a','MEMBERSHIP','basic',30,'SUPPORT','Fixture',?,0,0,
                TIMESTAMPADD(DAY,-1,CURRENT_TIMESTAMP(6)),TIMESTAMPADD(DAY,29,CURRENT_TIMESTAMP(6)))
            ""","0".repeat(64));
        db.update("""
            INSERT INTO membership_gift(operation_id,owner_id,plan_code,starts_at,ends_at)
            SELECT request_id,owner_id,plan_code,starts_at,ends_at FROM ops_user_entitlement_operation WHERE request_id='gift'
            """);
    }
    @ParameterizedTest @ValueSource(strings={"basic","basic-quarterly"})
    void resumeOriginalWechatQrDuringGiftMembership(String plan) throws Exception {
        migrate("V84__annual_membership_credit_windows.sql");
        installBasicGift();
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        purchases=new WeChatPurchases(db,tx,ledger,gateway,rates,new PaymentCatalog(env),env);
        var service=qrService();
        var offer=quote("MONTH",plan,"basic".equals(plan)?"gift-conversion":null,null);
        String id=(String)offer.get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{
            var intent=qrIntent(id,"requires_action");
            when(gateway.retrievePaymentIntent(intent.path("id").asString())).thenReturn(intent);
            return intent;
        });
        var first=service.createWeChat(a,id);
        var resumed=service.resume(a,id);
        assertEquals(id,resumed.get("orderId"));
        assertEquals("PENDING",resumed.get("status"));
        assertEquals("wechat_pay",resumed.get("paymentMethod"));
        assertNotNull(first.get("wechatQrData"));
        assertEquals(first.get("wechatQrData"),resumed.get("wechatQrData"));
        verify(gateway,times(1)).createRechargeWeChatQr(eq(id),anyMap());
        assertEquals(0,ledger.balance("a"));
    }
    @ParameterizedTest @ValueSource(strings={"wechat_pay","paypal","apple_pay","card"})
    void giftConversionChargesTheFullPriceAndPreservesTheGiftExpiry(String method) throws Exception {
        installBasicGift();
        var expiry=db.queryForObject("SELECT ends_at FROM membership_gift WHERE operation_id='gift'",Timestamp.class).toInstant();
        assertEquals(0,ledger.balance("a"));
        assertEquals(expiry,Instant.parse((String)quote("MONTH","basic",null,null).get("startsAt")));
        assertEquals(990L,quote("MONTH","basic","gift-conversion",null).get("usdMinor"));
        var conversion=quote("MONTH","standard","gift-conversion",null);
        assertEquals(2590L,conversion.get("usdMinor"));
        assertEquals(300L,conversion.get("credits"));
        if("wechat_pay".equals(method)) {
            var id=reserve(conversion);
            paid(id);
            paid(id);
        } else {
            boolean paypal="paypal".equals(method);
            var request=new WeChatPurchases.Pass("standard",method,true,2590,expiry.toString());
            String id=purchases.reservePass(a,request,paypal?"PAYPAL_SANDBOX":gateway.provider(),
                paypal?"merchant":gateway.merchantId(),"sandbox",r->{}).id();
            if(paypal)settlePayPal(id,new BigDecimal("25.90"));
            else {
                var order=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
                var session=session(id).put("currency","usd").put("amount_total",2590);
                session.putArray("payment_method_types").add("card");
                var receipt=purchases.prepareReceipt(order,session);
                tx.executeWithoutResult(t->purchases.credit(order,session,receipt));
            }
        }
        assertEquals(300,ledger.balance("a"));
        assertEquals(expiry,ledger.membershipPeriods().active("a").orElseThrow().end());
        assertThrows(ResponseStatusException.class,()->quote("MONTH","standard","gift-conversion",null));
    }
    @Test void upgradeAddsOnlyTheUsdDifferenceAndDoesNotExtendExpiry() {
        buy();var before=ledger.membershipPeriods().active("a").orElseThrow();
        var q=quote("UPGRADE","standard",null,before.invoice());
        assertEquals(1600L,q.get("usdMinor"));assertEquals(11520L,q.get("cnyMinor"));assertEquals(200L,q.get("credits"));
        String id=reserve(q);paid(id);paid(id);assertEquals(300,ledger.balance("a"));
        assertEquals(before.end(),ledger.membershipPeriods().active("a").orElseThrow().end());
        var status=new LinkedHashMap<String,Object>();purchases.enrich("a",status,true);assertEquals("standard",status.get("plan"));
    }
    @Test void oldUpgradeQuoteIsRejectedAfterAnotherUpgradeChangesThePlan() {
        buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
        var stale=quote("UPGRADE","premium",null,period);String changed=reserve(quote("UPGRADE","standard",null,period));paid(changed);
        assertThrows(ResponseStatusException.class,()->reserve(stale));assertEquals(300,ledger.balance("a"));
    }
    @Test void renewalAndUpgradeCannotCreateConflictingPeriodsOrConcurrentOrders() {
        String first=reserve(quote("MONTH","basic",null,null));
        assertThrows(ResponseStatusException.class,()->reserve(quote("MONTH","basic",null,null)));
        assertThrows(ResponseStatusException.class,()->MembershipChannelReservations.requireOtherChannelFree(db,"a",false));
        paid(first);assertThrows(ResponseStatusException.class,()->quote("MONTH","premium",null,null));
        String next=reserve(quote("MONTH","basic",null,null));paid(next);
        assertThrows(ResponseStatusException.class,()->quote("UPGRADE","standard",null,ledger.membershipPeriods().active("a").orElseThrow().invoice()));
    }
    @Test void activeAutoRenewingContractMustBeStoppedBeforeWechatContinuation() {
        db.update("INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,price_id,monthly_credits,price_minor,subscription_id,status) VALUES('old','a','a','acct','sandbox','basic','price_basic',100,990,'sub_old','active')");
        assertThrows(ResponseStatusException.class,()->quote("MONTH","basic",null,null));
        db.update("UPDATE stripe_membership_checkout SET cancel_at_end=TRUE WHERE id='old'");
        assertDoesNotThrow(()->quote("MONTH","basic",null,null));
    }
    @Test void topupsUseExistingUsdSliderAndExpireWithTheCurrentPeriod() {
        assertThrows(ResponseStatusException.class,()->quote("TOPUP",null,"member-pack-v1-1300-r0-USD","none"));
        buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
        var q=quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period);
        assertEquals(1300L,q.get("usdMinor"));assertEquals(9360L,q.get("cnyMinor"));
        String id=reserve(q);paid(id);assertEquals(200,ledger.balance("a"));
        assertEquals(1300,db.queryForObject("SELECT principal_cents FROM membership_pack_payment WHERE order_id=?",Integer.class,id));
        assertThrows(ResponseStatusException.class,()->quote("TOPUP",null,"member-pack-v1-1400-r0-USD",period));
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref=?",period);assertEquals(0,ledger.balance("a"));
    }
    @Test void frontendWalletSkuUsesTheSameCanonicalUsdQuoteAndNeverDoublesTheSuffix() {
        buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
        var q=quote("TOPUP",null,"member-pack-v1-1300-r0-USD-wechat_pay",period);
        assertEquals(1300L,q.get("usdMinor"));assertEquals(100L,q.get("credits"));
        String id=reserve(q);
        assertEquals("member-pack-v1-1300-r0-USD-wechat_pay",db.queryForObject("SELECT package_id FROM payment_order WHERE id=?",String.class,id));
        paid(id);assertEquals(200,ledger.balance("a"));
        assertThrows(ResponseStatusException.class,()->quote("TOPUP",null,"member-pack-v1-1300-r0-USD-wechat_pay-wechat_pay",period));
    }
    @Test void accountHistoryExcludesDuplicateWechatBillsAndDescribesRefundsFromVerifiedFacts() {
        String id=buy();
        var bills=new MembershipBillsController(db);
        assertEquals(1,bills.list(a,0).items().size());
        assertTrue(bills.list(a,0,true,"all").items().isEmpty());
        db.update("UPDATE wechat_payment_quote SET unfunded=TRUE,review_required=TRUE,refund_minor=cny_minor WHERE id=?",id);
        var view=new LinkedHashMap<String,Object>();purchases.describe(view,db.queryForMap("SELECT * FROM payment_order WHERE id=?",id));
        assertEquals("REFUNDED",view.get("financialState"));assertEquals(7128L,((Number)view.get("refundMinor")).longValue());
        assertEquals(1,bills.list(a,0,false,"refund").items().size());
        assertTrue(bills.list(a,0,false,"paid").items().isEmpty());
        assertTrue(bills.list(new CreatorPrincipal("b"),0,false,"refund").items().isEmpty());
        assertThrows(ResponseStatusException.class,()->bills.list(a,0,true,"invalid"));
    }
    @Test void mismatchedWechatEvidenceCannotGrantMembership() {
        String id=reserve(quote("MONTH","basic",null,null));var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var wrong=session(id);wrong.putArray("payment_method_types").add("card");
        assertThrows(ResponseStatusException.class,()->tx.executeWithoutResult(t->purchases.credit(row,wrong,null)));
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());assertEquals(0,ledger.balance("a"));
    }
    @Test void fullRefundRevokesOnlyItsOwnPeriodAndDuplicateRefundsDoNotGrantAnything() {
        String id=buy();var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var refund=json.readTree("{\"id\":\"re_fixture\",\"status\":\"succeeded\",\"charge\":\"ch_fixture\",\"amount\":7128}");
        var charge=json.readTree("{\"id\":\"ch_fixture\",\"payment_intent\":\""+row.get("provider_capture_id")+"\",\"paid\":true,\"livemode\":false,\"currency\":\"cny\",\"amount\":7128,\"amount_refunded\":7128}");
        doReturn(charge).when(gateway).retrieveCharge("ch_fixture");
        purchases.refund(row,refund).apply().run();purchases.refund(row,refund).apply().run();
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());assertEquals(0,ledger.balance("a"));
        assertEquals(100,db.queryForObject("SELECT original FROM p0_credit_batch WHERE source_type='MONTHLY'",Integer.class));
    }
    @Test void fullNativeRefundReleasesTheCalendarAndRepurchasePreservesAllOldHistory() {
        String id=buy();ledger.credit("a",7,"first-login:a");
        var period=ledger.membershipPeriods().active("a").orElseThrow();
        var originalPeriod=db.queryForMap("SELECT * FROM membership_period WHERE invoice_ref=?",period.invoice());
        var order=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var refund=json.readTree("{\"id\":\"re_fixture\",\"status\":\"succeeded\",\"charge\":\"ch_fixture\",\"amount\":7128}");
        var charge=(ObjectNode)nativePayment((String)order.get("provider_capture_id"),7128).path("latest_charge");
        charge.put("id","ch_fixture");doReturn(charge).when(gateway).retrieveCharge("ch_fixture");
        purchases.refund(order,refund).apply().run();
        var refundedQuote=db.queryForMap("SELECT * FROM wechat_payment_quote WHERE id=?",id);
        var history=db.queryForList("SELECT * FROM credit_ledger ORDER BY entry_type,reference_id");
        assertEquals(true,refundedQuote.get("review_required"));
        assertTrue(ledger.membershipPeriods().nextNonOverlappingStart("a").isEmpty());
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());assertEquals(7,ledger.balance("a"));
        String replacement=reserve(quote("MONTH","basic",null,null));paid(replacement);paid(replacement);
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM membership_period WHERE owner_id='a'",Integer.class));
        assertEquals(107,ledger.balance("a"));
        assertNotEquals(period.invoice(),ledger.membershipPeriods().active("a").orElseThrow().invoice());
        assertEquals(originalPeriod,db.queryForMap("SELECT * FROM membership_period WHERE invoice_ref=?",period.invoice()));
        assertEquals(order,db.queryForMap("SELECT * FROM payment_order WHERE id=?",id));
        assertEquals(refundedQuote,db.queryForMap("SELECT * FROM wechat_payment_quote WHERE id=?",id));
        assertTrue(db.queryForList("SELECT * FROM credit_ledger ORDER BY entry_type,reference_id").containsAll(history));
        assertEquals("UNFUNDED",db.queryForObject("SELECT status FROM p0_credit_batch WHERE membership_period_ref=?",String.class,period.invoice()));
        assertEquals(7,db.queryForObject("SELECT original FROM p0_credit_batch WHERE reference='first-login:a'",Long.class));
    }
    @ParameterizedTest @ValueSource(strings={"partial","pending","failed","unverified"})
    void incompleteWechatRefundCannotReleaseTheCalendar(String kind) {
        String id=buy();var order=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        long returned=kind.equals("partial")?200:7128;
        var refund=json.readTree("{\"id\":\"re_fixture\",\"status\":\"succeeded\",\"charge\":\"ch_fixture\",\"amount\":"+returned+"}");
        if(kind.equals("pending")||kind.equals("failed"))((ObjectNode)refund).put("status",kind);
        var charge=(ObjectNode)nativePayment((String)order.get("provider_capture_id"),returned).path("latest_charge");
        charge.put("id","ch_fixture");doReturn(charge).when(gateway).retrieveCharge("ch_fixture");
        if(kind.equals("unverified"))db.update("UPDATE wechat_payment_quote SET unfunded=TRUE,review_required=TRUE WHERE id=?",id);
        else purchases.refund(order,refund).apply().run();
        assertTrue(ledger.membershipPeriods().nextNonOverlappingStart("a").isPresent());
    }
    @Test void calendarMonthHandlesMonthEndAndLeapYear() {
        assertEquals(Instant.parse("2027-02-28T10:00:00Z"),WeChatPurchases.monthEnd(Instant.parse("2027-01-31T10:00:00Z")));
        assertEquals(Instant.parse("2028-02-29T10:00:00Z"),WeChatPurchases.monthEnd(Instant.parse("2028-01-31T10:00:00Z")));
    }
    @Test void paymentWinningTheCancellationRaceRetainsThePaidMonth() {
        String id=reserve(quote("MONTH","basic",null,null));
        db.update("UPDATE payment_order SET provider_link_id='cs_fixture',status='PENDING' WHERE id=?",id);
        var open=session(id);open.put("status","open").put("payment_status","unpaid");
        when(gateway.retrieveSession("cs_fixture")).thenReturn(open,session(id));
        var payments=spy(new StripePaymentService(db,tx,ledger,new PaymentCatalog(env),gateway,json,new PaymentInbox(db,tx),env));
        doReturn(true).when(payments).schemaReady();ReflectionTestUtils.setField(payments,"wechat",purchases);
        assertEquals("PAID",payments.cancel(a,id).get("status"));
        assertEquals(100,ledger.balance("a"));assertEquals("PAID",payments.cancel(a,id).get("status"));assertEquals(100,ledger.balance("a"));
        verify(gateway,times(1)).expireSession("cs_fixture");
    }
    @Test void aVerifiedExpiredCheckoutCanCloseWithoutGrantingCredits() {
        String id=reserve(quote("MONTH","basic",null,null));
        db.update("UPDATE payment_order SET provider_link_id='cs_fixture',status='PENDING' WHERE id=?",id);
        var expired=session(id);expired.put("status","expired").put("payment_status","unpaid");
        when(gateway.retrieveSession("cs_fixture")).thenReturn(expired);
        var payments=spy(new StripePaymentService(db,tx,ledger,new PaymentCatalog(env),gateway,json,new PaymentInbox(db,tx),env));
        doReturn(true).when(payments).schemaReady();ReflectionTestUtils.setField(payments,"wechat",purchases);
        assertEquals("CANCELLED",payments.cancel(a,id).get("status"));assertEquals(0,ledger.balance("a"));
        assertTrue(ledger.membershipPeriods().active("a").isEmpty());
    }
    @Test void cnyTopupPartialAndFullRefundsUseOriginalUsdCreditsRatherThanCnyCents() throws Exception {
        // The real financial ledger is exercised against an isolated H2 schema.
        db.execute("CREATE TABLE p0_credit_payment_binding(order_id VARCHAR(36) PRIMARY KEY,provider VARCHAR(24),merchant VARCHAR(80),environment VARCHAR(16),owner_id VARCHAR(36),capture_id VARCHAR(128))");
        db.execute("CREATE TABLE payment_risk_case(id VARCHAR(36),order_id VARCHAR(36),owner_id VARCHAR(36),provider VARCHAR(24),status VARCHAR(24))");
        try(var connection=db.getDataSource().getConnection();var ddl=connection.createStatement()) {
            String schema=new ClassPathResource("db/migration/V45__credit_entitlement_integration.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            for(String table:List.of("refund","dispute","return","financial_audit","refund_terminal","refund_return","native_identity")) {
                int start=schema.indexOf("CREATE TABLE p0_credit_"+table+" (");
                ddl.execute(schema.substring(start,schema.indexOf(") ENGINE=InnoDB;",start)+1).replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin",""));
            }
            buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
            String id=reserve(quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period));paid(id);
            String capture=db.queryForObject("SELECT provider_capture_id FROM payment_order WHERE id=?",String.class,id);
            ledger.bindPayment("STRIPE",gateway.merchantId(),"sandbox","a",id,capture,"CNY");
            ledger.paymentRefund("STRIPE",gateway.merchantId(),"sandbox","re_half","a",id,capture,4680,"CNY");
            assertEquals(150,ledger.balance("a"));
            var partial=new LinkedHashMap<String,Object>();var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
            new MemberPackOrders(db,ledger).describe(partial,row);purchases.describe(partial,row);
            assertEquals("PARTIAL_REFUND",partial.get("financialState"));assertEquals(4680L,partial.get("refundMinor"));
            ledger.paymentRefund("STRIPE",gateway.merchantId(),"sandbox","re_rest","a",id,capture,4680,"CNY");
            ledger.paymentRefund("STRIPE",gateway.merchantId(),"sandbox","re_rest","a",id,capture,4680,"CNY");
            assertEquals(100,ledger.balance("a"));
            var refunded=new LinkedHashMap<String,Object>();new MemberPackOrders(db,ledger).describe(refunded,row);purchases.describe(refunded,row);
            assertEquals("REFUNDED",refunded.get("financialState"));assertEquals(9360L,refunded.get("refundMinor"));
            assertEquals(100,db.queryForObject("SELECT adjusted FROM p0_credit_batch WHERE reference=?",Integer.class,"payment:"+id));
        }
    }
    @Test void disabledFeatureCannotCreateQuotes() {
        env.withProperty("qingfeng.wechat.month-passes-enabled","false");
        assertThrows(ResponseStatusException.class,()->quote("MONTH","basic",null,null));verifyNoInteractions(rates);
    }
    @Test void aPaidTopupCannotBecomeSpendableAfterItsBaseMembershipWasRefunded() {
        String monthly=buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
        String pack=reserve(quote("TOPUP",null,"member-pack-v1-1300-r0-USD",period));
        ledger.membershipPeriods().setStripePaymentUnfunded("a",period,true);
        db.update("UPDATE wechat_payment_quote SET unfunded=TRUE,refund_minor=cny_minor WHERE id=?",monthly);
        paid(pack);
        assertEquals(0,ledger.balance("a"));assertTrue(ledger.membershipPeriods().active("a").isEmpty());
        assertEquals(true,db.queryForObject("SELECT review_required FROM wechat_payment_quote WHERE id=?",Boolean.class,pack));
        assertEquals("UNFUNDED",db.queryForObject("SELECT status FROM p0_credit_batch WHERE reference=?",String.class,"payment:"+pack));
    }
    StripePaymentService qrService() {
        var service=spy(new StripePaymentService(db,tx,ledger,new PaymentCatalog(env),gateway,json,mock(PaymentInbox.class),env));
        ReflectionTestUtils.setField(service,"wechat",purchases);ReflectionTestUtils.setField(service,"acceptingNewOrders",true);
        doReturn(true).when(service).schemaReady();return service;
    }
    ObjectNode qrIntent(String id,String state) {
        var q=db.queryForMap("SELECT * FROM wechat_payment_quote WHERE order_id=?",id);
        var intent=json.createObjectNode().put("object","payment_intent").put("id","pi_"+id.replace("-",""))
            .put("status",state).put("livemode",false).put("currency","cny").put("amount",((Number)q.get("cny_minor")).longValue())
            .put("amount_received","succeeded".equals(state)?((Number)q.get("cny_minor")).longValue():0);
        intent.putArray("payment_method_types").add("wechat_pay");
        intent.putObject("metadata").put("order_id",id).put("qf_recharge_wechat_qr",id).put("member_pack_period",(String)q.get("period_ref"));
        intent.putObject("next_action").put("type","wechat_pay_display_qr_code").putObject("wechat_pay_display_qr_code").put("data","weixin://fixture-pay/"+id);
        if("succeeded".equals(state))intent.set("latest_charge",nativePayment(intent.path("id").asString(),0).path("latest_charge"));
        return intent;
    }
    @ParameterizedTest
    @ValueSource(strings = {"ch_", "py_"})
    void nativeQrReusesTheOriginalIntentAndOnlyGrantsOnVerifiedPayment(String chargePrefix) {
        var service=qrService();var q=quote("MONTH","basic",null,null);String id=(String)q.get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{
            var intent=qrIntent(id,"requires_action");when(gateway.retrievePaymentIntent(intent.path("id").asString())).thenReturn(intent);return intent;
        });
        var first=service.createWeChat(a,id);assertTrue(first.containsKey("wechatQrData"));assertFalse(first.containsKey("checkoutUrl"));
        var second=service.resume(a,id);assertEquals(first.get("wechatQrData"),second.get("wechatQrData"));assertEquals(0,ledger.balance("a"));
        verify(gateway,times(1)).createRechargeWeChatQr(eq(id),anyMap());verify(gateway,never()).frozenCheckout(anyString(),anyString(),anyMap());
        var paid=qrIntent(id,"succeeded");
        var charge=(ObjectNode)paid.path("latest_charge");
        charge.put("id",chargePrefix+charge.path("id").asString().substring(3));
        when(gateway.retrievePaymentIntent(paid.path("id").asString())).thenReturn(paid);
        assertEquals("PAID",service.order(a,id).get("status"));assertEquals(100,ledger.balance("a"));
        service.order(a,id);assertEquals(100,ledger.balance("a"));
    }

    @Test void mobileCheckoutReusesTheIntentAndSettlesThroughTheAuthenticatedOrder() throws Exception {
        var migration = new ClassPathResource("db/migration/V87__wechat_h5_payments.sql");
        String schema = migration.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        int table = schema.indexOf("CREATE TABLE wechat_h5_payment");
        // H2 uses the schema's single collation and does not support MySQL's PREPARE syntax.
        db.execute(schema.substring(table, schema.indexOf(" DEFAULT CHARACTER SET", table)));
        var service = qrService();
        var mobile = mock(AirwallexWeChatH5Gateway.class);
        when(mobile.configured()).thenReturn(true);
        when(mobile.accountId()).thenReturn("acct_airwallex_fixture");
        when(mobile.environment()).thenReturn("sandbox");
        String origin = "https://cheerfulmusic.com";
        var h5 = new WeChatH5Payments(db, tx, ledger, purchases, mobile, origin, true);
        ReflectionTestUtils.setField(service, "wechatH5", h5);
        assertEquals(origin, service.wechatH5Origin());
        String id = (String) quote("MONTH", "basic", null, null).get("quoteId");
        String intent = "int_wechat_fixture";
        long amount = 7128L;
        String redirect = "https://wx.tenpay.com/cgi-bin/mmpayweb-bin/checkmweb?prepay_id=fixture";
        var unpaid = new AirwallexWeChatH5Gateway.Snapshot(intent, id, amount,
                AirwallexWeChatH5Gateway.State.REQUIRES_PAYMENT_METHOD, null, null);
        var action = new AirwallexWeChatH5Gateway.Snapshot(intent, id, amount,
                AirwallexWeChatH5Gateway.State.REQUIRES_CUSTOMER_ACTION, redirect, null);
        when(mobile.create(id, amount, origin + "/recharge?wechat_order=" + id)).thenReturn(unpaid);
        when(mobile.retrieve(intent, id, amount)).thenReturn(unpaid, action);
        when(mobile.confirm(intent, id, amount)).thenAnswer(invocation -> {
            assertEquals(intent, db.queryForObject("SELECT provider_link_id FROM payment_order WHERE id=?", String.class, id));
            return action;
        });

        var checkout = service.createWeChat(a, id, true);
        assertEquals(id, checkout.get("orderId"));
        assertEquals("PENDING", checkout.get("status"));
        assertEquals(origin, checkout.get("mobileH5Origin"));
        assertEquals(redirect, checkout.get("wechatH5Url"));
        assertEquals(redirect, service.resume(a, id).get("wechatH5Url"));
        assertFalse(service.order(a, id).containsKey("wechatH5Url"));
        ReflectionTestUtils.setField(service,"checkoutPaused",true);
        var paused=service.resume(a,id);
        assertFalse(paused.containsKey("wechatH5Url"));assertFalse(paused.containsKey("mobileH5Origin"));
        assertThrows(ResponseStatusException.class,()->service.createWeChat(a,id,true));
        ReflectionTestUtils.setField(service,"checkoutPaused",false);
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.order(new CreatorPrincipal("b"), id)).getStatusCode().value());
        assertEquals(0, ledger.balance("a"));
        verify(mobile, times(1)).create(eq(id), eq(amount), anyString());
        verify(mobile, times(1)).confirm(intent, id, amount);
        verify(gateway, never()).createRechargeWeChatQr(anyString(), anyMap());

        db.update("UPDATE wechat_h5_payment SET confirmation_at=? WHERE order_id=?",
                Timestamp.from(Instant.now().minusSeconds(360)), id);
        h5.reconcileOrders();
        verify(mobile, never()).cancel(anyString(), anyString(), anyLong());
        assertEquals("PENDING", service.order(a, id).get("status"));

        var paid = new AirwallexWeChatH5Gateway.Snapshot(intent, id, amount,
                AirwallexWeChatH5Gateway.State.SUCCEEDED, null, "att_wechat_fixture");
        when(mobile.retrieve(intent, id, amount)).thenReturn(paid);
        when(mobile.refunds(paid)).thenReturn(List.of());
        assertEquals("PAID", service.order(a, id).get("status"));
        assertEquals("PAID", service.order(a, id).get("status"));
        assertEquals(100, ledger.balance("a"));
        assertEquals("att_wechat_fixture", db.queryForObject(
                "SELECT provider_capture_id FROM payment_order WHERE id=?", String.class, id));
    }
    @Test void nativeQrCancellationKeepsHistoryAndNeverGrantsUnpaidCredits() {
        var service=qrService();String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{var v=qrIntent(id,"requires_action");when(gateway.retrievePaymentIntent(v.path("id").asString())).thenReturn(v);return v;});
        service.createWeChat(a,id);String pi="pi_"+id.replace("-","");
        when(gateway.cancelWeChatQr(pi)).thenAnswer(c->{var v=qrIntent(id,"canceled");when(gateway.retrievePaymentIntent(pi)).thenReturn(v);return v;});
        assertEquals("CANCELLED",service.cancel(a,id).get("status"));assertEquals(0,ledger.balance("a"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE id=?",Integer.class,id));
    }
    @Test void nativeQrPaymentWinningACancellationRaceKeepsThePaidBenefits() {
        var service=qrService();String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{var v=qrIntent(id,"requires_action");when(gateway.retrievePaymentIntent(v.path("id").asString())).thenReturn(v);return v;});
        service.createWeChat(a,id);String pi="pi_"+id.replace("-","");
        when(gateway.cancelWeChatQr(pi)).thenAnswer(c->{when(gateway.retrievePaymentIntent(pi)).thenReturn(qrIntent(id,"succeeded"));throw new StripeCheckoutGateway.StripeRemoteException(400);});
        assertEquals("PAID",service.cancel(a,id).get("status"));assertEquals(100,ledger.balance("a"));
    }
    @Test void nativeQrRejectsCrossOwnerOrAmountTamperingWithoutAnyGrant() {
        var service=qrService();String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->qrIntent(id,"succeeded").put("amount",1));
        assertThrows(IllegalStateException.class,()->service.createWeChat(a,id));assertEquals(0,ledger.balance("a"));
        assertEquals(404,assertThrows(ResponseStatusException.class,()->service.resume(new CreatorPrincipal("b"),id)).getStatusCode().value());
        verify(gateway,never()).retrievePaymentIntent(anyString());
    }
    @Test void nativeQrLostCreationResponseReplaysTheSameImmutableRequest() {
        var service=qrService();String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        var seen=new ArrayList<Map<String,String>>();
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{
            seen.add(Map.copyOf(c.getArgument(1)));if(seen.size()==1)throw new StripeCheckoutGateway.StripeRemoteException(0);
            var v=qrIntent(id,"requires_action");when(gateway.retrievePaymentIntent(v.path("id").asString())).thenReturn(v);return v;
        });
        assertThrows(RuntimeException.class,()->service.createWeChat(a,id));
        assertEquals(id,service.createWeChat(a,id).get("orderId"));assertEquals(seen.get(0),seen.get(1));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));assertEquals(0,ledger.balance("a"));
    }
    @Test void nativeQrRefundBeforeFirstReceiptNeverGrantsSpendableCreditsOrReadsTheProviderUnderOwnerLock() {
        var service=qrService();String id=(String)quote("MONTH","basic",null,null).get("quoteId");
        when(gateway.createRechargeWeChatQr(eq(id),anyMap())).thenAnswer(c->{var v=qrIntent(id,"requires_action");when(gateway.retrievePaymentIntent(v.path("id").asString())).thenReturn(v);return v;});
        service.createWeChat(a,id);var paid=qrIntent(id,"succeeded");
        paid.set("latest_charge",nativePayment(paid.path("id").asString(),7128).path("latest_charge"));
        when(gateway.retrievePaymentIntent(paid.path("id").asString())).thenAnswer(c->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return paid;
        });
        var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
        var resolution=(StripePaymentService.Resolution)ReflectionTestUtils.invokeMethod(service,"nativeQrResolution",row,paid);
        tx.executeWithoutResult(t->resolution.apply().run());
        assertEquals(0,ledger.balance("a"));assertEquals(true,db.queryForObject("SELECT unfunded FROM wechat_payment_quote WHERE id=?",Boolean.class,id));
        service.order(a,id);assertEquals(0,ledger.balance("a"));
    }
    @Test void billingHistoryIncludesCnyUpgradesAndNeverExposesAnotherOwnersOrders() {
        buy();String period=ledger.membershipPeriods().active("a").orElseThrow().invoice();
        String upgrade=reserve(quote("UPGRADE","standard",null,period));paid(upgrade);
        var bills=new MembershipBillsController(db).list(a,0);
        assertEquals(2,bills.items().size());
        var upgraded=bills.items().stream().filter(b->b.kind().equals("UPGRADE")).findFirst().orElseThrow();
        assertEquals("CNY",upgraded.currency());assertEquals(11520,upgraded.amountMinor());assertEquals(200,upgraded.credits());
        assertTrue(new MembershipBillsController(db).list(new CreatorPrincipal("b"),0).items().isEmpty());
    }
}
