package com.qingfeng.music.server.payment;

import java.time.*;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Regression cases for verified contract state, missing receipts and independent financial recovery. */
class SubscriptionAuditReproductionTest extends PayPalMembershipsTest {
    private void tick() { db.update("UPDATE paypal_membership_checkout SET next_check=CURRENT_TIMESTAMP");service.reconcileDue(); }
    private void activateCurrent() { service.create(owner,"basic");paid=true;state="ACTIVE";tick();assertEquals(100,ledger.balance("owner")); }
    private ObjectNode nativeCase(String state,String outcome) {
        var p=json.createObjectNode().put("dispute_id","PP-D-AUDIT").put("status",state);
        p.putObject("dispute_outcome").put("outcome_code",outcome);
        p.putArray("disputed_transactions").addObject().put("seller_transaction_id",sale);
        return p;
    }
    @Test void auditConfirmedCancellationMustNotWaitForAnAlreadyBookedReceiptLookup() {
        activateCurrent();
        doThrow(new IllegalStateException("historical receipt endpoint unavailable")).when(gateway).membershipTransactions(eq("I-MEMBER"),any(),any());
        service.stop(owner);
        assertEquals("CANCELLED",state,"Provider authenticated reads confirm cancellation");
        assertEquals(100,ledger.balance("owner"));
        assertEquals("CANCELLED",db.queryForObject("SELECT state FROM paypal_membership_checkout",String.class));
    }
    @Test void auditPeriodicReconciliationMustDiscoverAnUnnotifiedNativeDispute() {
        activateCurrent();
        var current=nativeCase("OPEN","NONE");
        var all=json.createObjectNode();all.putArray("items").addObject().put("dispute_id","PP-D-AUDIT");
        doReturn(all).when(gateway).disputesForCapture(sale);
        doReturn(current).when(gateway).retrieveDispute("PP-D-AUDIT");
        tick();
        assertEquals(0,ledger.balance("owner"),"A missing webhook must not bypass the same dispute hold applied by a delivered webhook");
    }
    @Test void auditCancelledLongLivedContractMustStillReconcileItsCurrentPaidPeriod() {
        var recentAnchor=Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(300).atZone(ZoneOffset.UTC);
        anchor=recentAnchor.minusMonths(7).toInstant();paidAt=recentAnchor.plusSeconds(20).toInstant();next=recentAnchor.plusMonths(1).toInstant();
        activateCurrent();
        db.update("UPDATE paypal_membership_checkout SET created_at=?",java.sql.Timestamp.from(anchor));
        service.stop(owner);
        assertNull(db.queryForObject("SELECT active_owner FROM paypal_membership_checkout",String.class));
        var current=nativeCase("OPEN","NONE");
        doAnswer(i->current.deepCopy()).when(gateway).retrieveDispute("PP-D-AUDIT");
        service.verifiedEvent("CUSTOMER.DISPUTE.CREATED","PP-D-AUDIT","");assertEquals(0,ledger.balance("owner"));
        current.put("status","RESOLVED");((ObjectNode)current.path("dispute_outcome")).put("outcome_code","RESOLVED_SELLER_FAVOUR");
        tick();
        assertEquals(100,ledger.balance("owner"),"An old contract has a current paid period and a known resolved case");
    }
    @Test void auditDelayedRenewalEventMustBookTheTransactionItNames() {
        anchor=Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(70,ChronoUnit.DAYS);
        paidAt=anchor.plusSeconds(20);next=anchor.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        service.create(owner,"basic");paid=true;state="ACTIVE";tick();
        db.update("UPDATE paypal_membership_checkout SET history_through=CURRENT_TIMESTAMP(6)");
        paidAt=next.plusSeconds(20);next=next.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();sale="SALE2";
        transactions(paidAt.minusSeconds(1),paidAt.plusSeconds(1)); // Native receipt exists; the webhook is delayed.
        paidAt=next.plusSeconds(20);next=next.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();sale="SALE3";tick();
        assertEquals(100,ledger.balance("owner"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
        assertTrue(service.verifiedEvent("PAYMENT.SALE.COMPLETED","SALE2","I-MEMBER"));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM paypal_membership_payment",Integer.class));
    }
}
