package com.qingfeng.music.server.payment;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile({"mysql", "test"})
public final class CoverMembershipAccess {
    private final CreditsLedger ledger;
    private final StripeMemberships stripe;
    private final WeChatPurchases wechat;

    CoverMembershipAccess(CreditsLedger ledger, StripeMemberships stripe, WeChatPurchases wechat) {
        this.ledger = ledger;
        this.stripe = stripe;
        this.wechat = wechat;
    }

    public boolean allowed(String owner) {
        if (!(ledger instanceof JdbcFencedCreditsLedger fenced)) return false;
        return fenced.membershipPeriods().active(owner).map(period -> {
            if (qualified(period.basePlan())) return true;
            String plan = wechat.installed() ? wechat.currentPlan(owner, period)
                    : stripe.upgrades().currentPlan(owner, period);
            return qualified(plan);
        }).orElse(false);
    }

    private static boolean qualified(String plan) {
        return "standard".equals(plan) || "premium".equals(plan);
    }

    public void require(String owner) {
        if (!allowed(owner)) {
            throw new DomainException("MEMBERSHIP_REQUIRED", "更换封面需要有效的标准会员（US$25.90/月）或更高档会员。");
        }
    }
}
