package com.qingfeng.music.server.download;

import com.qingfeng.music.common.exception.DomainException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile({"mysql","test"})
public final class MusicMembershipAccess {
    private final JdbcTemplate db;
    private final boolean enabled;
    private final com.qingfeng.music.infrastructure.persistence.credits.JdbcMembershipGifts gifts;
    private final com.qingfeng.music.infrastructure.persistence.credits.MembershipPaymentFunding funding;

    public MusicMembershipAccess(JdbcTemplate db, @Value("${qingfeng.membership.access-enabled:false}") boolean enabled) {
        this.db=db;
        this.enabled=enabled;
        this.gifts=new com.qingfeng.music.infrastructure.persistence.credits.JdbcMembershipGifts(db);
        this.funding=new com.qingfeng.music.infrastructure.persistence.credits.MembershipPaymentFunding(db);
    }

    public boolean enabled() { return enabled; }

    public boolean allowsMemberActions(String owner) { return !enabled || paidUntil(owner)!=null; }

    public void requireMember(String owner) {
        if (!allowsMemberActions(owner)) throw required();
    }

    public java.time.Instant paidUntil(String owner) {
        if (!enabled) return null;
        var end=db.queryForObject("""
            SELECT MAX(p.ends_at) FROM membership_period p WHERE p.owner_id=?
              AND p.starts_at<=CURRENT_TIMESTAMP(6) AND CURRENT_TIMESTAMP(6)<p.ends_at
            """ + funding.eligiblePeriodFilter(),java.sql.Timestamp.class,owner);
        return gifts.effectiveUntil(owner,java.time.Instant.now(),end==null?null:end.toInstant());
    }

    public void requireAdjustmentAccess(String owner,String work) {
        if (!enabled) return;
        // Drafts can still be created. Apply the subscription rule once a recording exists.
        Integer recorded=db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM music_work w JOIN media_asset a ON a.work_id=w.id
              WHERE w.id=? AND w.owner_id=?)
            """,Integer.class,work,owner);
        if (Integer.valueOf(1).equals(recorded)) requireMember(owner);
    }

    private static DomainException required() {
        return new DomainException("MEMBERSHIP_REQUIRED","请先开通或续订月会员，再调整或下载歌曲。");
    }
}
