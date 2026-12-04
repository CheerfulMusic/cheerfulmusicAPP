package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PayPalMembershipsTest {
    JdbcTemplate db;JdbcFencedCreditsLedger ledger;PayPalMemberships service;PayPalCheckoutGateway gateway;
    MockEnvironment env;final ObjectMapper json=new ObjectMapper();final CreatorPrincipal owner=new CreatorPrincipal("owner");
    String reference,state="APPROVAL_PENDING",sale="SALE1",transactionState="COMPLETED";boolean paid;
    int creates,cancels;long amount=990;
    final Map<String,JsonNode> history=new LinkedHashMap<>();
    Instant anchor=Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(300),paidAt=anchor.plusSeconds(20);
    Instant next=anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(ds);db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");db.execute("INSERT INTO creator VALUES('owner'),('other')");
        db.execute("CREATE TABLE creator_google_identity(creator_id VARCHAR(36))");db.execute("CREATE TABLE creator_oidc_identity(creator_id VARCHAR(36))");
        db.execute("CREATE TABLE creator_authing_identity(creator_id VARCHAR(36))");db.execute("INSERT INTO creator_oidc_identity VALUES('owner'),('other')");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__credits_ledger.sql")).execute(ds);
        db.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY,owner_id VARCHAR(36),source_type VARCHAR(24),source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))");
        db.execute("CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))");
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");db.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");db.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V68__membership_credit_periods.sql"),
            new ClassPathResource("db/migration/V69__stripe_membership_checkout.sql"),new ClassPathResource("db/migration/V78__paypal_direct_memberships.sql")).execute(ds);
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        var payments=mock(PayPalPaymentService.class);gateway=mock(PayPalCheckoutGateway.class);
        when(payments.membershipSettlementReady()).thenReturn(true);when(payments.membershipPurchasingReady(any())).thenReturn(true);when(payments.gateway()).thenReturn(gateway);
        env=new MockEnvironment().withProperty("qingfeng.paypal.merchant-id","merchant").withProperty("qingfeng.paypal.environment","sandbox")
            .withProperty("qingfeng.paypal.memberships.enabled","true").withProperty("qingfeng.paypal.memberships.basic-plan-id","P-BASIC")
            .withProperty("qingfeng.paypal.memberships.standard-plan-id","P-STANDARD").withProperty("qingfeng.paypal.memberships.premium-plan-id","P-PREMIUM");
        when(gateway.membershipPlan("P-BASIC")).thenAnswer(i->plan());
        when(gateway.createMembership(anyString(),eq("P-BASIC"),anyString())).thenAnswer(i->{creates++;reference=i.getArgument(0);return subscription();});
        when(gateway.membership("I-MEMBER")).thenAnswer(i->subscription());
        when(gateway.membershipApproval(any())).thenReturn("https://www.sandbox.paypal.com/webapps/billing/subscriptions?ba_token=fixture");
        doAnswer(i->{cancels++;state="CANCELLED";return null;}).when(gateway).cancelMembership("I-MEMBER");
        when(gateway.membershipTransactions(eq("I-MEMBER"),any(),any())).thenAnswer(i->transactions(i.getArgument(1),i.getArgument(2)));
        service=new PayPalMemberships(db,tx,payments,ledger,env);
    }
    private void settle() { db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP"); service.reconcileDue(); }
    ObjectNode plan() {
        var p=json.createObjectNode().put("id","P-BASIC").put("status","ACTIVE");
        var cycle=p.putArray("billing_cycles").addObject().put("tenure_type","REGULAR").put("total_cycles",0);
        cycle.putObject("frequency").put("interval_unit","MONTH").put("interval_count",1);
        cycle.putObject("pricing_scheme").putObject("fixed_price").put("currency_code","USD").put("value","9.90");
        return p;
    }
    @Test void inclusivePaypalTaxKeepsThePlanAtNineNinetyAndExclusiveTaxIsRejected() {
        var inclusive=plan();inclusive.putObject("taxes").put("percentage","20").put("inclusive",true);
        assertDoesNotThrow(()->PayPalMemberships.verifyPlan(inclusive,"P-BASIC",990));
        var defaultInclusive=plan();defaultInclusive.putObject("taxes").put("percentage","20");
        assertDoesNotThrow(()->PayPalMemberships.verifyPlan(defaultInclusive,"P-BASIC",990));
        var exclusive=plan();exclusive.putObject("taxes").put("percentage","20").put("inclusive",false);
        assertThrows(RuntimeException.class,()->PayPalMemberships.verifyPlan(exclusive,"P-BASIC",990));
        var invalid=plan();invalid.putObject("taxes").put("percentage","unknown").put("inclusive",true);
        assertThrows(RuntimeException.class,()->PayPalMemberships.verifyPlan(invalid,"P-BASIC",990));
        assertDoesNotThrow(()->PayPalMemberships.verifyPlan(plan(),"P-BASIC",990));
    }
    ObjectNode subscription() {
        var p=json.createObjectNode().put("id","I-MEMBER").put("plan_id","P-BASIC").put("custom_id",reference)
            .put("status",state).put("start_time",anchor.toString()).put("quantity","1");p.set("plan",plan());
        if(paid) {
            var b=p.putObject("billing_info").put("next_billing_time",next.toString());
            b.putObject("outstanding_balance").put("currency_code","USD").put("value","0.00");
            var payment=b.putObject("last_payment").put("time",paidAt.toString());
            payment.putObject("amount").put("currency_code","USD").put("value",java.math.BigDecimal.valueOf(amount,2).toPlainString());
        }
        return p;
    }
    JsonNode transactions(Instant from,Instant to) {
        var t=json.createObjectNode().put("id",sale).put("status",transactionState).put("time",paidAt.toString());
        t.putObject("amount_with_breakdown").putObject("gross_amount").put("currency_code","USD").put("value",java.math.BigDecimal.valueOf(amount,2).toPlainString());history.put(sale,t);
        var p=json.createObjectNode().put("total_pages",1);var list=p.putArray("transactions");
        for(var item:history.values()) {var at=Instant.parse(item.path("time").asString());if(!at.isBefore(from)&&!at.isAfter(to))list.add(item);}
        return p;
    }
    @Test void approvalIsNotPaymentAndRepeatedRefreshGrantsOnceThenCancelKeepsPaidPeriod() {
        assertTrue(service.available(owner));service.create(owner,"basic");
        assertEquals(0,ledger.balance("owner"));assertEquals("open",service.status(owner).get("status"));
        service.create(owner,"basic");assertEquals(1,creates);
        assertThrows(RuntimeException.class,()->service.cancel(new CreatorPrincipal("other"),reference));
        paid=true;state="ACTIVE";settle();settle();
        assertEquals(100,ledger.balance("owner"));
        assertEquals(next,ledger.membershipPeriods().active("owner").orElseThrow().end());
        assertThrows(RuntimeException.class,()->service.create(owner,"premium"));
        service.stop(owner);assertEquals(1,cancels);assertEquals(100,ledger.balance("owner"));
        assertEquals(true,service.status(owner).get("cancelAtEnd"));
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6)");assertEquals(0,ledger.balance("owner"));
    }
    @Test void wrongPlanOrPaymentCannotGrantCredits() {
        var bad=plan();
        ((ObjectNode)bad.path("billing_cycles").get(0).path("frequency")).put("interval_unit","YEAR");
        when(gateway.membershipPlan("P-BASIC")).thenReturn(bad);
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));assertEquals(0,creates);
        when(gateway.membershipPlan("P-BASIC")).thenAnswer(i->plan());service.create(owner,"basic");
        paid=true;state="ACTIVE";amount=989;
        settle();assertEquals(0,ledger.balance("owner"));
    }
    @Test void verifiedRefundRemovesMonthlyBenefitsAndNeverRestoresThemOnAStaleCompletedRead() {
        service.create(owner,"basic");paid=true;state="ACTIVE";settle();assertEquals(100,ledger.balance("owner"));
        transactionState="REFUNDED";service.verifiedEvent("PAYMENT.SALE.REFUNDED",sale,"I-MEMBER");
        assertEquals(0,ledger.balance("owner"));assertTrue(ledger.membershipPeriods().active("owner").isEmpty());
        assertFalse(service.status(owner).containsKey("paidUntil"));
        assertNotNull(service.status(owner).get("nextPurchaseAt"));
        assertEquals("processing",service.status(owner).get("status"));
        transactionState="COMPLETED";settle();assertEquals(0,ledger.balance("owner"));
    }
    @Test void otherChannelReservationAndDisabledSalesBlockNewPaypalOrders() {
        db.update("INSERT INTO stripe_membership_checkout(id,owner_id,active_owner,merchant,environment,plan_code,price_id,monthly_credits,price_minor) VALUES('stripe','owner','owner','acct','sandbox','basic','price',100,990)");
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));assertEquals(0,creates);
        db.update("UPDATE stripe_membership_checkout SET active_owner=NULL");
        env.withProperty("qingfeng.paypal.memberships.enabled","false");
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));assertEquals(0,creates);
    }
    @Test void pendingCancellationNeverReleasesTheReservationBeforePaypalConfirms() {
        service.create(owner,"basic");
        doThrow(new IllegalStateException("unconfirmed")).when(gateway).cancelMembership("I-MEMBER");
        assertFalse(service.cancel(owner,reference));
        assertEquals("cancel_requested",service.status(owner).get("status"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_checkout WHERE active_owner='owner'",Integer.class));
    }
    @Test void renewalCreatesANewPaidPeriodWithoutCarryingExpiredCreditsOrGrantingOnFailedRenewal() {
        anchor=Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS);
        paidAt=anchor.plusSeconds(20);next=anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        service.create(owner,"basic");paid=true;state="ACTIVE";settle();
        assertEquals(0,ledger.balance("owner"));
        paidAt=next.plusSeconds(20);next=next.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();sale="SALE2";
        settle();settle();
        assertEquals(100,ledger.balance("owner"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref LIKE '%SALE2'");
        state="SUSPENDED";next=next.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        settle();assertEquals(0,ledger.balance("owner"));
        assertEquals("past_due",service.status(owner).get("status"));
    }
    @Test void anOldLostCreateEntersReviewAndCanRecoverItsOriginalVerifiedContractWithoutCreatingAgain() {
        doThrow(new IllegalStateException("lost response")).when(gateway).createMembership(anyString(),anyString(),anyString());
        assertThrows(RuntimeException.class,()->service.create(owner,"basic"));
        reference=db.queryForObject("SELECT id FROM paypal_membership_checkout",String.class);
        db.update("UPDATE paypal_membership_checkout SET created_at=TIMESTAMPADD(HOUR,-49,CURRENT_TIMESTAMP)");
        assertFalse(service.cancel(owner,reference));
        assertEquals(true,service.status(owner).get("needsReview"));
        long revision=db.queryForObject("SELECT revision FROM paypal_membership_checkout",Long.class);
        assertThrows(RuntimeException.class,()->service.bindReviewedSubscription(reference,revision+1,"I-MEMBER",()->{}));
        assertThrows(RuntimeException.class,()->service.bindReviewedSubscription(reference,revision,"I-MEMBER",()->{throw new IllegalStateException("audit failed");}));
        assertNull(db.queryForObject("SELECT subscription_id FROM paypal_membership_checkout",String.class));
        service.bindReviewedSubscription(reference,revision,"I-MEMBER",()->{});
        settle();assertEquals("CANCELLED",db.queryForObject("SELECT state FROM paypal_membership_checkout",String.class));
        assertNull(db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));
        assertEquals(1,cancels);assertEquals(0,creates);assertEquals(0,ledger.balance("owner"));
    }
    @Test void membershipGetDoesNotContactPaypalOrCreateContractsWhenItsProviderIsOffline() {
        service.create(owner,"basic");clearInvocations(gateway);
        doThrow(new IllegalStateException("offline")).when(gateway).membership(anyString());
        service.refresh(owner);assertEquals("open",service.status(owner).get("status"));
        verifyNoInteractions(gateway);
    }
}
