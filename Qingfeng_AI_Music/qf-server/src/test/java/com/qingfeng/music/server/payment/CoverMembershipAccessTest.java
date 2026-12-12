package com.qingfeng.music.server.payment;

import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipCreditPeriods;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoverMembershipAccessTest {
    private final JdbcFencedCreditsLedger ledger = mock(JdbcFencedCreditsLedger.class);
    private final MembershipCreditPeriods periods = mock(MembershipCreditPeriods.class);
    private final StripeMemberships stripe = mock(StripeMemberships.class);
    private final WeChatPurchases wechat = mock(WeChatPurchases.class);
    private final CoverMembershipAccess access = new CoverMembershipAccess(ledger, stripe, wechat);

    CoverMembershipAccessTest() {
        when(ledger.membershipPeriods()).thenReturn(periods);
        when(wechat.installed()).thenReturn(true);
    }

    @ParameterizedTest
    @CsvSource({"basic,basic,false", "basic,standard,true", "standard,standard,true",
            "standard-annual,standard,true", "standard-quarterly,standard,true", "premium,premium,true"})
    void checksTheActivePaidTier(String plan, String effectivePlan, boolean expected) {
        var period = new MembershipCreditPeriods.Period("invoice", "subscription", plan,
                Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), 100, 990, "USD");
        when(periods.active("owner")).thenReturn(Optional.of(period));
        when(wechat.currentPlan("owner", period)).thenReturn(effectivePlan);
        assertEquals(expected, access.allowed("owner"));
    }

    @Test
    void deniesWithoutAnActiveFundedPeriod() {
        when(periods.active("owner")).thenReturn(Optional.empty());
        assertFalse(access.allowed("owner"));
    }
}
