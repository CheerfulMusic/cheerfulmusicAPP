package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class LatestPaymentAuditReproductionTest {
    private static final class UnknownCancelledUpgrade {
        final StripeMembershipUpgradesTest fixture=new StripeMembershipUpgradesTest();
        final JdbcTemplate db;
        final StripeMembershipUpgrades flow;
        final StripeCheckoutGateway gateway;
        final MembershipCreditPeriods.Period period;
        final String id;
        UnknownCancelledUpgrade() {
            fixture.setup();ReflectionTestUtils.setField(fixture,"paid",false);
            db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
            flow=(StripeMembershipUpgrades)ReflectionTestUtils.getField(fixture,"upgrades");
            gateway=(StripeCheckoutGateway)ReflectionTestUtils.getField(fixture,"gateway");
            var original=(MembershipCreditPeriods.Period)ReflectionTestUtils.getField(fixture,"period");
            Instant start=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(2*86400);
            period=new MembershipCreditPeriods.Period(original.invoice(),original.subscription(),original.plan(),start,start.plusSeconds(30*86400),original.credits(),original.priceMinor(),original.currency());
            db.update("UPDATE membership_period SET starts_at=?,ends_at=?",java.sql.Timestamp.from(period.start()),java.sql.Timestamp.from(period.end()));
            ReflectionTestUtils.setField(fixture,"period",period);
            doThrow(new StripeCheckoutGateway.StripeRemoteException(0)).when(gateway).upgradeMembership(anyString(),anyString(),anyString(),anyLong(),anyString());
            assertThrows(RuntimeException.class,()->flow.start("owner","standard",period.invoice(),"basic"));
            id=db.queryForObject("SELECT id FROM stripe_membership_upgrade",String.class);
            db.update("UPDATE stripe_membership_upgrade SET created_at=TIMESTAMPADD(HOUR,-21,CURRENT_TIMESTAMP)");
            doThrow(new StripeCheckoutGateway.StripeRemoteException(0)).when(gateway).membershipUpgradeInvoices(anyString(),anyLong(),nullable(String.class));
            assertEquals("CANCEL_REQUESTED",flow.cancel("owner",id,period.invoice()).get("state"));
            db.update("UPDATE stripe_membership_upgrade SET next_check=CURRENT_TIMESTAMP");flow.reconcileDue();
        }
    }
    @Test void auditUnknownCancellationIntentMustSurviveATemporaryReadFailure() {
        var u=new UnknownCancelledUpgrade();
        assertEquals("CANCEL_REQUESTED",u.db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
    }
    @Test void auditRecoveredUnpaidInvoiceMustFollowThePreviouslyRequestedCancellation() {
        var u=new UnknownCancelledUpgrade();
        assertEquals("CANCEL_REQUESTED",u.db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class));
        // Finance may need an explicit review state. Its independent cancellation intent must survive it.
        u.db.update("UPDATE stripe_membership_upgrade SET state='MANUAL'");
        ReflectionTestUtils.setField(u.fixture,"submitted",true);
        JsonNode invoice=ReflectionTestUtils.invokeMethod(u.fixture,"invoice");
        var page=new ObjectMapper().createObjectNode().put("has_more",false);page.putArray("data").add(invoice);
        doReturn(page).when(u.gateway).membershipUpgradeInvoices(anyString(),anyLong(),nullable(String.class));
        u.db.update("UPDATE stripe_membership_upgrade SET next_check=CURRENT_TIMESTAMP");u.flow.reconcileDue();
        assertEquals("CLOSED",u.db.queryForObject("SELECT state FROM stripe_membership_upgrade",String.class),"The recovered unpaid invoice must be voided, rather than reoffered for payment");
    }
    @Test void auditAnExistingCheckoutMustResumeWithoutFetchingCurrentCatalogPrices() {
        var base=new MembershipCreditPeriodsTest();base.setup();
        var f=base.new PendingCheckoutCancellation();f.prepareMembership();f.enablePremium();
        var remote=new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
        doAnswer(i->{var s=f.openSession(i.getArgument(0),"cs_audit_saved");remote.set(s);return s;})
            .when(f.gateway).membershipCheckout(anyString(),eq("price_Premium"),anyLong());
        var original=f.service.create(f.owner,"premium");
        doAnswer(i->remote.get().deepCopy()).when(f.gateway).retrieveSession("cs_audit_saved");
        doThrow(new StripeCheckoutGateway.StripeRemoteException(0)).when(f.gateway).membershipPrice("price_Premium");
        assertEquals(original,assertDoesNotThrow(()->f.service.create(f.owner,"premium")),"Current Price API availability must not prevent resuming a saved, owner-verified Checkout");
    }
}
