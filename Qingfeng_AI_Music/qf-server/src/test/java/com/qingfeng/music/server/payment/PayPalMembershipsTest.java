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
    JdbcTemplate db;JdbcFencedCreditsLedger ledger;PayPalMemberships service;PayPalCheckoutGateway gateway;PayPalPaymentService payments;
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
            new ClassPathResource("db/migration/V69__stripe_membership_checkout.sql"),new ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),new ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),new ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql")).execute(ds);
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        payments=mock(PayPalPaymentService.class);gateway=mock(PayPalCheckoutGateway.class);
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

    private ObjectNode dispute(String id,String status,String outcome) {
        var dispute=json.createObjectNode().put("dispute_id",id).put("status",status);
        dispute.putObject("dispute_outcome").put("outcome_code",outcome);
        dispute.putArray("disputed_transactions").addObject().put("seller_transaction_id",sale);
        return dispute;
    }
    private void activate(){service.create(owner,"basic");paid=true;state="ACTIVE";settle();assertEquals(100,ledger.balance("owner"));}
    @Test void sellerWonDisputePreservesBenefitsAndResolvesAnEarlierHoldWithoutGrantingAgain() {
        activate();ledger.debit("owner",20,"used-before-dispute");
        var current=dispute("PP-D-CASE","WAITING_FOR_SELLER_RESPONSE","NONE");
        doAnswer(i->current.deepCopy()).when(gateway).retrieveDispute("PP-D-CASE");
        service.verifiedEvent("CUSTOMER.DISPUTE.CREATED","PP-D-CASE","");assertEquals(0,ledger.balance("owner"));
        current.put("status","RESOLVED");((ObjectNode)current.path("dispute_outcome")).put("outcome_code","RESOLVED_SELLER_FAVOUR");
        service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-CASE","");
        assertEquals(80,ledger.balance("owner"));assertTrue(service.status(owner).containsKey("paidUntil"));
        settle();assertEquals(80,ledger.balance("owner"));assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
    @Test void aResolvedDisputeCannotUndoARealRefundEvenIfLaterTransactionReadsAreStale() {
        activate();transactionState="REFUNDED";settle();assertEquals(0,ledger.balance("owner"));
        transactionState="COMPLETED";
        doReturn(dispute("PP-D-WON","RESOLVED","RESOLVED_SELLER_FAVOUR")).when(gateway).retrieveDispute("PP-D-WON");
        service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-WON","");assertEquals(0,ledger.balance("owner"));
        assertEquals(true,db.queryForObject("SELECT unfunded FROM paypal_membership_payment",Boolean.class));
    }
    @Test void allKnownDisputesMustClearAndPeriodicReadsCanRecoverAMissedResolvedWebhook() {
        activate();var first=dispute("PP-D-FIRST","OPEN","NONE");var second=dispute("PP-D-SECOND","OPEN","NONE");
        doAnswer(i->first.deepCopy()).when(gateway).retrieveDispute("PP-D-FIRST");doAnswer(i->second.deepCopy()).when(gateway).retrieveDispute("PP-D-SECOND");
        service.verifiedEvent("CUSTOMER.DISPUTE.CREATED","PP-D-FIRST","");service.verifiedEvent("CUSTOMER.DISPUTE.CREATED","PP-D-SECOND","");
        first.put("status","RESOLVED");((ObjectNode)first.path("dispute_outcome")).put("outcome_code","RESOLVED_SELLER_FAVOUR");
        settle();assertEquals(0,ledger.balance("owner"));
        second.put("status","RESOLVED");((ObjectNode)second.path("dispute_outcome")).put("outcome_code","CANCELED_BY_BUYER");
        settle();assertEquals(100,ledger.balance("owner"));
    }
    @Test void unrelatedNativeCasesCannotChangeAnotherOwnersFunding() {
        activate();var wrong=dispute("PP-D-OTHER","RESOLVED","RESOLVED_SELLER_FAVOUR");
        ((ObjectNode)wrong.path("disputed_transactions").get(0)).put("seller_transaction_id","OTHER-SALE");
        doReturn(wrong).when(gateway).retrieveDispute("PP-D-OTHER");
        assertFalse(service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-OTHER",""));
        var tx=new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
        var funding=new PayPalMembershipFunds(db,tx,gateway,ledger.membershipPeriods(),"merchant","sandbox");
        assertThrows(RuntimeException.class,()->funding.reconcile(sale,"PP-D-OTHER"));assertEquals(100,ledger.balance("owner"));
    }
    @Test void verifiedRenewalSettlesEvenWhenAnOldTransactionLookupFailsPermanently() {
        anchor=Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS);paidAt=anchor.plusSeconds(20);next=anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        service.create(owner,"basic");paid=true;state="ACTIVE";settle();assertEquals(0,ledger.balance("owner"));
        paidAt=next.plusSeconds(20);next=next.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();sale="SALE2";
        doAnswer(i->{Instant from=i.getArgument(1);if(from.isBefore(anchor.plusSeconds(21)))throw new IllegalStateException("old receipt unavailable");return transactions(from,i.getArgument(2));})
            .when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        settle();assertEquals(100,ledger.balance("owner"));assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        settle();assertEquals(100,ledger.balance("owner"));
    }
    private void backlog(Instant first,int months) {
        anchor=first;paidAt=first.plusSeconds(20);next=first.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        service.create(owner,"basic");paid=true;state="ACTIVE";
        for(int month=0;month<months;month++) {
            sale="SALE"+(month+1);paidAt=anchor.atZone(ZoneOffset.UTC).plusMonths(month).toInstant().plusSeconds(20);
            next=anchor.atZone(ZoneOffset.UTC).plusMonths(month+1).toInstant();
            transactions(paidAt,paidAt);
        }
    }
    @Test void lateAndRepeatedNotificationsRecoverEveryMissedPeriodWithoutRevivingExpiredCredits() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(70,ChronoUnit.DAYS),3);
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE2","I-MEMBER"));
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        service=new PayPalMemberships(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),payments,ledger,env);
        settle();assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE2","I-MEMBER"));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(100,ledger.balance("owner"));
        assertEquals(anchor,db.queryForObject("SELECT starts_at FROM membership_period WHERE invoice_ref LIKE '%SALE1'",java.sql.Timestamp.class).toInstant());
        assertEquals(anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant(),db.queryForObject("SELECT ends_at FROM membership_period WHERE invoice_ref LIKE '%SALE1'",java.sql.Timestamp.class).toInstant());
    }
    @Test void historyFailurePreservesNewReceiptsAndRetriesTheMissingWindowAfterRestart() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(70,ChronoUnit.DAYS),3);
        var offline=new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(i->{Instant from=i.getArgument(1);if(from.equals(anchor)&&offline.get())throw new IllegalStateException("history unavailable");return transactions(from,i.getArgument(2));})
            .when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        settle();assertEquals(100,ledger.balance("owner"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE2","I-MEMBER"));
        offline.set(false);
        service=new PayPalMemberships(db,new TransactionTemplate(new JdbcTransactionManager(db.getDataSource())),payments,ledger,env);
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertEquals(100,ledger.balance("owner"));
    }
    @Test void calendarBackfillPreservesMonthEndAnchorsAndHalfOpenTransactionWindows() {
        backlog(LocalDate.of(Year.now(ZoneOffset.UTC).getValue()-1,1,31).atStartOfDay(ZoneOffset.UTC).toInstant(),3);
        // The provider includes an exact end-boundary transaction in both adjacent query responses.
        ((ObjectNode)history.get("SALE2")).put("time",anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant().toString());
        settle();settle();
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        for(int month=0;month<3;month++) {
            var period=db.queryForMap("SELECT starts_at,ends_at FROM membership_period WHERE invoice_ref=?","paypal:merchant:sandbox:SALE"+(month+1));
            assertEquals(anchor.atZone(ZoneOffset.UTC).plusMonths(month).toInstant(),((java.sql.Timestamp)period.get("starts_at")).toInstant());
            assertEquals(anchor.atZone(ZoneOffset.UTC).plusMonths(month+1).toInstant(),((java.sql.Timestamp)period.get("ends_at")).toInstant());
        }
        assertEquals(0,ledger.balance("owner"));
    }
    @Test void invalidHistoricalMoneyCannotBeRecordedOrAcknowledgedAsCompleted() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS),2);
        var gross=(ObjectNode)history.get("SALE1").path("amount_with_breakdown").path("gross_amount");
        for(String invalid:List.of("amount","currency")) {
            gross.put("value",invalid.equals("amount")?"9.89":"9.90");gross.put("currency_code",invalid.equals("currency")?"EUR":"USD");
            assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
            assertEquals(100,ledger.balance("owner"));
        }
        gross.put("value","9.90").put("currency_code","USD");
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","UNKNOWN","I-MEMBER"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
    @Test void ambiguousOrTruncatedHistoricalWindowsRemainPendingUntilCompleteEvidenceArrives() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS),2);
        history.put("DUPLICATE",history.get("SALE1").deepCopy());((ObjectNode)history.get("DUPLICATE")).put("id","DUPLICATE");
        assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        history.remove("DUPLICATE");
        doAnswer(i->{var page=(ObjectNode)transactions(i.getArgument(1),i.getArgument(2));if(anchor.equals(i.getArgument(1)))page.put("total_pages",2);return page;})
            .when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        doAnswer(i->transactions(i.getArgument(1),i.getArgument(2))).when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
    }
    @Test void staleHistoryObservationCannotCommitAcrossAConcurrentCheckoutChange() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS),2);
        doAnswer(i->{if(anchor.equals(i.getArgument(1)))db.update("UPDATE paypal_membership_checkout SET revision=revision+1");return transactions(i.getArgument(1),i.getArgument(2));})
            .when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        assertThrows(RuntimeException.class,()->service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        doAnswer(i->transactions(i.getArgument(1),i.getArgument(2))).when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE1","I-MEMBER"));
        assertEquals(100,ledger.balance("owner"));
    }
    @Test void backfilledRefundedReceiptRetainsItsFundingHold() {
        backlog(Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(40,ChronoUnit.DAYS),2);
        ((ObjectNode)history.get("SALE1")).put("status","REFUNDED");settle();
        assertEquals(true,db.queryForObject("SELECT unfunded FROM paypal_membership_payment WHERE transaction_id='SALE1'",Boolean.class));
        assertEquals(100,ledger.balance("owner"));
        ((ObjectNode)history.get("SALE1")).put("status","COMPLETED");settle();
        assertEquals(true,db.queryForObject("SELECT unfunded FROM paypal_membership_payment WHERE transaction_id='SALE1'",Boolean.class));
    }
    @Test void aConcurrentFinancialObservationMustBeRereadBeforeItsOldResultCanApply() {
        activate();var current=dispute("PP-D-RACE","RESOLVED","RESOLVED_SELLER_FAVOUR");
        doAnswer(i->{db.update("UPDATE paypal_membership_payment SET revision=revision+1");return current;}).when(gateway).retrieveDispute("PP-D-RACE");
        assertThrows(RuntimeException.class,()->service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-RACE",""));
        assertEquals(100,ledger.balance("owner"));
        doReturn(current).when(gateway).retrieveDispute("PP-D-RACE");service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-RACE","");assertEquals(100,ledger.balance("owner"));
    }
    @Test void legacyHoldsRequireBothClosedNativeCasesAndTheOriginalCompletedSale() {
        activate();db.update("UPDATE paypal_membership_payment SET financial_evidence=NULL,unfunded=TRUE");
        ledger.membershipPeriods().setStripePaymentUnfunded("owner","paypal:merchant:sandbox:"+sale,true);
        var won=dispute("PP-D-LEGACY","RESOLVED","RESOLVED_SELLER_FAVOUR");
        doReturn(won).when(gateway).retrieveDispute("PP-D-LEGACY");
        var cases=json.createObjectNode();cases.putArray("items").addObject().put("dispute_id","PP-D-LEGACY");
        doReturn(cases).when(gateway).disputesForCapture(sale);
        var original=json.createObjectNode().put("id",sale).put("state","refunded");original.putObject("amount").put("currency","USD").put("total","9.90");
        doReturn(original).when(gateway).membershipSale(sale);
        assertThrows(RuntimeException.class,()->service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-LEGACY",""));assertEquals(0,ledger.balance("owner"));
        original.put("state","completed");service.verifiedEvent("CUSTOMER.DISPUTE.RESOLVED","PP-D-LEGACY","");assertEquals(100,ledger.balance("owner"));
    }
}
