package com.qingfeng.music.server.payment;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Period;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods.Supplement;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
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

class MembershipCreditPeriodsTest {
    @Test void pendingRenewalIsVisibleWithoutGrantingAndPaidSettlementDeduplicatesTheCachedInvoice() {new StripeMembershipScenario(db,ledger).pendingRenewalHistory(true);}
    @Test void aVoidedUnpaidRenewalClosesItsCachedBillWithoutChangingPaidCredits() {new StripeMembershipScenario(db,ledger).pendingRenewalHistory(false);}
    @Test void financialSweepFindsAMissedRefundEvenAfterTheSubscriptionIsClosed() {
        new StripeMembershipScenario(db,ledger).missedRefundIsFoundBySweep();
    }
    @Test void membershipBillsAreOwnerScopedAndIncludeVerifiedPeriodsAndUpgradeAmounts() {
        periods.open("a",period);
        var other=new Period("other-invoice","other-subscription","premium",period.start(),period.end(),700,4990,"USD");
        periods.open("b",other);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),new ClassPathResource("db/migration/V79__membership_recovery.sql")).execute(db.getDataSource());
        db.update("INSERT INTO stripe_membership_upgrade(id,owner_id,merchant,environment,attempt_id,subscription_id,customer_id,item_id,period_ref,starts_at,ends_at,from_plan,from_price,from_minor,from_credits,to_plan,to_price,to_minor,to_credits,state,total_minor) VALUES('upgrade','a','acct','sandbox','attempt','sub','cus','si',?,?,?,?,?,?,?,?,?,?,?,'PAID',1920)",
            period.invoice(),Timestamp.from(period.start()),Timestamp.from(period.end()),"basic","price_basic",990,100,"standard","price_standard",2590,300);
        var controller=new MembershipBillsController(db);
        assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.list(null,0)).getStatusCode().value());
        var own=controller.list(new CreatorPrincipal("a"),0);
        assertEquals(2,own.items().size());
        assertTrue(own.items().stream().noneMatch(b->b.id().equals("other-invoice")));
        var upgrade=own.items().stream().filter(b->b.kind().equals("UPGRADE")).findFirst().orElseThrow();
        assertEquals(1920,upgrade.amountMinor());assertEquals(200,upgrade.credits());assertEquals(period.end(),upgrade.endsAt());
        assertEquals(1,controller.list(new CreatorPrincipal("b"),0).items().size());
    }
    @Test void taxedMembershipKeepsItsPaidPeriodAfterCancellationAndRefundsTheActualCharge() {
        new StripeMembershipScenario(db,ledger).taxedPaymentRetainsPaidBenefitsAfterStoppingRenewalAndRefundsUseTheGrossAmount();
    }
    @Test void newPayPalSubscriptionsMustUseTheDirectProviderRoute() {
        new StripeMembershipScenario(db,ledger).exercisePayPal();
    }
    @Test void annualStripeInvoicesReleaseOnlyTheCurrentMonthlyAllowance() {
        periods.open("b",period);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new ClassPathResource("db/migration/V84__annual_membership_credit_windows.sql"))
            .execute(db.getDataSource());
        var tx = new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        var migrated = new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        assertEquals(20,migrated.balance("b"));
        migrated.debit("b",1,"legacy-monthly-credit");
        assertEquals(19,migrated.balance("b"));
        new StripeMembershipScenario(db,migrated).annualCheckoutAndRenewal();
    }
    private JdbcTemplate db;
    private JdbcFencedCreditsLedger ledger;
    private MembershipCreditPeriods periods;
    private Period period;

    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        db.update("INSERT INTO creator VALUES('a'),('b')");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__credits_ledger.sql")).execute(ds);
        db.execute("""
            CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY, owner_id VARCHAR(36) NOT NULL,
                source_type VARCHAR(24),source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,
                adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))
            """);
        db.execute("""
            CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),
                owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))
            """);
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");
        db.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");
        db.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V68__membership_credit_periods.sql")).execute(ds);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V69__stripe_membership_checkout.sql"),
            new ClassPathResource("db/migration/V75__stripe_membership_payment.sql"),
            new ClassPathResource("db/migration/V81__stripe_checkout_requests.sql"),
            new ClassPathResource("db/migration/V14__google_identity.sql")).execute(ds);
        db.execute("CREATE TABLE creator_oidc_identity(creator_id VARCHAR(36))");
        db.execute("CREATE TABLE creator_authing_identity(creator_id VARCHAR(36))");
        var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
        ledger = new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        periods = ledger.membershipPeriods();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        period = new Period("invoice","subscription","basic",now.minusSeconds(100),now.plusSeconds(3600),20,990,"USD");
    }

    private void expire() {
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref=?",period.invoice());
    }

    @Test void upgradedStripeAndPayPalCatalogsOnlyAcceptCustomNewOrders() {
        var settings = new MockEnvironment().withProperty("qingfeng.membership.packs-enabled","true")
            .withProperty("qingfeng.stripe.business-country","US").withProperty("qingfeng.stripe.payment-methods.wechat-pay.enabled","true");
        var tx = new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        var catalog = new PaymentCatalog(settings);
        var gateway = mock(StripeCheckoutGateway.class);
        var stripe = spy(new StripePaymentService(db,tx,ledger,catalog,gateway,new ObjectMapper(),new PaymentInbox(db,tx),settings));
        var paypal = spy(new PayPalPaymentService(db,tx,ledger,catalog,settings));
        var packs = spy(new MemberPackOrders(db,ledger));
        doReturn(true).when(packs).schemaReady();
        doReturn(true).when(packs).customReady();
        doReturn(true).when(stripe).schemaReady();
        doReturn(true).when(paypal).ready();
        ReflectionTestUtils.setField(paypal,"environment","sandbox");
        for (Object service : java.util.List.of(paypal,stripe)) {
            ReflectionTestUtils.setField(service,"packs",packs);
            ReflectionTestUtils.setField(service,"acceptingNewOrders",true);
        }
        var principal = new CreatorPrincipal("a");
        periods.open("a",period);
        var json = new ObjectMapper();
        var stripeCatalog = json.valueToTree(stripe.catalog(principal));
        var paypalCatalog = json.valueToTree(paypal.catalog(principal));
        for (var quotes : java.util.List.of(stripeCatalog,paypalCatalog)) {
            assertEquals(1,quotes.path("packages").size());
            assertEquals("member-pack-v1-1300-r0-USD",quotes.at("/packages/0/id").asString());
        }
        for (var method : stripeCatalog.path("paymentMethods")) {
            String name = method.path("id").asString();
            String suffix = "wechat_pay".equals(name) ? "-wechat_pay" : "";
            assertTrue(method.path("enabled").asBoolean());
            assertEquals("member-pack-v1-1300-r0-USD"+suffix,method.at("/packages/0/id").asString());
            for (int legacy : new int[]{100,200}) {
                String id = "member-pack-" + legacy + "-USD" + suffix;
                assertEquals(409,assertThrows(ResponseStatusException.class,() -> stripe.create(principal,id,name,period.invoice())).getStatusCode().value());
            }
        }
        for (int legacy : new int[]{100,200}) {
            String id = "member-pack-" + legacy + "-USD";
            assertEquals(409,assertThrows(ResponseStatusException.class,() -> paypal.create("a",id,period.invoice())).getStatusCode().value());
        }
        verify(gateway,never()).verifyNewPurchase(anyString(),anyString());
    }

    @Test void upgradedMembershipRenewalUsesTheNewPriceAndCreditsWithoutRewritingOldInvoices() {
        new StripeMembershipScenario(db,ledger).upgradeRenewal();
    }

    @Test void customCreditsRequireAPaidPeriodAndSettleOnceIntoItsExpiringBatch() throws Exception {
        var packs = new MemberPackOrders(db,ledger);
        assertEquals(403, assertThrows(ResponseStatusException.class, () ->
            packs.requireQuote("a",period.invoice(),java.time.Duration.ZERO)).getStatusCode().value());
        periods.open("a",period);
        db.execute("""
            CREATE TABLE payment_order(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36),package_id VARCHAR(80),credits BIGINT,
               amount DECIMAL(18,2),currency VARCHAR(3),provider VARCHAR(24),provider_link_id VARCHAR(64),provider_capture_id VARCHAR(64),
               status VARCHAR(24),topup_period_ref VARCHAR(120),topup_ends_at TIMESTAMP(6),failure_code VARCHAR(64),reconcile_after TIMESTAMP(6))
            """);
        db.execute("CREATE TABLE p0_credit_payment_binding(order_id VARCHAR(36) PRIMARY KEY,provider VARCHAR(24),merchant VARCHAR(36),environment VARCHAR(16),owner_id VARCHAR(36),capture_id VARCHAR(64))");
        db.execute("CREATE TABLE payment_risk_case(id VARCHAR(36),order_id VARCHAR(36),owner_id VARCHAR(36),provider VARCHAR(24),status VARCHAR(24))");
        // H2 keeps the creating session for constant-set CHECK expressions until the test ends.
        try (var connection = db.getDataSource().getConnection(); var ddl = connection.createStatement()) {
            String financialSchema = new ClassPathResource("db/migration/V45__credit_entitlement_integration.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            for (String table : java.util.List.of("refund","dispute","return","financial_audit","refund_terminal","refund_return","native_identity")) {
                int start = financialSchema.indexOf("CREATE TABLE p0_credit_" + table + " (");
                String create = financialSchema.substring(start,financialSchema.indexOf(") ENGINE=InnoDB;",start)+1);
                ddl.execute(create.replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin",""));
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V72__member_pack_cent_carry.sql")).execute(db.getDataSource());
            db.execute("CREATE TABLE flyway_schema_history(version VARCHAR(10),success INTEGER,script VARCHAR(120))");
            db.execute("INSERT INTO flyway_schema_history VALUES('72',1,'V72__member_pack_cent_carry.sql')");
            var quote = PaymentCatalog.customPack("member-pack-v1-105-r0-USD").orElseThrow();
            db.update("INSERT INTO creator_oidc_identity VALUES('a')");
            db.update("""
                INSERT INTO payment_order(id,creator_id,package_id,credits,amount,currency,provider,provider_link_id,status)
                VALUES('custom','a',?,?,?,'USD','PAYPAL_SANDBOX','remote','PENDING')
                """,quote.id(),quote.credits(),quote.amount());
            // This pending order was reserved under the former custom-amount rules.
            db.update("UPDATE payment_order SET topup_period_ref=?,topup_ends_at=? WHERE id='custom'",
                period.invoice(),Timestamp.from(period.end()));
            var env = new MockEnvironment().withProperty("qingfeng.membership.packs-enabled","true");
            var payments = new PayPalPaymentService(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),ledger,new PaymentCatalog(env),env);
            ReflectionTestUtils.setField(payments,"environment","sandbox");
            ReflectionTestUtils.setField(payments,"merchantId","merchant");
            var wrong = new PayPalCheckoutGateway.Snapshot("remote","custom","COMPLETED","merchant","cap","COMPLETED",new java.math.BigDecimal("1.04"),"USD");
            assertThrows(ResponseStatusException.class,() -> payments.settle("custom",wrong));
            assertEquals(20,ledger.balance("a"));
            var receipt = new PayPalCheckoutGateway.Snapshot("remote","custom","COMPLETED","merchant","cap","COMPLETED",quote.amount(),"USD");
            payments.settle("custom",receipt);
            payments.settle("custom",receipt);
            assertEquals("PAID",db.queryForObject("SELECT status FROM payment_order WHERE id='custom'",String.class));
            assertEquals(28,ledger.balance("a"));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM p0_credit_batch WHERE reference='payment:custom'",Integer.class));
            assertEquals(1,periods.packRemainder("a",period.invoice(),false));
            for (int i=0; i<13; i++) {
                int prior=periods.packRemainder("a",period.invoice(),false);
                var next=PaymentCatalog.customPack("member-pack-v1-100-r" + prior + "-USD").orElseThrow();
                String id="dollar" + i;
                db.update("""
                    INSERT INTO payment_order(id,creator_id,package_id,credits,amount,currency,provider,provider_link_id,status)
                    VALUES(?,'a',?,?,?,'USD','PAYPAL_SANDBOX',?,'PENDING')
                    """,id,next.id(),next.credits(),next.amount(),id);
                db.update("UPDATE payment_order SET topup_period_ref=?,topup_ends_at=? WHERE id=?",period.invoice(),Timestamp.from(period.end()),id);
                var paid = new PayPalCheckoutGateway.Snapshot(id,id,"COMPLETED","merchant",id,"COMPLETED",next.amount(),"USD");
                payments.settle(id,paid);
                payments.settle(id,paid);
            }
            assertEquals(128,ledger.balance("a"));
            assertEquals(1,periods.packRemainder("a",period.invoice(),false));
            ledger.paymentRefund("PAYPAL","merchant","sandbox","partial","a","dollar5","dollar5",11,"USD");
            assertEquals(127,ledger.balance("a"));
            assertEquals(3,periods.packRemainder("a",period.invoice(),false));
            ledger.paymentRefund("PAYPAL","merchant","sandbox","remainder","a","dollar5","dollar5",89,"USD");
            ledger.paymentRefund("PAYPAL","merchant","sandbox","remainder","a","dollar5","dollar5",89,"USD");
            assertEquals(120,ledger.balance("a"));
            assertEquals(5,periods.packRemainder("a",period.invoice(),false));
            ledger.paymentDispute("PAYPAL","merchant","sandbox","claim","a","dollar1","dollar1",100,"USD",1,"OPEN",null);
            assertEquals(112,ledger.balance("a"));
            ledger.paymentDispute("PAYPAL","merchant","sandbox","claim","a","dollar1","dollar1",100,"USD",2,"WON",null);
            assertEquals(120,ledger.balance("a"));
            // Reserve at five cents, then receive an authoritative refund reversal before this checkout's capture.
            var late=PaymentCatalog.customPack("member-pack-v1-100-r5-USD").orElseThrow();
            db.update("""
                INSERT INTO payment_order(id,creator_id,package_id,credits,amount,currency,provider,provider_link_id,status)
                VALUES('late','a',?,?,?,'USD','PAYPAL_SANDBOX','late','PENDING')
                """,late.id(),late.credits(),late.amount());
            assertThrows(ResponseStatusException.class,() -> packs.reserve("a","late","member-pack-v1-100-r0-USD",period.invoice(),java.time.Duration.ZERO));
            // An existing checkout created before the stepped offer still settles against its saved period.
            db.update("UPDATE payment_order SET topup_period_ref=?,topup_ends_at=? WHERE id='late'",
                period.invoice(),Timestamp.from(period.end()));
            for (int replay=0;replay<2;replay++) ledger.compensateRefundReturnedFunds("PAYPAL","merchant","sandbox","movement","remainder",
                "a","dollar5","dollar5",89,"USD","canceled","test-authoritative-return");
            assertEquals(127,ledger.balance("a"));
            assertEquals(3,periods.packRemainder("a",period.invoice(),false));
            var delayed = new PayPalCheckoutGateway.Snapshot("late","late","COMPLETED","merchant","late","COMPLETED",late.amount(),"USD");
            var workers=Executors.newFixedThreadPool(2);
            var start=new CountDownLatch(1);
            try {
                Callable<Void> deliver=() -> { start.await(); payments.settle("late",delayed); return null; };
                var callback=workers.submit(deliver);
                var reconciliation=workers.submit(deliver);
                start.countDown();
                callback.get(10,TimeUnit.SECONDS);
                reconciliation.get(10,TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
            }
            assertEquals(134,ledger.balance("a"));
            assertEquals(12,periods.packRemainder("a",period.invoice(),false));
            var view=new java.util.LinkedHashMap<String,Object>();
            packs.describe(view,db.queryForMap("SELECT * FROM payment_order WHERE id='late'"));
            assertEquals(7L,view.get("credits"));
            expire();
            assertEquals(0,ledger.balance("a"));
            assertEquals(0,periods.packRemainder("a","next-paid-invoice",false));
        }
    }

    @Nested class PendingCheckoutCancellation {
        final CreatorPrincipal owner=new CreatorPrincipal("a");
        final UUID id=UUID.randomUUID();
        final ObjectMapper json=new ObjectMapper();
        final StripeCheckoutGateway gateway=mock(StripeCheckoutGateway.class);
        StripeMemberships service;
        ObjectNode session;
        MockEnvironment settings;

        @BeforeEach void prepareMembership() {
            db.update("INSERT INTO creator_oidc_identity(creator_id) VALUES('a'),('b')");
            when(gateway.merchantId()).thenReturn("acct_test");
            when(gateway.environment()).thenReturn("sandbox");
            when(gateway.configured()).thenReturn(true);
            when(gateway.membershipRequest(anyString(),anyString(),anyLong(),anyString())).thenCallRealMethod();
            when(gateway.frozenCheckout(eq(StripeCheckoutRequests.MEMBERSHIP),anyString(),any())).thenAnswer(call->{
                java.util.Map<String,String> f=call.getArgument(2);String method=f.getOrDefault("metadata[qf_payment_method]","card");
                return "card".equals(method)?gateway.membershipCheckout(call.getArgument(1),f.get("line_items[0][price]"),Long.parseLong(f.get("expires_at")))
                    :gateway.membershipCheckout(call.getArgument(1),f.get("line_items[0][price]"),Long.parseLong(f.get("expires_at")),method);
            });
            settings=new MockEnvironment().withProperty("qingfeng.stripe.memberships.basic-price-id","price_Basic")
                    .withProperty("qingfeng.stripe.memberships.standard-price-id","price_Standard")
                    .withProperty("qingfeng.stripe.memberships.premium-price-id","price_Premium");
            service=new StripeMemberships(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),gateway,ledger,settings);
            session=openSession(id.toString(),"cs_pending");
            when(gateway.retrieveSession("cs_pending")).thenAnswer(call->session.deepCopy());
            when(gateway.expireSession("cs_pending")).thenAnswer(call->session.put("status","expired").deepCopy());
        }

        ObjectNode openSession(String attempt,String sessionId) {
            var s=json.createObjectNode().put("id",sessionId).put("mode","subscription").put("livemode",false)
                    .put("client_reference_id",attempt).put("status","open").put("payment_status","unpaid")
                    .putNull("subscription").put("url","https://checkout.stripe.com/c/pay/"+sessionId);
            s.putObject("metadata").put("qf_membership",attempt);
            return s;
        }

        void reserve(String status,String sessionId) {
            db.update("""
                INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,
                    price_id,monthly_credits,price_minor,status,session_id)
                VALUES(?,'a','a','acct_test','sandbox','basic','price_Basic',100,990,?,?)
                """,id.toString(),status,sessionId);
        }

        void enablePremium() {
            ReflectionTestUtils.setField(service,"selling",true);
            var price=json.createObjectNode().put("id","price_Premium").put("active",true).put("livemode",false)
                    .put("currency","usd").put("unit_amount",4990);
            price.putObject("recurring").put("interval","month").put("interval_count",1).put("usage_type","licensed");
            price.put("tax_behavior","inclusive");price.putObject("metadata").put("qf_tax_policy",MembershipPricing.POLICY);
            when(gateway.membershipPrice("price_Premium")).thenReturn(price);
        }

        @Test void walletCheckoutResumesItsSavedMethodWhileNewSalesArePausedAndCannotSwitchToCard() {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V77__membership_checkout_payment_method.sql")).execute(db.getDataSource());
            enablePremium();
            settings.withProperty("qingfeng.stripe.memberships.paypal-enabled","true")
                .withProperty("qingfeng.stripe.memberships.paypal-recurring-approved","true");
            when(gateway.paypalSubscriptionsSupported()).thenReturn(true);
            var remote=new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
            {
                var checkout=openSession(id.toString(),"cs_wallet");
                ((ObjectNode)checkout.path("metadata")).put("qf_payment_method","paypal");
                checkout.putArray("payment_method_types").add("paypal");remote.set(checkout);
            }
            db.update("INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,price_id,monthly_credits,price_minor,status,session_id,payment_method) VALUES(?,'a','a','acct_test','sandbox','premium','price_Premium',700,4990,'open','cs_wallet','paypal')",id.toString());
            when(gateway.retrieveSession("cs_wallet")).thenAnswer(call->remote.get().deepCopy());
            var first=service.create(owner,"premium","paypal");
            assertEquals("paypal",service.status(owner,true).get("paymentMethod"));
            settings.withProperty("qingfeng.stripe.memberships.paypal-enabled","false");
            assertEquals(first,service.create(owner,"premium","paypal"));
            assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"premium","card")).getStatusCode().value());
            verify(gateway,never()).membershipCheckout(anyString(),eq("price_Premium"),anyLong(),eq("paypal"));
            assertEquals(0,ledger.balance("a"));
            when(gateway.expireSession("cs_wallet")).thenAnswer(call->remote.get().put("status","expired").deepCopy());
            String saved=db.queryForObject("SELECT id FROM stripe_membership_checkout WHERE active_owner='a'",String.class);
            assertTrue(service.cancelCheckout(owner,UUID.fromString(saved)));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout WHERE active_owner='a'",Integer.class));
        }

        Instant insertGift() {
            Instant now=Instant.now().truncatedTo(ChronoUnit.SECONDS),end=now.plus(30,ChronoUnit.DAYS);
            String operation=UUID.randomUUID().toString();
            db.update("""
                INSERT INTO ops_user_entitlement_operation(request_id,actor_id,actor_name,owner_id,kind,amount,plan_code,days,
                    reason,note,payload_hash,balance_before,balance_after,starts_at,ends_at)
                VALUES(?,'staff','fixture','a','MEMBERSHIP',0,'basic',30,'OPERATIONS','fixture',?,0,0,?,?)
                """,operation,"a".repeat(64),Timestamp.from(now),Timestamp.from(end));
            db.update("INSERT INTO membership_gift(operation_id,owner_id,plan_code,starts_at,ends_at) VALUES(?,'a','basic',?,?)",
                    operation,Timestamp.from(now),Timestamp.from(end));
            return end;
        }

        @Test void giftTimeIsVisibleWithoutPaymentConfigurationAndBlocksCheckoutWithoutCallingStripe() {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V71__manual_user_entitlements.sql")).execute(db.getDataSource());
            Instant end=insertGift();
            assertNull(new MemberPackOrders(db,ledger).quote("a",java.time.Duration.ZERO));
            when(gateway.configured()).thenReturn(false);
            var status=service.status(owner,false);
            assertEquals(false,status.get("available"));assertEquals(end.toString(),status.get("paidUntil"));
            assertEquals("basic",((JdbcMembershipGifts.Gift)status.get("gift")).plan());
            enablePremium();when(gateway.configured()).thenReturn(true);
            clearInvocations(gateway);
            assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"premium")).getStatusCode().value());
            verifyNoInteractions(gateway);
            assertEquals(0,ledger.balance("a"));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        }

        @Test void aGiftCommittedDuringThePriceLookupAlsoBlocksCheckoutAtTheOwnerLock() {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V71__manual_user_entitlements.sql")).execute(db.getDataSource());
            enablePremium();
            var quotation=gateway.membershipPrice("price_Premium");
            when(gateway.membershipPrice("price_Premium")).thenAnswer(call->{insertGift();return quotation;});
            assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"premium")).getStatusCode().value());
            verify(gateway,never()).membershipCheckout(anyString(),anyString(),anyLong());
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        }

        @Test void closesTheOldCheckoutWhileSalesAreOffAndAStaleTabCannotCancelTheNewPlan() {
            reserve("open","cs_pending");
            assertEquals(id.toString(),service.status(owner,false).get("pendingCheckoutId"));
            assertTrue(service.cancelCheckout(owner,id));
            assertNull(service.status(owner,false).get("status"));
            assertEquals(0,ledger.balance("a"));
            enablePremium();
            when(gateway.membershipCheckout(anyString(),eq("price_Premium"),anyLong()))
                    .thenAnswer(call->openSession(call.getArgument(0),"cs_new"));
            assertEquals("https://checkout.stripe.com/c/pay/cs_new",service.create(owner,"premium").get("checkoutUrl"));
            assertTrue(service.cancelCheckout(owner,id));
            var latest=service.status(owner,true);
            assertEquals("premium",latest.get("plan"));
            assertNotEquals(id.toString(),latest.get("pendingCheckoutId"));
            verify(gateway,times(1)).expireSession("cs_pending");
            verify(gateway,never()).expireSession("cs_new");
        }

        @Test void pricePreflightControlsNewSalesWithoutCallingProvidersFromMembershipGet() {
            enablePremium();
            for(var plan:StripeMemberships.PLANS) {
                String priceId="price_"+Character.toUpperCase(plan.code().charAt(0))+plan.code().substring(1);
                var quote=json.createObjectNode().put("id",priceId).put("active",true).put("livemode",false)
                    .put("currency","usd").put("unit_amount",plan.priceMinor()).put("tax_behavior","inclusive");
                quote.putObject("metadata").put("qf_tax_policy",MembershipPricing.POLICY);
                quote.putObject("recurring").put("interval","month").put("interval_count",1).put("usage_type","licensed");
                when(gateway.membershipPrice(priceId)).thenReturn(quote);
            }
            clearInvocations(gateway);
            assertEquals(false,service.status(owner,true).get("available"));
            verify(gateway,never()).membershipPrice(anyString());
            service.checkPricing(owner,true);
            assertEquals(true,service.status(owner,true).get("available"));
            settings.withProperty("qingfeng.stripe.memberships.basic-price-id","price_NewBasic");
            assertEquals(false,service.status(owner,true).get("available"));
            assertEquals(true,((java.util.Map<?,?>)service.status(owner,true).get("pricing")).get("needsCheck"));
        }

        @Test void aPendingSchemaUpdateBlocksOnlyNewStripeSalesAndKeepsThePaidPeriodVisible() {
            periods.open("a",period);enablePremium();db.execute("DROP TABLE stripe_checkout_request");
            var status=service.status(owner,true);
            assertEquals(false,status.get("available"));assertEquals(period.end().toString(),status.get("paidUntil"));
            assertEquals("CHECKOUT_UPDATING",((java.util.Map<?,?>)status.get("pricing")).get("reason"));
        }

        @Test void paymentWinsTheRaceWithExpirationAndKeepsItsSubscription() {
            reserve("open","cs_pending");
            doAnswer(call->{
                session.put("status","complete").put("payment_status","paid").put("subscription","sub_paid").put("customer","cus_paid");
                throw new StripeCheckoutGateway.StripeRemoteException(400);
            }).when(gateway).expireSession("cs_pending");
            assertFalse(service.cancelCheckout(owner,id));
            assertEquals("processing",service.status(owner,true).get("status"));
            assertNull(service.status(owner,true).get("pendingCheckoutId"));
            assertFalse(service.cancelCheckout(owner,id));
            verify(gateway,times(1)).expireSession("cs_pending");
            verify(gateway,never()).setRenewal(anyString(),anyBoolean(),anyLong());
            assertEquals(0,ledger.balance("a"));
        }

        @Test void verifiesBothOwnerAndStripeOrderBeforeClosingAnything() {
            reserve("open","cs_pending");
            assertEquals(404,assertThrows(ResponseStatusException.class,
                    ()->service.cancelCheckout(new CreatorPrincipal("b"),id)).getStatusCode().value());
            verify(gateway,never()).retrieveSession(anyString());
            session.withObject("/metadata").put("qf_membership",UUID.randomUUID().toString());
            assertThrows(IllegalStateException.class,()->service.cancelCheckout(owner,id));
            verify(gateway,never()).expireSession(anyString());
            assertEquals("cancel_requested",service.status(owner,false).get("status"));
        }

        @Test void anUnknownExpiryResponseKeepsTheOrderPendingUntilStripeConfirms() {
            reserve("open","cs_pending");
            doThrow(new StripeCheckoutGateway.StripeRemoteException(0)).when(gateway).expireSession("cs_pending");
            assertFalse(service.cancelCheckout(owner,id));
            assertEquals("cancel_requested",service.status(owner,false).get("status"));
            session.put("status","expired").put("payment_status","paid");
            assertThrows(IllegalStateException.class,()->service.cancelCheckout(owner,id));
            session.put("payment_status","unpaid");
            assertTrue(service.cancelCheckout(owner,id));
            assertNull(service.status(owner,false).get("status"));
        }

        @Test void cancellationDuringCreationRetainsTheSessionAndNeverReturnsItsPaymentLink() {
            enablePremium();
            var empty=json.createObjectNode().put("object","list").put("has_more",false);
            empty.putArray("data");
            when(gateway.sessionsCreatedBetween(any(),isNull())).thenReturn(empty);
            when(gateway.membershipCheckout(anyString(),eq("price_Premium"),anyLong())).thenAnswer(call->{
                String attempt=call.getArgument(0);
                assertFalse(service.cancelCheckout(owner,UUID.fromString(attempt)));
                session=openSession(attempt,"cs_pending");
                return session.deepCopy();
            });
            assertEquals(409,assertThrows(ResponseStatusException.class,()->service.create(owner,"premium")).getStatusCode().value());
            assertEquals("cs_pending",db.queryForObject("SELECT session_id FROM stripe_membership_checkout WHERE active_owner='a'",String.class));
            service.reconcileDue(invoice->fail("Unpaid order"));
            assertNull(service.status(owner,true).get("status"));
            verify(gateway,times(1)).expireSession("cs_pending");
        }

        @Test void missingSessionIsReleasedOnlyAfterExhaustingThePostDeadlineSearch() {
            reserve("creating",null);
            var first=json.createObjectNode().put("object","list").put("has_more",true);
            first.putArray("data").add(openSession(UUID.randomUUID().toString(),"cs_other"));
            var end=json.createObjectNode().put("object","list").put("has_more",false);
            end.putArray("data");
            when(gateway.sessionsCreatedBetween(any(),isNull())).thenReturn(end,first);
            when(gateway.sessionsCreatedBetween(any(),eq("cs_other"))).thenReturn(end);
            assertFalse(service.cancelCheckout(owner,id));
            db.update("UPDATE stripe_membership_checkout SET created_at=TIMESTAMPADD(HOUR,-3,CURRENT_TIMESTAMP) WHERE id=?",id.toString());
            assertFalse(service.cancelCheckout(owner,id));
            assertEquals("cancel_requested",service.status(owner,false).get("status"));
            assertTrue(service.cancelCheckout(owner,id));
            verify(gateway,never()).expireSession(anyString());
        }
    }

    @Test void memberDownloadPerRecordingAndRenewal() throws Exception {
        var access=new com.qingfeng.music.server.download.MusicMembershipAccess(db,true);
        var downloads=new com.qingfeng.music.server.download.DownloadEntitlements(db,ledger,access);
        var content=new com.qingfeng.music.media.api.MediaApi.Content(1,"audio/mpeg","song.mp3",
                ()->new java.io.ByteArrayInputStream(new byte[]{1}));
        var tx=new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        assertEquals("MEMBERSHIP_REQUIRED",assertThrows(DomainException.class,
                ()->tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content))).code());
        periods.open("a",period);
        periods.supplement("a",period.invoice(),Supplement.TOPUP,"pack",80);
        ledger.debit("a",5,"one-generation-task");
        var jobs=Executors.newFixedThreadPool(4);
        try {
            var start=new CountDownLatch(1);
            var futures=new java.util.ArrayList<Future<?>>();
            for(int i=0;i<4;i++) futures.add(jobs.submit(()->{
                assertTrue(start.await(10,TimeUnit.SECONDS));
                tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content));
                return null;
            }));
            start.countDown();
            for(var future:futures) future.get(20,TimeUnit.SECONDS);
        } finally { jobs.shutdownNow(); }
        assertEquals(80,ledger.balance("a"));
        assertFalse(downloads.unlocked("a","work","audio-b"));
        tx.executeWithoutResult(t->downloads.unlock("a","work","audio-b",content));
        assertEquals(65,ledger.balance("a"));
        expire();
        assertEquals("MEMBERSHIP_REQUIRED",assertThrows(DomainException.class,
                ()->downloads.unlocked("a","work","audio-a")).code());
        assertEquals(0,ledger.balance("a"));
        Instant end=db.queryForObject("SELECT ends_at FROM membership_period WHERE invoice_ref=?",Timestamp.class,period.invoice()).toInstant();
        periods.open("a",new Period("second","subscription","basic",end,end.plusSeconds(3600),100,990,"USD"));
        assertTrue(downloads.unlocked("a","work","audio-a"));
        tx.executeWithoutResult(t->downloads.unlock("a","work","audio-a",content));
        assertEquals(100,ledger.balance("a"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE reference_id LIKE 'download-v2:%'",Integer.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void independentFundingReversalRespectsOriginalInvoiceCreditSourceAndExpiry(boolean dispute) {
        var tx = new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        var funding = new StripeMembershipPayments(db, tx, periods, "acct_fixture001", "sandbox");
        var original = new StripeMembershipFunds.Payment(period.invoice(), "a", "customer", "first_intent", "first_charge", 990L);
        var paid = StripeMembershipFunds.Snapshot.funded();
        var refunded = new StripeMembershipFunds.Snapshot(990, 0, "none", true, false, false,
                new StripeMembershipFunds.Evidence(java.util.Map.of("part", 198L, "rest", 792L), java.util.Map.of(), java.util.Set.of("part","rest"), java.util.Map.of(), "", null, java.util.Map.of(), java.util.Map.of()));
        var proof = new StripePrincipalProof.Loss(990, "debit", "original", "USD", 990, "verified-full-principal");
        var lost = new StripeMembershipFunds.Snapshot(0, 0, "lost", true, false, false,
                new StripeMembershipFunds.Evidence(java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of("case", "lost"), "case", proof, java.util.Map.of(), java.util.Map.of()));
        var loss = dispute ? lost : refunded;
        var partial = new StripeMembershipFunds.Snapshot(198, 0, "none", false, true, false,
                new StripeMembershipFunds.Evidence(java.util.Map.of("part", 198L), java.util.Map.of(), java.util.Set.of(), java.util.Map.of(), "", null, java.util.Map.of(), java.util.Map.of()));
        var pendingDispute = new StripeMembershipFunds.Snapshot(0, 0, "under_review", false, true, true,
                new StripeMembershipFunds.Evidence(java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of("case", "under_review"), "", null, java.util.Map.of(), java.util.Map.of()));
        var review = dispute ? pendingDispute : partial;
        funding.recordInvoice(period, original, paid, false);
        ledger.debit("a", 3, "monthly-consumption-before-funds-event");
        periods.supplement("a", period.invoice(), Supplement.TOPUP, "other-payment", 4);
        funding.recordFinancial(funding.find(original.intent()), review);
        assertEquals(dispute ? 0L : 198L, funding.find(original.intent()).refunded());
        assertTrue(funding.find(original.intent()).review());
        assertEquals(21L, ledger.balance("a")); // 17 unused monthly credits and 4 separately purchased credits.
        assertEquals(period, periods.active("a").orElseThrow());

        var beforeLoss = funding.find(original.intent());
        funding.recordFinancial(beforeLoss, loss);
        funding.recordFinancial(beforeLoss, loss);
        assertEquals(0L, ledger.balance("a"));
        assertTrue(periods.active("a").isEmpty());
        assertThrows(IllegalStateException.class, () -> funding.recordFinancial(beforeLoss, review));
        assertThrows(DomainException.class,()->ledger.debit("a", 2, "frozen-independent-pack"));
        assertEquals(0L, ledger.balance("a"));

        var beforeReturn = funding.find(original.intent());
        funding.recordFinancial(beforeReturn, paid);
        funding.recordFinancial(beforeReturn, paid);
        assertEquals(21L, ledger.balance("a")); // Funding recovery restores all retained, unspent add-on credits.
        assertEquals(period, periods.active("a").orElseThrow());

        funding.recordFinancial(funding.find(original.intent()), loss);
        expire();
        funding.recordFinancial(funding.find(original.intent()), paid);
        assertEquals(0L, ledger.balance("a"));
        assertTrue(periods.active("a").isEmpty());
        var nextStart = db.queryForObject("SELECT ends_at FROM membership_period WHERE invoice_ref='invoice'", java.sql.Timestamp.class).toInstant();
        var renewal = new Period("other-invoice", "subscription", "basic", nextStart, nextStart.plusSeconds(3600), 30, 990, "USD");
        var next = new StripeMembershipFunds.Payment(renewal.invoice(), "a", "customer", "second_intent", "second_charge", 990L);
        funding.recordInvoice(renewal, next, paid, false);
        funding.recordFinancial(funding.find(original.intent()), loss);
        funding.recordFinancial(funding.find(original.intent()), paid);
        assertEquals(30L, ledger.balance("a"));
        assertEquals(renewal, periods.active("a").orElseThrow());
        assertFalse(funding.find(next.intent()).unfunded());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void signedFinancialCallbacksUpdateOnlyTheirOriginalMembership(boolean dispute, boolean expired) throws Exception {
        new StripeMembershipScenario(db, ledger).signedFinancialCallbacks(dispute, expired);
    }

    @Test void activeStripeSubscriptionCanResumeUnlessTheNextPeriodWasPrepaid() {
        new StripeMembershipScenario(db,ledger).resumeRenewalWhilePaidAndRejectWhenNextPeriodAlreadyPurchased();
    }

    @Test void inclusiveTaxIsPartOfTheWebsiteTotalAndCancellationKeepsPaidBenefits() {
        new StripeMembershipScenario(db,ledger).inclusivePaymentKeepsTheWebsiteTotalAndPaidRightsAfterStoppingRenewal();
    }

    @Test void inclusivePriceReplacementPreservesTheSubscriptionAndGrantsEachRenewalOnce() {
        new StripeMembershipScenario(db,ledger).taxOnlyPriceReplacementRenewsTheSameSubscriptionWithoutDuplicateCredits();
    }

    @Test void stripeSubscriptionLifecycle() {
        new StripeMembershipScenario(db,ledger).exercise();
    }

    @Test void anInvoiceWithoutAPriceCannotActivateThroughAnEmptyLegacyPriceEntry() {
        new StripeMembershipScenario(db,ledger).missingInvoicePriceCannotMatchBlankLegacyConfiguration();
    }

    @Test void provesHistoricalRefundsAndFreezesTheAddOnWithoutChangingItsReceiptOrRenewal() {
        new StripeMembershipScenario(db,ledger).refundLifecycle();
    }

    @Test void resolvesOutOfOrderDisputesAndRequiresEvidenceToRestoreAWithdrawal() {
        new StripeMembershipScenario(db,ledger).disputeLifecycle();
    }

    @Test void aFullyRefundedChargeDoesNotActivateAnInvoiceDeliveredLater() {
        new StripeMembershipScenario(db,ledger).refundBeforeInvoice();
    }

    @Test void paidRenewalsStillOpenOnThePreviousMembershipSchema() {
        db.execute("DROP TABLE stripe_membership_payment_review");
        db.execute("DROP TABLE stripe_membership_payment");
        new StripeMembershipScenario(db,ledger).exercise();
    }

    @Test void aDisputeWonBeforeAnyLossDoesNotLoseRightsAfterAStaleSnapshot() {
        new StripeMembershipScenario(db,ledger).earlyWinDoesNotBecomeLateLoss();
    }

    @Test void scansACancelledUnexpiredLegacyPeriodUntilItsOwnPaymentIsBound() {
        new StripeMembershipScenario(db,ledger).backfillAfterCancellation();
    }

    @Test void expiryAppliesToAllSourcesEvenWithoutWorker() {
        ledger.credit("a",10,"old");
        periods.open("a",period);
        periods.supplement("a","invoice",Supplement.TOPUP,"topup",4);
        periods.supplement("a","invoice",Supplement.UPGRADE,"upgrade",3);
        assertEquals(period,periods.active("a").orElseThrow());
        assertEquals(37,ledger.balance("a"));
        expire();
        assertTrue(periods.active("a").isEmpty());
        assertEquals(10,ledger.balance("a"));
        assertThrows(DomainException.class,()->ledger.debit("a",11,"too-much"));
        ledger.debit("a",10,"ok");
        assertEquals(0,ledger.balance("a"));
        periods.supplement("a","invoice",Supplement.TOPUP,"topup",4);
        assertThrows(IllegalStateException.class,()->periods.supplement("a","invoice",Supplement.TOPUP,"late",1));
    }

    @Test void refundReturnsToOriginalSourcesEvenAfterRenewal() {
        ledger.credit("a",10,"old");
        periods.open("a",period);
        ledger.debit("a",24,"job");
        ledger.debit("a",24,"job");
        assertEquals(6,ledger.balance("a"));
        expire();
        Instant nextStart=db.queryForObject("SELECT ends_at FROM membership_period",Timestamp.class).toInstant();
        periods.open("a",new Period("invoice2","subscription","plus",nextStart,nextStart.plusSeconds(3000),30,990,"USD"));
        ledger.refund("a","job");
        ledger.refund("a","job");
        assertEquals(40,ledger.balance("a"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM p0_credit_allocation WHERE restored=1",Integer.class));
    }

    @Test void replayChecksPeriodAndOwnerAndFutureCreditsAreUnavailable() {
        periods.open("a",period);
        periods.open("a",period);
        assertThrows(RuntimeException.class,()->periods.open("b",period));
        assertThrows(IllegalStateException.class,()->periods.open("a",new Period("overlap","s2","basic",period.start(),period.end(),20,990,"USD")));
        assertThrows(IllegalStateException.class,()->periods.open("a",new Period("invoice","subscription","other",period.start(),period.end(),30,990,"USD")));
        periods.open("a",new Period("future","subscription","basic",period.end(),period.end().plusSeconds(3000),30,990,"USD"));
        assertEquals(20,ledger.balance("a"));
    }

    @Test void newWelcomeGiftIsForCreationAndFrozenCreditsCannotBeSpent() {
        ledger.credit("a",19,"first-login:a");
        periods.open("a",period);
        db.update("UPDATE p0_credit_batch SET status='REVIEW',held=20 WHERE membership_period_ref='invoice'");
        assertEquals(19,ledger.balance("a"));
        assertThrows(DomainException.class,()->ledger.debitDownload("a",1,"download"));
        ledger.debit("a",5,"creation");
        ledger.refund("a","creation");
        assertEquals(19,ledger.balance("a"));
    }

    @Test void historicalGiftsKeepTheirOriginalScopeAndSupplementCanOnlyBeAppliedOnce() {
        // A pre-migration grant has no creation-only marker.
        ledger.credit("a",19,"historical-gift");
        ledger.credit("a",19,"first-login:a");
        assertEquals(38,ledger.balance("a"));
        assertEquals(19,ledger.balances("a").forDownload());
        ledger.debitDownload("a",19,"download");
        ledger.refund("a","download");
        assertEquals(19,ledger.balances("a").forDownload());
        periods.open("a",period);
        periods.supplement("a","invoice",Supplement.TOPUP,"order",100);
        periods.supplement("a","invoice",Supplement.TOPUP,"order",100);
        assertThrows(IllegalStateException.class,()->periods.supplement("a","invoice",Supplement.UPGRADE,"order",100));
        assertEquals(139,ledger.balances("a").forDownload());
    }

    @Test void concurrentDifferentJobsCanSpendLastFiveOnlyOnce() throws Exception {
        periods.open("a",period);
        ledger.debit("a",15,"prior");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        Callable<Boolean> spend = () -> {
            start.await();
            try { ledger.debit("a",5,UUID.randomUUID().toString()); return true; }
            catch (DomainException insufficient) { return false; }
        };
        try {
            var first=pool.submit(spend);
            var second=pool.submit(spend);
            start.countDown();
            assertNotEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            assertEquals(0,ledger.balance("a"));
        } finally { pool.shutdownNow(); }
    }
}
