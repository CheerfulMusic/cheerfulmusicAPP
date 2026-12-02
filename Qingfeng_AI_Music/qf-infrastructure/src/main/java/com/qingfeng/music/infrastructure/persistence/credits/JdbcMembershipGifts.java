package com.qingfeng.music.infrastructure.persistence.credits;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only entitlement projection. Gift time never creates paid periods or credits. */
public final class JdbcMembershipGifts {
    public record Gift(String plan,Instant startsAt,Instant endsAt,boolean active) {}
    private final JdbcTemplate db;
    private volatile Boolean installed;
    public JdbcMembershipGifts(JdbcTemplate db) {this.db=db;}

    public boolean installed() {
        if(installed==null) installed=Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>)c->{
            var meta=c.getMetaData();String table=meta.storesUpperCaseIdentifiers()?"MEMBERSHIP_GIFT":"membership_gift";
            try(var rows=meta.getTables(c.getCatalog(),c.getSchema(),table,new String[]{"TABLE"})){return rows.next();}
        }));
        return installed;
    }

    public List<Gift> unexpired(String owner,Instant now) {
        if(!installed())return List.of();
        return db.query("SELECT plan_code,starts_at,ends_at FROM membership_gift WHERE owner_id=? AND ends_at>? ORDER BY starts_at,ends_at,operation_id",
                (r,n)->new Gift(r.getString(1),r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant(),!now.isBefore(r.getTimestamp(2).toInstant())),
                owner,Timestamp.from(now));
    }

    public Optional<Gift> summary(String owner,Instant now) {
        var rows=unexpired(owner,now);if(rows.isEmpty())return Optional.empty();
        var first=rows.get(0);Instant end=first.endsAt();
        for(int i=1;i<rows.size();i++){
            var next=rows.get(i);
            if(!next.plan().equals(first.plan())||next.startsAt().isAfter(end))break;
            if(next.endsAt().isAfter(end))end=next.endsAt();
        }
        return Optional.of(new Gift(first.plan(),first.startsAt(),end,first.active()));
    }

    /** Extend only an active entitlement or a contiguous sequence following it. */
    public Instant effectiveUntil(String owner,Instant now,Instant paidUntil) {
        Instant end=paidUntil;
        for(var gift:unexpired(owner,now)){
            Instant boundary=end==null?now:end;
            if(gift.startsAt().isAfter(boundary))break;
            if(end==null||gift.endsAt().isAfter(end))end=gift.endsAt();
        }
        return end;
    }
}
