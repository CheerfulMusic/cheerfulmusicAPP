package com.qingfeng.music.server.payment;

import com.qingfeng.music.distribution.DistributionOrder.Payment;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DistributionFundsIndependentTest {
    @ParameterizedTest
    @ValueSource(strings = {"STRIPE_SANDBOX", "PAYPAL_SANDBOX"})
    void olderReviewCannotOverrideTheMostRecentAuthoritativeObservation(String provider) {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() +
                ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE distribution_payment(order_id VARCHAR(36) PRIMARY KEY)");
        db.update("INSERT INTO distribution_payment VALUES(?)", "release");
        new ResourceDatabasePopulator(new ClassPathResource("db/distribution/V9__payment_financial_events.sql")).execute(source);
        var journal = new DistributionFundsJournal(db);
        var order = new DistributionPayments.Order("release", "artist", provider, "merchant", "sandbox",
                "USD", 10000, "PAID", "checkout", "capture", Instant.now(), null, false);
        // A new authority timestamp can corroborate an existing outcome without changing the amount or evidence.
        journal.record(order, fact(10, "WON"));
        journal.record(order, fact(30, "WON"));
        journal.record(order, fact(20, "UNDER_REVIEW"));
        assertEquals(Payment.PAID, journal.project(order, Payment.PAID));
        assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM distribution_payment_financial_event", Long.class));
    }
    private DistributionFundsJournal.Fact fact(long version, String state) {
        return new DistributionFundsJournal.Fact("DISPUTE", "dispute", "capture", "USD", 2500L,
                version, state, 0L, null, null, "verified-principal");
    }
}
