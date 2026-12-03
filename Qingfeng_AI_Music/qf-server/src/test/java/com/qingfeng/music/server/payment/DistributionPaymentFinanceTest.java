package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionRepository;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DistributionPaymentFinanceTest {
    private static final String ORDER = "release", OWNER = "owner";
    private static final DistributionPaymentFinance.ReviewAccess FINANCE =
            new DistributionPaymentFinance.ReviewAccess("finance", true, false);
    protected JdbcTemplate db;
    protected DistributionService releases;
    private DistributionPayments payments;
    private DistributionPayments.Order payment;
    private DistributionPaymentFinance finance;

    @BeforeEach void isolatedOrderWithTwoEquallyPricedPlatforms() {
        var source = isolatedSource();
        db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        new ResourceDatabasePopulator(new ClassPathResource("db/distribution/V1__orders_and_payments.sql"),
                new ClassPathResource("db/distribution/V2__operations_workbench.sql"),
                new ClassPathResource("db/distribution/V4__checkout_attempts.sql"),
                new ClassPathResource("db/distribution/V5__review_and_delivery_details.sql"),
                new ClassPathResource("db/distribution/V6__channel_refunds_and_payment_checks.sql")).execute(source);
        var repository = new JdbcDistributionRepository(db, tx);
        releases = new DistributionService(repository, null, null, null, null, Clock.systemUTC(), null, null, false);
        var order = new DistributionOrder(ORDER, 0, new DistributionOrder.Recording("work", "audio", "Song", null, null),
                List.of(new DistributionOrder.Platform("spotify", 5000, DistributionOrder.Progress.WAITING_REVIEW, "", ""),
                        new DistributionOrder.Platform("apple", 5000, DistributionOrder.Progress.WAITING_REVIEW, "", "")),
                "USD", 10000, DistributionOrder.Payment.PAID, DistributionOrder.Review.DRAFT, "terms", null, null, null,
                "", List.of(), Instant.now());
        repository.insertOrRead(OWNER, "request", order, Map.of(DistributionOrder.FileKind.AUDIO,
                new DistributionRepository.Binary(new DistributionOrder.Attachment("song.wav", "audio/wav", null, null), new byte[]{1})));
        db.update("""
                INSERT INTO distribution_payment(order_id,creator_id,provider,merchant,environment,currency,amount_minor,
                  status,session_id,intent_id,created_at) VALUES(?,?,'STRIPE_SANDBOX','merchant','sandbox','USD',10000,
                  'PAID','cs_release','pi_release',CURRENT_TIMESTAMP(6))
                """, ORDER, OWNER);
        payment = new DistributionPayments.Order(ORDER, OWNER, "STRIPE_SANDBOX", "merchant", "sandbox", "USD",
                10000, "PAID", "cs_release", "pi_release", Instant.now(), null, false);
        payments = mock(DistributionPayments.class);
        when(payments.financeOrder(ORDER)).thenAnswer(call -> {
            db.queryForObject("SELECT order_id FROM distribution_payment WHERE order_id=?", String.class, ORDER);
            return payment;
        });
        when(payments.lockOrder(payment)).thenAnswer(call -> {
            db.queryForObject("SELECT order_id FROM distribution_payment WHERE order_id=? FOR UPDATE", String.class, ORDER);
            return payment;
        });
        finance = new DistributionPaymentFinance(db, tx, releases, payments);
        when(payments.verifiedRefund(eq(payment), anyString())).thenAnswer(call -> {
            String id = call.getArgument(1);
            long amount = db.queryForObject("SELECT amount_minor FROM distribution_refund WHERE refund_id=?", Long.class, id);
            boolean succeeded = "SUCCEEDED".equals(db.queryForObject("SELECT status FROM distribution_refund WHERE refund_id=?", String.class, id));
            return new DistributionPayments.RefundCheck(amount, succeeded, () -> finance.refresh(payment));
        });
    }

    protected javax.sql.DataSource isolatedSource() {
        return new DriverManagerDataSource("jdbc:h2:mem:refund_allocation_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    @Test void concurrentApplicationsForOnePlatformUseTheLatestStateAfterAcquiringTheOrderLock() throws Exception {
        var reads = new CountDownLatch(2);
        doAnswer(call -> {
            db.queryForObject("SELECT order_id FROM distribution_payment WHERE order_id=?", String.class, ORDER);
            reads.countDown();
            assertTrue(reads.await(5, TimeUnit.SECONDS));
            return payment;
        }).when(payments).financeOrder(ORDER);
        var workers = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> apply = () -> {
                try { finance.request(ORDER, "spotify", "same platform", "applicant"); return true; }
                catch (ResponseStatusException conflict) { assertEquals(409, conflict.getStatusCode().value()); return false; }
            };
            var one = workers.submit(apply);
            var two = workers.submit(apply);
            assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
        } finally { workers.shutdownNow(); }
        assertEquals(1, detail().requests().size());
    }

    @Test void allocatesAnEarlierRefundOnlyAfterIndependentReviewAndDoesNotCountItsMoneyTwice() {
        receipt("re_early", "SUCCEEDED", 5000);
        finance.refresh(payment);
        assertFalse(releases.get(OWNER, ORDER).hasFundsForDelivery());
        assertTrue(detail().channels().stream().allMatch(channel -> channel.canAllocate() && !channel.canRequest()));
        String id = request("spotify");
        assertNull(find(id).receiptId());
        assertFalse(releases.get(OWNER, ORDER).platforms().get(0).refunded());
        rejected(403, () -> finance.review(ORDER, id, true, "self", new DistributionPaymentFinance.ReviewAccess("applicant", true, false), "re_early"));
        rejected(403, () -> finance.review(ORDER, id, true, "no access", new DistributionPaymentFinance.ReviewAccess("employee", false, false), "re_early"));
        rejected(409, () -> finance.review(ORDER, id, true, "needs receipt", FINANCE));
        finance.review(ORDER, id, true, "verified original platform", FINANCE, "re_early");
        assertEquals("CONFIRMED", find(id).status());
        assertEquals("finance", find(id).reviewedBy());
        assertEquals("re_early", find(id).receiptId());
        assertEquals(5000, detail().refundedMinor());
        assertEquals(0, detail().unallocatedMinor());
        assertTrue(releases.get(OWNER, ORDER).hasFundsForDelivery());
        assertTrue(releases.get(OWNER, ORDER).platforms().get(0).refunded());
        assertFalse(releases.get(OWNER, ORDER).platforms().get(1).refunded());
        long revision = releases.get(OWNER, ORDER).revision();
        finance.confirm(ORDER, id, "re_early", FINANCE);
        finance.refresh(payment);
        assertEquals(revision, releases.get(OWNER, ORDER).revision());
        assertEquals(1, detail().receipts().size());
        String other = request("apple");
        rejected(409, () -> finance.review(ORDER, other, true, "already claimed", FINANCE, "re_early"));
        assertEquals("REQUESTED", find(other).status());
    }

    @Test void refundArrivingBetweenApplicationAndReviewCanBeExplicitlyClaimed() {
        String id = request("apple");
        receipt("re_between", "SUCCEEDED", 5000);
        finance.refresh(payment);
        rejected(409, () -> finance.review(ORDER, id, true, "ordinary approval", FINANCE));
        finance.review(ORDER, id, true, "arrival checked", FINANCE, "re_between");
        assertEquals("CONFIRMED", find(id).status());
        assertTrue(releases.get(OWNER, ORDER).platforms().get(1).refunded());
    }

    @Test void rejectionKeepsTheApplicationAuditAndLeavesTheReceiptFreeForTheCorrectPlatform() {
        receipt("re_unassigned", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String wrong = request("spotify");
        finance.review(ORDER, wrong, false, "refund belongs to Apple", FINANCE);
        assertEquals("REJECTED", find(wrong).status());
        assertEquals("refund belongs to Apple", find(wrong).reviewNote());
        assertEquals("applicant", find(wrong).requestedBy());
        assertNull(find(wrong).receiptId());
        String right = request("apple");
        finance.review(ORDER, right, true, "correct platform confirmed", FINANCE, "re_unassigned");
        assertEquals("CONFIRMED", find(right).status());
        assertFalse(releases.get(OWNER, ORDER).platforms().get(0).refunded());
        assertTrue(releases.get(OWNER, ORDER).platforms().get(1).refunded());
    }

    @Test void competingFinanceReviewersCannotClaimOneReceiptForTwoSamePricePlatforms() throws Exception {
        receipt("re_competing", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String first = request("spotify"), second = request("apple");
        var ready = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> a = () -> claim(ready, first, FINANCE);
            Callable<Boolean> b = () -> claim(ready, second, new DistributionPaymentFinance.ReviewAccess("finance2", true, false));
            var one = workers.submit(a);
            var two = workers.submit(b);
            ready.countDown();
            assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
        } finally { workers.shutdownNow(); }
        assertEquals(1, detail().requests().stream().filter(request -> "CONFIRMED".equals(request.status())).count());
        assertEquals(5000, detail().refundedMinor());
        assertEquals(0, detail().unallocatedMinor());
        assertEquals(1, releases.get(OWNER, ORDER).platforms().stream().filter(DistributionOrder.Platform::refunded).count());
        var remaining = detail().requests().stream().filter(request -> "CLAIM_REQUESTED".equals(request.status())).findFirst().orElseThrow();
        rejected(409, () -> finance.review(ORDER, remaining.id(), true, "cannot become a new refund", FINANCE));
        assertEquals("CLAIM_REQUESTED", find(remaining.id()).status());
    }

    @Test void wrongAmountOrScopeCannotBeClaimedAndFailureDoesNotApproveTheApplication() {
        String id = request("spotify");
        receipt("re_small", "SUCCEEDED", 4000);
        rejected(409, () -> finance.review(ORDER, id, true, "wrong amount", FINANCE, "re_small"));
        for (String column : List.of("merchant", "environment", "order_id")) {
            String receipt = "re_" + column;
            receipt(receipt, "SUCCEEDED", 5000);
            if (column.equals("order_id")) {
                db.update("""
                        INSERT INTO distribution_order(id,creator_id,request_key,created_at,revision,payload,audio_type,audio_data)
                        SELECT 'other',creator_id,'other',created_at,revision,payload,audio_type,audio_data FROM distribution_order WHERE id=?
                        """, ORDER);
                db.update("""
                        INSERT INTO distribution_payment(order_id,creator_id,provider,merchant,environment,currency,amount_minor,status,created_at)
                        SELECT 'other',creator_id,provider,merchant,environment,currency,amount_minor,status,created_at
                        FROM distribution_payment WHERE order_id=?
                        """, ORDER);
            }
            db.update("UPDATE distribution_refund SET " + column + "='other' WHERE refund_id=?", receipt);
            rejected(409, () -> finance.review(ORDER, id, true, "wrong scope", FINANCE, receipt));
        }
        db.update("UPDATE distribution_channel_refund SET currency='CNY' WHERE id=?", id);
        receipt("re_currency", "SUCCEEDED", 5000);
        rejected(409, () -> finance.review(ORDER, id, true, "wrong currency", FINANCE, "re_currency"));
        assertEquals("REQUESTED", find(id).status());
        assertNull(find(id).receiptId());
    }

    @Test void withdrawalBeforeApprovalKeepsTheRequestAvailableForRejection() {
        receipt("re_withdrawn", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String id = request("spotify");
        db.update("UPDATE distribution_refund SET status='FAILED' WHERE refund_id='re_withdrawn'");
        finance.refresh(payment);
        rejected(409, () -> finance.review(ORDER, id, true, "stale success", FINANCE, "re_withdrawn"));
        assertEquals("CLAIM_REQUESTED", find(id).status());
        finance.review(ORDER, id, false, "channel returned funds", FINANCE);
        assertEquals("REJECTED", find(id).status());
        assertEquals(0, detail().refundedMinor());
    }

    @Test void staleSupplierReadCannotRestoreAReceiptWithdrawnBeforeTheOrderLock() {
        receipt("re_race", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String id = request("spotify");
        var staleFact = mock(Runnable.class);
        when(payments.verifiedRefund(payment, "re_race")).thenAnswer(call -> {
            db.update("UPDATE distribution_refund SET status='FAILED' WHERE refund_id='re_race'");
            finance.refresh(payment);
            return new DistributionPayments.RefundCheck(5000, true, staleFact);
        });
        rejected(409, () -> finance.review(ORDER, id, true, "stale supplier fact", FINANCE, "re_race"));
        verifyNoInteractions(staleFact);
        assertEquals("FAILED", detail().receipts().get(0).status());
        assertEquals("CLAIM_REQUESTED", find(id).status());
    }

    @Test void aProvenFundsReturnCommitsEvenWhenTheReceiptAllocationIsRefused() {
        receipt("re_return", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String id = request("spotify");
        when(payments.verifiedRefund(payment, "re_return")).thenReturn(new DistributionPayments.RefundCheck(5000, false, () -> {
            db.update("UPDATE distribution_refund SET status='FAILED' WHERE refund_id='re_return'");
            finance.refresh(payment);
        }));
        rejected(409, () -> finance.review(ORDER, id, true, "actual funds returned", FINANCE, "re_return"));
        assertEquals("FAILED", detail().receipts().get(0).status());
        assertEquals(0, detail().refundedMinor());
        assertEquals("CLAIM_REQUESTED", find(id).status());
        rejected(409, () -> finance.review(ORDER, id, true, "cannot approve without receipt", FINANCE));
    }

    @Test void ordinaryApplicationsCannotBypassTheNetRefundBudgetUsingAnUnclaimedReceipt() {
        receipt("re_known", "SUCCEEDED", 5000);
        finance.refresh(payment);
        rejected(409, () -> finance.request(ORDER, "spotify", "new refund", "applicant"));
        finance.request(ORDER, "spotify", "claim existing refund", "applicant", true);
        finance.request(ORDER, "apple", "claim existing refund", "applicant", true);
        String first = detail().requests().get(0).id();
        rejected(409, () -> finance.review(ORDER, first, true, "receipt still required", FINANCE));
        assertTrue(detail().requests().stream().allMatch(request -> request.status().equals("CLAIM_REQUESTED")));
    }

    @Test void confirmedRefundReversalRestoresThePlatformAndKeepsTheOriginalReceipt() {
        receipt("re_reversed", "SUCCEEDED", 5000);
        finance.refresh(payment);
        String id = request("spotify");
        finance.review(ORDER, id, true, "allocate", FINANCE, "re_reversed");
        db.update("UPDATE distribution_refund SET status='FAILED' WHERE refund_id='re_reversed'");
        finance.refresh(payment);
        assertEquals("REVERSED", find(id).status());
        assertEquals("re_reversed", find(id).receiptId());
        assertEquals(0, detail().refundedMinor());
        assertFalse(releases.get(OWNER, ORDER).platforms().get(0).refunded());
        assertTrue(releases.get(OWNER, ORDER).hasFundsForDelivery());
    }

    @Test void originalApprovalThenReceiptFlowStillWorksAndReservedBudgetsRemainBounded() {
        String id = request("spotify");
        finance.review(ORDER, id, true, "ordinary approval", FINANCE);
        receipt("re_later", "SUCCEEDED", 5000);
        finance.refresh(payment);
        finance.confirm(ORDER, id, "re_later", FINANCE);
        assertEquals("CONFIRMED", find(id).status());
        assertEquals(5000, detail().refundedMinor());
        assertEquals(0, detail().unallocatedMinor());
    }

    @Test void originalReceiptEntryWaitsForFreshPendingRefundsAndRefusesProvenReturnedFunds() {
        String id = request("spotify");
        finance.review(ORDER, id, true, "ordinary approval", FINANCE);
        receipt("re_pending", "PENDING", 5000);
        finance.confirm(ORDER, id, "re_pending", FINANCE);
        assertEquals("AWAITING_RECEIPT", find(id).status());
        assertEquals(0, detail().refundedMinor());
        db.update("UPDATE distribution_refund SET status='SUCCEEDED' WHERE refund_id='re_pending'");
        finance.refresh(payment);
        assertEquals("CONFIRMED", find(id).status());
    }

    @Test void oldApprovalRefusesNewAllocationButRetainsProvenReturnOfPreviouslySucceededFunds() {
        String id = request("spotify");
        finance.review(ORDER, id, true, "ordinary approval", FINANCE);
        receipt("re_old_approval", "SUCCEEDED", 5000);
        finance.refresh(payment);
        when(payments.verifiedRefund(payment, "re_old_approval")).thenReturn(new DistributionPayments.RefundCheck(5000, false, () -> {
            db.update("UPDATE distribution_refund SET status='FAILED' WHERE refund_id='re_old_approval'");
            finance.refresh(payment);
        }));
        rejected(409, () -> finance.confirm(ORDER, id, "re_old_approval", FINANCE));
        assertEquals(0, detail().refundedMinor());
        assertEquals("APPROVED", find(id).status());
        assertNull(find(id).receiptId());
    }

    private boolean claim(CountDownLatch ready, String id, DistributionPaymentFinance.ReviewAccess reviewer) throws Exception {
        ready.await();
        try { finance.review(ORDER, id, true, "concurrent review", reviewer, "re_competing"); return true; }
        catch (ResponseStatusException conflict) { assertEquals(409, conflict.getStatusCode().value()); return false; }
    }
    private String request(String platform) {
        boolean claimOnly = detail().channels().stream().anyMatch(channel -> channel.platform().equals(platform) && channel.canAllocate());
        finance.request(ORDER, platform, "original platform refund", "applicant", claimOnly);
        return detail().requests().stream().filter(request -> request.platform().equals(platform)
                && List.of("REQUESTED", "CLAIM_REQUESTED").contains(request.status()))
                .findFirst().orElseThrow().id();
    }
    private DistributionPaymentFinance.Detail detail() { return finance.detail(ORDER, "finance", true, true, false); }
    private DistributionPaymentFinance.Request find(String id) {
        return detail().requests().stream().filter(request -> request.id().equals(id)).findFirst().orElseThrow();
    }
    private void receipt(String id, String state, long amount) {
        db.update("""
                INSERT INTO distribution_refund(provider,merchant,environment,refund_id,order_id,amount_minor,status,updated_at)
                VALUES('STRIPE_SANDBOX','merchant','sandbox',?,?,?,?,CURRENT_TIMESTAMP(6))
                """, id, ORDER, amount, state);
    }
    private static void rejected(int status, Runnable operation) {
        assertEquals(status, assertThrows(ResponseStatusException.class, operation::run).getStatusCode().value());
    }
}
