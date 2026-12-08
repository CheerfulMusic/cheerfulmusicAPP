package com.qingfeng.music.server.query;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.CreditsLedger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read existing financial facts; never mutate balances or infer refunds from a failed task. */
@Service @Profile({"mysql","test"})
public class CreditHistoryQuery {
    private final JdbcTemplate db;
    private final CreditsLedger ledger;
    public CreditHistoryQuery(JdbcTemplate db, CreditsLedger ledger) { this.db=db; this.ledger=ledger; }
    public record Entry(String id,String kind,String status,long amount,long charged,long returned,
                        Instant createdAt,Instant returnedAt,String workId,String workTitle,boolean workDeleted) {}
    public record Summary(long charged,long returned,long spent) {}
    public record Page(long balance,Summary summary,List<Entry> items,long total,int page,int pageSize) {}
    private static final Set<String> KINDS=Set.of("ALL","MUSIC","LYRICS","REWRITE","DOWNLOAD","COVER","TIMING","VIDEO","AVATAR","ASSISTANT","OTHER","INCOME","ADJUSTMENT","TOPUP","GIFT","MEMBERSHIP","REFUND");
    private static final Set<String> STATES=Set.of("ALL","COMPLETED","PROCESSING","REFUNDED","REFUND_PENDING","RECORDED");
    private static final String BASE="""
        SELECT l.entry_type,l.reference_id,l.created_at,
          l.amount+COALESCE(r.amount,0) AS amount,
          CASE WHEN l.entry_type='DEBIT' THEN -l.amount ELSE 0 END AS charged,
          COALESCE(r.amount,0) AS returned,r.created_at AS returned_at,
          w.id AS owned_work,w.title AS work_title,w.deleted_at,
          CASE WHEN l.entry_type='CREDIT' THEN CASE
              WHEN l.reference_id LIKE 'payment:%' THEN 'TOPUP'
              WHEN l.reference_id LIKE 'member:%' THEN 'MEMBERSHIP'
              WHEN l.reference_id LIKE 'first-login:%' OR l.reference_id LIKE 'referral:%' OR l.reference_id LIKE 'admin%' THEN 'GIFT'
              ELSE 'INCOME' END
            WHEN l.entry_type='REFUND' THEN 'REFUND'
            WHEN l.entry_type<>'DEBIT' THEN 'ADJUSTMENT'
            WHEN l.reference_id LIKE 'music:%' THEN 'MUSIC'
            WHEN l.reference_id LIKE 'lyrics:%' THEN 'LYRICS'
            WHEN l.reference_id LIKE 'rewrite:%' THEN 'REWRITE'
            WHEN l.reference_id LIKE 'download-v%:%' THEN 'DOWNLOAD'
            WHEN l.reference_id LIKE 'cover:%' THEN 'COVER'
            WHEN l.reference_id LIKE 'timing:%' THEN 'TIMING'
            WHEN l.reference_id LIKE 'music-video:%' THEN 'VIDEO'
            WHEN l.reference_id LIKE 'avatar:%' THEN 'AVATAR'
            WHEN l.reference_id LIKE 'agent-chat:%' THEN 'ASSISTANT' ELSE 'OTHER' END AS kind,
          CASE WHEN r.amount>0 AND r.amount>=-l.amount THEN 'REFUNDED'
            WHEN r.amount>0 THEN 'REFUND_PENDING'
            WHEN l.entry_type<>'DEBIT' THEN 'RECORDED'
            WHEN COALESCE(c.status,g.status,x.status)='SUCCEEDED' OR l.reference_id LIKE 'download-v%:%' THEN 'COMPLETED'
            WHEN COALESCE(c.status,g.status,x.status) IN ('FAILED','CANCELLED')
              AND COALESCE(g.last_error_code,'')<>'AUDIO_ARCHIVE_FAILED' THEN 'REFUND_PENDING'
            WHEN COALESCE(c.status,g.status,x.status) IS NOT NULL THEN 'PROCESSING'
            ELSE 'RECORDED' END AS status
        FROM credit_ledger l
        LEFT JOIN credit_ledger r ON l.entry_type='DEBIT' AND r.entry_type='REFUND'
          AND r.reference_id=l.reference_id AND r.owner_id=l.owner_id
        LEFT JOIN music_work w ON w.owner_id=l.owner_id AND w.id=SUBSTRING(l.reference_id,LOCATE(':',l.reference_id)+1,36)
          AND (l.reference_id LIKE 'lyrics:%' OR l.reference_id LIKE 'music:%' OR l.reference_id LIKE 'cover:%' OR l.reference_id LIKE 'timing:%')
        LEFT JOIN lyrics_composition_request c ON c.work_id=w.id AND l.reference_id=CONCAT('lyrics:',c.work_id,':',c.request_key)
        LEFT JOIN generation_task g ON g.work_id=w.id AND l.reference_id=CONCAT('music:',g.work_id,':',g.request_key)
        LEFT JOIN rewrite_consumption x ON x.creator_id=l.owner_id AND l.reference_id=CONCAT('rewrite:',x.creator_id,':',x.request_key)
        WHERE l.owner_id=? AND NOT (l.entry_type='REFUND' AND EXISTS (
          SELECT 1 FROM credit_ledger d WHERE d.entry_type='DEBIT' AND d.owner_id=l.owner_id AND d.reference_id=l.reference_id))
        """;

