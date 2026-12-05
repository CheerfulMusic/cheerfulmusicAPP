package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

class StripeMembershipUpgradesTest {
    private JdbcTemplate db;
    private JdbcFencedCreditsLedger ledger;
    private StripeMembershipUpgrades upgrades;
    private StripeCheckoutGateway gateway;
    private final ObjectMapper json=new ObjectMapper();
    private MembershipCreditPeriods.Period period;
    private static final String SCOPE="acct_upgrade:sandbox:";
    private boolean submitted,paid=true,taxed,cancelAtEnd,voided;
    private int voidWrites;
    private int providerWrites;
    private long charged=1600;
    private long refunded;

    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(ds);
        db.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");
        db.execute("INSERT INTO creator VALUES('owner')");
        db.execute("CREATE TABLE credit_account(owner_id VARCHAR(36) PRIMARY KEY,balance BIGINT,updated_at TIMESTAMP(6))");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__credits_ledger.sql")).execute(ds);
        db.execute("""
            CREATE TABLE p0_credit_batch(reference VARCHAR(160) PRIMARY KEY,owner_id VARCHAR(36),source_type VARCHAR(24),
              source_id VARCHAR(160),original BIGINT,consumed BIGINT DEFAULT 0,adjusted BIGINT DEFAULT 0,held BIGINT DEFAULT 0,
              status VARCHAR(16) DEFAULT 'ACTIVE',created_at TIMESTAMP(6))
            """);
        db.execute("CREATE TABLE p0_credit_allocation(debit_reference VARCHAR(160),batch_reference VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,restored TINYINT,PRIMARY KEY(debit_reference,batch_reference))");
        db.execute("CREATE TABLE p0_credit_writer_policy(id INT PRIMARY KEY,protocol INT,epoch VARCHAR(40))");
        db.execute("INSERT INTO p0_credit_writer_policy VALUES(1,3,'isolated')");
        db.execute("CREATE TABLE p0_credit_cutover_state(id INT PRIMARY KEY,status VARCHAR(16))");
        db.execute("INSERT INTO p0_credit_cutover_state VALUES(1,'ACTIVE')");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V68__membership_credit_periods.sql"),
            new ClassPathResource("db/migration/V76__stripe_membership_upgrades.sql"),
            new ClassPathResource("db/migration/V79__membership_recovery.sql")).execute(ds);
        db.execute("""
            CREATE TABLE stripe_membership_checkout(id VARCHAR(36),owner_id VARCHAR(36),active_owner VARCHAR(36),
              merchant VARCHAR(80),environment VARCHAR(16),subscription_id VARCHAR(128),customer_id VARCHAR(128),
              status VARCHAR(24),cancel_at_end BOOLEAN)
            """);
        db.update("INSERT INTO stripe_membership_checkout VALUES('attempt','owner','owner','acct_upgrade','sandbox','sub_member','cus_member','active',FALSE)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V78__paypal_direct_memberships.sql"),new ClassPathResource("db/migration/V80__membership_financial_reconciliation.sql"),new ClassPathResource("db/migration/V82__membership_recovery_intents.sql")).execute(ds);
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        Instant start=Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(300);
        period=new MembershipCreditPeriods.Period(SCOPE+"in_first",SCOPE+"sub_member","basic",start,start.plusSeconds(2592000),100,990,"USD");
        ledger.membershipPeriods().open("owner",period);
        ledger.debitDownload("owner",100,"already-used");
        gateway=mock(StripeCheckoutGateway.class);
        when(gateway.merchantId()).thenReturn("acct_upgrade");
        when(gateway.environment()).thenReturn("sandbox");
        when(gateway.subscription("sub_member")).thenAnswer(i->subscription());
        when(gateway.membershipPrice("price_standard")).thenReturn(json.readTree("""
            {"id":"price_standard","active":true,"currency":"usd","unit_amount":2590,"livemode":false,"tax_behavior":"inclusive","metadata":{"qf_tax_policy":"inclusive_v1"},
             "recurring":{"interval":"month","interval_count":1,"usage_type":"licensed"}}
            """));
        when(gateway.membershipPrice("price_basic")).thenReturn(json.readTree("""
            {"id":"price_basic","tax_behavior":"inclusive","metadata":{"qf_tax_policy":"inclusive_v1"}}
            """));
        when(gateway.previewMembershipUpgrade(anyString(),anyString(),anyString(),anyLong(),anyString()))
            .thenAnswer(i->{var v=invoice().put("total",charged).put("amount_due",charged); if(!taxed){v.put("total_excluding_tax",charged);v.putArray("total_taxes");for(var l:v.path("lines").path("data"))((ObjectNode)l).putArray("taxes");}return v;});
        when(gateway.upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString())).thenAnswer(i->{
            providerWrites++;submitted=true;return subscription();
        });
        when(gateway.membershipInvoice("in_upgrade")).thenAnswer(i->invoice());
        when(gateway.voidMembershipInvoice("in_upgrade")).thenAnswer(i->{voidWrites++;voided=true;return invoice();});
        when(gateway.membershipInvoice("in_first")).thenReturn(json.createObjectNode().put("billing_reason","subscription_create"));
        when(gateway.retrievePaymentIntent("pi_upgrade")).thenAnswer(i->{
            var intent=json.createObjectNode().put("id","pi_upgrade").put("customer","cus_member").put("livemode",false)
                .put("currency","usd").put("status","succeeded").put("amount_received",charged);
            intent.set("latest_charge",json.createObjectNode().put("object","charge").put("id","ch_upgrade").put("payment_intent","pi_upgrade")
                .put("customer","cus_member").put("status","succeeded").put("currency","usd").put("livemode",false)
                .put("amount",charged).put("amount_captured",charged).put("paid",true).put("captured",true)
                .put("amount_refunded",refunded).put("disputed",false));
            return intent;
        });
        upgrades=new StripeMembershipUpgrades(db,tx,gateway,ledger,new MockEnvironment()
            .withProperty("qingfeng.stripe.memberships.basic-price-id","price_basic")
            .withProperty("qingfeng.stripe.memberships.standard-price-id","price_standard")
            .withProperty("qingfeng.stripe.memberships.premium-price-id","price_premium"));
    }

    @Test void aVerifiedFullRefundWithdrawsOnlyTheUpgradeCredits() {
        upgrades.start("owner","standard",period.invoice(),"basic");
        assertEquals(200,ledger.balance("owner"));
        refunded=1600;
        var refund=json.createObjectNode().put("id","re_upgrade").put("object","refund").put("charge","ch_upgrade")
            .put("payment_intent","pi_upgrade").put("amount",1600).put("currency","usd").put("livemode",false).put("status","succeeded");
        var page=json.createObjectNode().put("object","list").put("has_more",false);
        page.putArray("data").add(refund);
        when(gateway.refundsForCharge("ch_upgrade")).thenReturn(page);
        upgrades.invoice(invoice(),"refund.updated",refund).apply().run();
        assertEquals(0,ledger.balance("owner"));
        assertTrue(ledger.membershipPeriods().active("owner").isPresent());
        upgrades.invoice(invoice(),"refund.updated",refund).apply().run();
        assertEquals(0,ledger.balance("owner"));
    }

    private JsonNode subscription() {
        var sub=json.createObjectNode().put("id","sub_member").put("customer","cus_member").put("livemode",false)
            .put("status","active").put("cancel_at_period_end",cancelAtEnd).put("latest_invoice",submitted?"in_upgrade":"in_first");
        sub.putObject("metadata").put("qf_membership","attempt");
        sub.putNull("pending_update");
        var items=sub.putObject("items").put("has_more",false).putArray("data");
        var item=items.addObject().put("id","si_member").put("quantity",1)
            .put("current_period_start",period.start().getEpochSecond()).put("current_period_end",period.end().getEpochSecond());
        item.putObject("price").put("id",submitted&&paid&&!voided?"price_standard":"price_basic");
        return sub;
    }

    private ObjectNode invoice() {
        var invoice=json.createObjectNode().put("id","in_upgrade").put("customer","cus_member").put("livemode",false)
            .put("currency","usd").put("amount_paid",paid?charged:0).put("amount_remaining",paid||voided?0:charged)
            .put("status",voided?"void":paid?"paid":"open").put("billing_reason","subscription_update")
            .put("created",Instant.now().getEpochSecond()).put("hosted_invoice_url","https://invoice.stripe.com/i/upgrade");
        var parent=invoice.putObject("parent").putObject("subscription_details");
        parent.put("subscription","sub_member").putObject("metadata").put("qf_membership","attempt");
        var lines=invoice.putObject("lines").put("has_more",false).putArray("data");
        for(int index=0;index<2;index++) {
            var line=lines.addObject().put("amount",index==0?-990:2590);
            line.putObject("pricing").putObject("price_details").put("price",index==0?"price_basic":"price_standard");
            line.putObject("parent").putObject("subscription_item_details").put("proration",true);
            line.putObject("period").put("start",period.start().getEpochSecond()).put("end",period.end().getEpochSecond());
        }
        var allocation=invoice.putObject("payments").put("has_more",false).putArray("data").addObject();
        allocation.put("invoice","in_upgrade").put("status","paid").put("amount_paid",charged).put("livemode",false).put("currency","usd");
        allocation.putObject("payment").put("type","payment_intent").put("payment_intent","pi_upgrade");
        if(taxed) {
            invoice.put("total",1920).put("amount_due",1920).put("subtotal",1600).put("subtotal_excluding_tax",1600).put("total_excluding_tax",1600);
            invoice.putArray("total_taxes").addObject().put("amount",320).put("tax_behavior","exclusive");
            ((ObjectNode)lines.get(0)).putArray("taxes").addObject().put("amount",-198).put("tax_behavior","exclusive");
            ((ObjectNode)lines.get(1)).putArray("taxes").addObject().put("amount",518).put("tax_behavior","exclusive");
        }
        return invoice;
    }

    @Test void paysFullDifferenceOnceAndPreservesExpiryAndHistoricalPeriod() {
        var result=upgrades.start("owner","standard",period.invoice(),"basic");
        assertEquals("PAID",result.get("state"));
        assertEquals(200,ledger.balance("owner"));
        assertEquals(period,ledger.membershipPeriods().active("owner").orElseThrow());
        assertEquals("standard",upgrades.currentPlan("owner",period));
        verify(gateway).upgradeMembership(eq("sub_member"),eq("si_member"),eq("price_standard"),eq(period.start().getEpochSecond()),anyString());
        upgrades.invoice(invoice(),"",invoice()).apply().run();
        assertEquals(200,ledger.balance("owner"));
        assertEquals(1,providerWrites);
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic"));
        var renewal=upgrades.invoicedPlan("attempt","price_standard");
        assertEquals(2590,renewal.priceMinor());
        assertEquals(300,renewal.credits());
    }

    @Test void unpaidUpgradeCanResumeWithoutDoubleChargingAndExpiresWithOriginalPeriod() {
        paid=false;
        assertEquals("PENDING",upgrades.start("owner","standard",period.invoice(),"basic").get("state"));
        assertEquals(0,ledger.balance("owner"));
        assertEquals("PENDING",upgrades.start("owner","standard",period.invoice(),"basic").get("state"));
        assertEquals(1,providerWrites);
        paid=true;
        db.update("UPDATE stripe_membership_upgrade SET next_check=CURRENT_TIMESTAMP");
        upgrades.reconcileDue();
        assertEquals(200,ledger.balance("owner"));
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE invoice_ref=?",period.invoice());
        assertEquals(0,ledger.balance("owner"));
        upgrades.invoice(invoice(),"",invoice()).apply().run();
        assertEquals(0,ledger.balance("owner"));
    }

    @Test void wrongQuoteOrPeriodCannotChargeAndForgedSettlementCannotGrant() {
        charged=1599;
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic"));
        assertEquals(0,providerWrites);
        charged=1600;
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard","other-period","basic"));
        paid=false;
        upgrades.start("owner","standard",period.invoice(),"basic");
        paid=true;charged=1599;
        assertThrows(RuntimeException.class,()->upgrades.invoice(invoice(),"",invoice()));
        assertEquals(0,ledger.balance("owner"));
    }

    @Test void newUpgradeCannotAddTaxAboveThePublishedSixteenDollarDifference() {
        taxed=true;charged=1920;
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic",null,true));
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic",1920L,false));
        assertEquals(0,providerWrites);
        assertEquals(0,ledger.balance("owner"));
    }

    @Test void ownerCanCancelALegacyTaxAddedUpgradeWithoutLosingTheOriginalMembership() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        charged=1920;taxed=true;db.update("UPDATE stripe_membership_upgrade SET total_minor=1920");
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        assertEquals(true,upgrades.status("owner",true).get("legacyPending"));
        assertEquals("CLOSED",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals("CLOSED",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals(1,voidWrites);assertEquals(1,providerWrites);assertEquals(0,ledger.balance("owner"));
        assertEquals(period,ledger.membershipPeriods().active("owner").orElseThrow());
        assertEquals(false,upgrades.status("owner",true).get("pending"));
    }

    @Test void cancellationIsOwnerScopedAndCannotVoidAnotherUsersUpgrade() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);clearInvocations(gateway);
        assertEquals(404,assertThrows(org.springframework.web.server.ResponseStatusException.class,
            ()->upgrades.cancel("someone-else",id,period.invoice())).getStatusCode().value());
        verify(gateway,never()).voidMembershipInvoice(anyString());verify(gateway,never()).membershipInvoice(anyString());
        verify(gateway,never()).subscription(anyString());verify(gateway,never()).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
    }

    @Test void aPaymentWinningTheCancellationRaceKeepsThePaidUpgradeAndGrantsOnce() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        doAnswer(i->{paid=true;throw new StripeCheckoutGateway.StripeRemoteException(400);}).when(gateway).voidMembershipInvoice("in_upgrade");
        assertEquals("PAID",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals("PAID",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals(200,ledger.balance("owner"));assertEquals(1,providerWrites);
    }

    @Test void uncertainVoidingKeepsTheReservationAndTheWorkerRetriesOnlyCancellation() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        doThrow(new StripeCheckoutGateway.StripeRemoteException(0)).when(gateway).voidMembershipInvoice("in_upgrade");
        assertEquals("CANCEL_REQUESTED",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals("owner",db.queryForObject("SELECT active_owner FROM stripe_membership_upgrade",String.class));
        assertTrue(db.queryForObject("SELECT next_check FROM stripe_membership_upgrade",java.sql.Timestamp.class).toInstant().isAfter(Instant.now().plusSeconds(60)));
        upgrades.reconcileDue();verify(gateway,times(1)).voidMembershipInvoice("in_upgrade");
        doAnswer(i->{voided=true;return invoice();}).when(gateway).voidMembershipInvoice("in_upgrade");
        db.update("UPDATE stripe_membership_upgrade SET next_check=CURRENT_TIMESTAMP");
        upgrades.reconcileDue();assertEquals("CLOSED",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        assertEquals(1,providerWrites);assertEquals(0,ledger.balance("owner"));
    }

    @Test void cancellingAnUnknownCreateNeverStartsAnotherChargeOrReleasesBeforeACompleteLateScan() {
        doThrow(new IllegalStateException("lost response")).when(gateway).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic"));
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        var empty=json.createObjectNode().put("has_more",false);empty.putArray("data");
        when(gateway.membershipUpgradeInvoices(anyString(),anyLong(),isNull())).thenReturn(empty);
        assertEquals("CANCEL_REQUESTED",upgrades.cancel("owner",id,period.invoice()).get("state"));
        assertEquals("owner",db.queryForObject("SELECT active_owner FROM stripe_membership_upgrade",String.class));
        db.update("UPDATE stripe_membership_upgrade SET created_at=TIMESTAMPADD(HOUR,-21,CURRENT_TIMESTAMP),next_check=CURRENT_TIMESTAMP");
        upgrades.reconcileDue();assertEquals("CLOSED",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        verify(gateway,times(1)).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
    }

    @Test void inclusiveUpgradeShowsTaxInsideTheSixteenDollarTotal() {
        var v=invoice().put("total",1600).put("amount_due",1600).put("total_excluding_tax",1333);
        v.putArray("total_taxes").addObject().put("tax_behavior","inclusive").put("amount",267);
        var lines=v.path("lines").path("data");
        ((ObjectNode)lines.get(0)).putArray("taxes").addObject().put("tax_behavior","inclusive").put("amount",-165);
        ((ObjectNode)lines.get(1)).putArray("taxes").addObject().put("tax_behavior","inclusive").put("amount",432);
        when(gateway.previewMembershipUpgrade(anyString(),anyString(),anyString(),anyLong(),anyString())).thenReturn(v);
        var quote=upgrades.start("owner","standard",period.invoice(),"basic",null,true);
        assertEquals(1600L,quote.get("amountMinor"));assertEquals(267L,quote.get("taxMinor"));
        assertEquals(true,quote.get("taxIncluded"));assertEquals(0,providerWrites);
        assertEquals("PAID",upgrades.start("owner","standard",period.invoice(),"basic",1600L,false).get("state"));
        assertEquals(200,ledger.balance("owner"));
        assertEquals(1600L,db.queryForObject("SELECT total_minor FROM stripe_membership_upgrade",Long.class));
    }

    @Test void cancelledRenewalCanUpgradeWithoutReenablingRenewal() {
        cancelAtEnd=true;db.update("UPDATE stripe_membership_checkout SET cancel_at_end=TRUE");
        assertEquals("PAID",upgrades.start("owner","standard",period.invoice(),"basic").get("state"));
        assertEquals(true,db.queryForObject("SELECT cancel_at_end FROM stripe_membership_checkout",Boolean.class));
        assertEquals(period.end(),ledger.membershipPeriods().active("owner").orElseThrow().end());
    }

    @Test void statusNeverCallsProviderWhenAnUpgradeIsPending() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        clearInvocations(gateway);
        doThrow(new IllegalStateException("provider offline")).when(gateway).membershipInvoice(anyString());
        assertEquals(true,upgrades.status("owner",true).get("pending"));
        verify(gateway,never()).membershipInvoice(anyString());
        verify(gateway,never()).subscription(anyString());
        verify(gateway,never()).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
        assertTrue(ledger.membershipPeriods().active("owner").isPresent());
    }

    @Test void expiredUnknownCreationEntersReviewAndCanBindAuthenticatedOriginalInvoice() {
        doThrow(new IllegalStateException("lost response")).when(gateway).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic"));
        db.update("UPDATE stripe_membership_upgrade SET created_at=TIMESTAMPADD(HOUR,-21,CURRENT_TIMESTAMP),next_check=CURRENT_TIMESTAMP");
        upgrades.reconcileDue();
        assertEquals(true,upgrades.status("owner",true).get("needsReview"));
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        long revision=db.queryForObject("SELECT revision FROM stripe_membership_upgrade",Long.class);
        submitted=true;
        upgrades.bindReviewedInvoice(id,revision,"in_upgrade");
        upgrades.reconcileDue();assertEquals(200,ledger.balance("owner"));assertEquals(0,providerWrites);
    }

    @Test void completeProviderScanClosesAbsentOldOperationWithoutCreatingAnotherCharge() {
        doThrow(new IllegalStateException("lost response")).when(gateway).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
        assertThrows(RuntimeException.class,()->upgrades.start("owner","standard",period.invoice(),"basic"));
        db.update("UPDATE stripe_membership_upgrade SET created_at=TIMESTAMPADD(HOUR,-21,CURRENT_TIMESTAMP),next_check=CURRENT_TIMESTAMP");
        var empty=json.createObjectNode().put("has_more",false);empty.putArray("data");
        when(gateway.membershipUpgradeInvoices(anyString(),anyLong(),isNull())).thenReturn(empty);
        upgrades.reconcileDue();
        assertEquals("CLOSED",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_upgrade",String.class));
        assertEquals(0,providerWrites);
    }

    @Test void financeCanOnlyCloseAnAuthenticatedUnpaidUpgradeAfterProviderVoidConfirmation() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        String id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
        long revision=db.queryForObject("SELECT revision FROM stripe_membership_upgrade",Long.class);
        assertThrows(RuntimeException.class,()->upgrades.voidReviewedInvoice(id,revision,"in_other",()->{}));
        int[] audited={0};
        doAnswer(i->{
            assertEquals(1,audited[0]);
            var voided=invoice().put("status","void");
            when(gateway.membershipInvoice("in_upgrade")).thenReturn(voided);
            return voided;
        }).when(gateway).voidMembershipInvoice("in_upgrade");
        upgrades.voidReviewedInvoice(id,revision,"in_upgrade",()->audited[0]++);
        assertEquals("CLOSED",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_upgrade",String.class));
        assertEquals(0,ledger.balance("owner"));verify(gateway).voidMembershipInvoice("in_upgrade");
    }
    @Test void successfulUpgradeIgnoresCanceledPaymentAttemptsButNeverAcceptsMultiplePaidAllocations() {
        var mixed=invoice();((tools.jackson.databind.node.ArrayNode)mixed.path("payments").path("data")).addObject().put("status","canceled");
        doReturn(mixed).when(gateway).membershipInvoice("in_upgrade");
        assertEquals("PAID",upgrades.start("owner","standard",period.invoice(),"basic").get("state"));assertEquals(200,ledger.balance("owner"));
        upgrades.invoice(mixed,"",mixed).apply().run();assertEquals(200,ledger.balance("owner"));
        ((tools.jackson.databind.node.ArrayNode)mixed.path("payments").path("data")).add(mixed.path("payments").path("data").get(0).deepCopy());
        assertThrows(RuntimeException.class,()->upgrades.invoice(mixed,"",mixed));assertEquals(200,ledger.balance("owner"));
    }
    @Test void aManualExpiredInvoiceClosesAfterProviderVoidWithoutAnyAdditionalUpgradeWrite() {
        paid=false;upgrades.start("owner","standard",period.invoice(),"basic");
        db.update("UPDATE stripe_membership_upgrade SET ends_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP),next_check=CURRENT_TIMESTAMP");
        upgrades.reconcileDue();assertEquals("MANUAL",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        int writes=providerWrites;doReturn(invoice().put("status","void")).when(gateway).membershipInvoice("in_upgrade");
        db.update("UPDATE stripe_membership_upgrade SET next_check=CURRENT_TIMESTAMP");upgrades.reconcileDue();
        assertEquals("CLOSED",db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));assertNull(db.queryForObject("SELECT active_owner FROM stripe_membership_upgrade",String.class));
        assertEquals(writes,providerWrites);assertEquals(0,ledger.balance("owner"));
    }
    private void historySchema() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V75__stripe_membership_payment.sql")).execute(db.getDataSource());
        db.execute("ALTER TABLE stripe_membership_checkout ADD COLUMN plan_code VARCHAR(40) DEFAULT 'basic'");
        db.execute("ALTER TABLE stripe_membership_checkout ADD COLUMN price_minor BIGINT DEFAULT 990");
        db.execute("ALTER TABLE stripe_membership_checkout ADD COLUMN monthly_credits BIGINT DEFAULT 100");
        db.execute("ALTER TABLE stripe_membership_checkout ADD COLUMN created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
    }
    @Test void aClosedWarningAndAWonDisputeArePaidInHistoryWhileAnOpenCaseRemainsUnderReview() {
        upgrades.start("owner","standard",period.invoice(),"basic");historySchema();
        var intent=(ObjectNode)gateway.retrievePaymentIntent("pi_upgrade");((ObjectNode)intent.path("latest_charge")).put("disputed",true);
        doReturn(intent).when(gateway).retrievePaymentIntent("pi_upgrade");
        var page=json.createObjectNode().put("object","list").put("has_more",false);
        var dispute=page.putArray("data").addObject().put("object","dispute").put("id","du_closed").put("status","warning_closed")
            .put("charge","ch_upgrade").put("payment_intent","pi_upgrade").put("amount",1600).put("currency","usd").put("livemode",false);
        doReturn(page).when(gateway).disputesForCharge("ch_upgrade");
        var controller=new MembershipBillsController(db);var owner=new com.qingfeng.music.server.security.CreatorPrincipal("owner");
        for(String state:new String[]{"warning_closed","won","under_review"}) {
            dispute.put("status",state);upgrades.invoice(invoice(),"",invoice()).apply().run();
            assertEquals("under_review".equals(state)?"REVIEW":"PAID",controller.list(owner,0).items().stream().filter(b->b.kind().equals("UPGRADE")).findFirst().orElseThrow().state());
            String matching="under_review".equals(state)?"pending":"paid",other="under_review".equals(state)?"paid":"pending";
            assertTrue(controller.list(owner,0,true,matching).items().stream().anyMatch(b->b.kind().equals("UPGRADE")));
            assertTrue(controller.list(owner,0,true,other).items().stream().noneMatch(b->b.kind().equals("UPGRADE")));
        }
    }
}
