package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class StripeSubscriptionAuditReproductionTest {
    @Test void auditPaidRenewalAfterCancellationMustRecoverWithoutItsWebhook() {
        var fixture=new MembershipCreditPeriodsTest();fixture.setup();
        var db=(JdbcTemplate)ReflectionTestUtils.getField(fixture,"db");
        var ledger=(JdbcFencedCreditsLedger)ReflectionTestUtils.getField(fixture,"ledger");
        new StripeMembershipScenario(db,ledger).auditLatePaidInvoiceAfterContractCloses();
    }
}