    @Transactional(readOnly=true)
    public Page list(String owner,Instant from,Instant to,String scope,String kind,String state,int page) {
        if(owner==null||owner.isBlank()||from==null||to==null||!from.isBefore(to)
            ||Duration.between(from,to).compareTo(Duration.ofDays(366))>0||page<0||page>10000
            ||!Set.of("CONSUMPTION","ALL").contains(scope)||!KINDS.contains(kind)||!STATES.contains(state))
            throw new DomainException("INVALID_CREDIT_HISTORY_FILTER","请选择有效的积分记录筛选条件，日期范围最多一年。");
        var args=new ArrayList<Object>(List.of(owner,Timestamp.from(from),Timestamp.from(to)));
        String where=" WHERE created_at>=? AND created_at<?";
        if("CONSUMPTION".equals(scope))where+=" AND charged>0";
        if(!"ALL".equals(kind)){where+=" AND kind=?";args.add(kind);}
        if(!"ALL".equals(state)){where+=" AND status=?";args.add(state);}
        String source=" FROM ("+BASE+") history"+where;
        var summary=db.queryForObject("SELECT COUNT(*) AS total,COALESCE(SUM(charged),0) AS charged,COALESCE(SUM(returned),0) AS returned"+source,
            (rs,n)->new long[]{rs.getLong("total"),rs.getLong("charged"),rs.getLong("returned")},args.toArray());
        var pageArgs=new ArrayList<>(args);pageArgs.add(20);pageArgs.add(page*20);
        var rows=db.query("SELECT *"+source+" ORDER BY created_at DESC,entry_type,reference_id LIMIT ? OFFSET ?",(rs,n)->{
            var refunded=rs.getTimestamp("returned_at");
            boolean deleted=rs.getTimestamp("deleted_at")!=null;
            return new Entry(id(rs.getString("entry_type"),rs.getString("reference_id")),rs.getString("kind"),rs.getString("status"),
                rs.getLong("amount"),rs.getLong("charged"),rs.getLong("returned"),rs.getTimestamp("created_at").toInstant(),
                refunded==null?null:refunded.toInstant(),deleted?null:rs.getString("owned_work"),deleted?null:rs.getString("work_title"),deleted);
        },pageArgs.toArray());
        return new Page(ledger.balance(owner),new Summary(summary[1],summary[2],summary[1]-summary[2]),rows,summary[0],page,20);
    }
    private static String id(String type,String reference) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((type+":"+reference).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
