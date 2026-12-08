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
    private volatile Map<Boolean,String> statements;
    public CreditHistoryQuery(JdbcTemplate db, CreditsLedger ledger) { this.db=db; this.ledger=ledger; }
    public record Entry(String id,String kind,String status,long amount,long charged,long returned,
                        Instant createdAt,Instant returnedAt,String workId,String workTitle,boolean workDeleted,
                        Instant availableFrom,Instant availableUntil) {}
    public record Summary(long charged,long returned,long spent) {}
    public record Page(long balance,Summary summary,List<Entry> items,long total,int page,int pageSize,String nextCursor) {}
    private static final Set<String> KINDS=Set.of("ALL","MUSIC","LYRICS","REWRITE","DOWNLOAD","COVER","TIMING","VIDEO","AVATAR","ASSISTANT","OTHER","INCOME","ADJUSTMENT","TOPUP","GIFT","MEMBERSHIP","REFUND");
    private static final Set<String> STATES=Set.of("ALL","COMPLETED","PROCESSING","REFUNDED","REFUND_PENDING","RECORDED","SCHEDULED","ACTIVE","EXPIRED","UNAVAILABLE","ACTION_REQUIRED");
    private static final String BASE="""
        SELECT l.entry_type,l.reference_id,l.created_at,
          {amount} AS amount,
          CASE WHEN l.entry_type='DEBIT' THEN -l.amount ELSE 0 END AS charged,
          {returned} AS returned,{returnedAt} AS returned_at,
          {availableFrom} AS available_from,{availableUntil} AS available_until,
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
          CASE {membershipStatus}
            WHEN l.entry_type='REFUND' THEN 'REFUNDED'
            WHEN r.amount>0 AND r.amount>=-l.amount THEN 'REFUNDED'
            WHEN r.amount>0 THEN 'REFUND_PENDING'
            WHEN l.entry_type<>'DEBIT' THEN 'RECORDED'
            WHEN v.state IN ('FAILED','ASSEMBLY_FAILED') OR g.last_error_code='AUDIO_ARCHIVE_FAILED' THEN 'ACTION_REQUIRED'
            WHEN COALESCE(c.status,g.status,x.status,ce.status,t.state,v.state,a.status,ag.state) IN ('SUCCEEDED','READY','DONE') OR l.reference_id LIKE 'download-v%:%' THEN 'COMPLETED'
            WHEN COALESCE(c.status,g.status,x.status,ce.status,t.state,v.state,a.status,ag.state) IN ('FAILED','CANCELLED','SUPERSEDED','EMPTY')
              AND COALESCE(g.last_error_code,'')<>'AUDIO_ARCHIVE_FAILED' THEN 'REFUND_PENDING'
            WHEN COALESCE(c.status,g.status,x.status,ce.status,t.state,v.state,a.status,ag.state) IS NOT NULL THEN 'PROCESSING'
            ELSE 'RECORDED' END AS status
        FROM credit_ledger l
        LEFT JOIN credit_ledger r ON l.entry_type='DEBIT' AND r.entry_type='REFUND'
          AND r.reference_id=l.reference_id AND r.owner_id=l.owner_id
        LEFT JOIN {videoTable} v ON v.creator_id=l.owner_id AND l.reference_id=CONCAT('music-video:',v.id)
        LEFT JOIN music_work w ON w.owner_id=l.owner_id AND w.id=CASE WHEN v.id IS NOT NULL THEN v.work_id
          WHEN l.reference_id LIKE 'lyrics:%' OR l.reference_id LIKE 'music:%' OR l.reference_id LIKE 'cover:%' OR l.reference_id LIKE 'timing:%'
          THEN SUBSTRING(l.reference_id,LOCATE(':',l.reference_id)+1,36) ELSE NULL END
        LEFT JOIN lyrics_composition_request c ON c.work_id=w.id AND l.reference_id=CONCAT('lyrics:',c.work_id,':',c.request_key)
        LEFT JOIN generation_task g ON g.work_id=w.id AND l.reference_id=CONCAT('music:',g.work_id,':',g.request_key)
        LEFT JOIN rewrite_consumption x ON x.creator_id=l.owner_id AND l.reference_id=CONCAT('rewrite:',x.creator_id,':',x.request_key)
        LEFT JOIN cover_edit_task ce ON ce.work_id=w.id AND l.reference_id=CONCAT('cover:',ce.work_id,':',ce.request_key)
        LEFT JOIN (SELECT work_id,state,CONCAT(SUBSTRING(h,1,8),'-',SUBSTRING(h,9,4),'-3',SUBSTRING(h,14,3),'-',
          SUBSTRING('89ab89ab89ab89ab',LOCATE(SUBSTRING(h,17,1),'0123456789abcdef'),1),SUBSTRING(h,18,3),'-',SUBSTRING(h,21,12)) AS reservation_key
          FROM (SELECT work_id,state,{timingHash} AS h FROM media_lyrics_timeline
            WHERE request_key IS NOT NULL AND work_id IN (SELECT id FROM music_work WHERE owner_id=?)) hashed) t
          ON t.work_id=w.id AND l.reference_id=CONCAT('timing:',t.work_id,':',t.reservation_key)
        LEFT JOIN avatar_generation_task a ON a.creator_id=l.owner_id AND l.reference_id=CONCAT('avatar:',a.id)
        LEFT JOIN agent_request_admission ag ON ag.creator_id=l.owner_id AND l.reference_id=CONCAT('agent-chat:',ag.id)
        {batchJoin}
        WHERE l.owner_id=? {consumptionOnly}
        """;

    private synchronized String base(boolean consumption) {
        if(statements!=null)return statements.get(consumption);
        // Schema inspection keeps this read view compatible with pre-membership/V84 databases.
        Set<String> columns=db.execute((org.springframework.jdbc.core.ConnectionCallback<Set<String>>) connection->{
            var found=new HashSet<String>();
            if(connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("mysql"))found.add("mysql");
            try(var rows=connection.getMetaData().getColumns(connection.getCatalog(),connection.getSchema(),"%","%")) {
                while(rows.next())found.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT)+"."+rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
            return found;
        });
        boolean batches=columns.contains("p0_credit_batch.reference");
        boolean periods=batches&&columns.contains("p0_credit_batch.membership_period_ref")&&columns.contains("membership_period.invoice_ref");
        boolean windows=columns.contains("p0_credit_batch.available_from")&&columns.contains("p0_credit_batch.available_until");
        String from=windows?(periods?"COALESCE(b.available_from,p.starts_at)":"b.available_from"):(periods?"p.starts_at":"NULL");
        String until=windows?(periods?"COALESCE(b.available_until,p.ends_at)":"b.available_until"):(periods?"p.ends_at":"NULL");
        String inactive=windows?"(CASE WHEN b.available_from IS NULL THEN b.status<>'ACTIVE' ELSE b.status<>'TIMED' END)":"b.status<>'ACTIVE'";
        String membership=batches?"""
            WHEN l.entry_type='CREDIT' AND l.reference_id LIKE 'member:%%' AND b.reference IS NOT NULL THEN CASE
              WHEN %s OR b.held>0 %s THEN 'UNAVAILABLE'
              WHEN %s<=CURRENT_TIMESTAMP(6) THEN 'EXPIRED'
              WHEN %s>CURRENT_TIMESTAMP(6) THEN 'SCHEDULED' ELSE 'ACTIVE' END
            """.formatted(inactive,periods?"OR (b.source_type IN ('TOPUP','UPGRADE') AND EXISTS (SELECT 1 FROM p0_credit_batch parent WHERE parent.owner_id=b.owner_id AND parent.membership_period_ref=b.membership_period_ref AND parent.source_type='MONTHLY' AND parent.status='UNFUNDED'))":"",until,from):"";
        String join=batches?"LEFT JOIN p0_credit_batch b ON b.owner_id=l.owner_id AND b.reference=l.reference_id ":"";
        if(periods)join+="LEFT JOIN membership_period p ON p.invoice_ref=b.membership_period_ref AND p.owner_id=b.owner_id ";
        var sql=new HashMap<Boolean,String>();
        for(boolean cohort:List.of(true,false))sql.put(cohort,BASE.replace("{amount}",cohort?"l.amount+COALESCE(r.amount,0)":"l.amount")
            .replace("{returned}",cohort?"COALESCE(r.amount,0)":"CASE WHEN l.entry_type='REFUND' THEN l.amount ELSE 0 END")
            .replace("{returnedAt}",cohort?"r.created_at":"CASE WHEN l.entry_type='REFUND' THEN l.created_at ELSE NULL END")
            .replace("{availableFrom}",from).replace("{availableUntil}",until).replace("{membershipStatus}",membership)
            .replace("{batchJoin}",join).replace("{consumptionOnly}",cohort?"AND l.entry_type='DEBIT'":"")
            .replace("{timingHash}",columns.contains("mysql")?"MD5(CONCAT(asset_id,':',request_key))":"LOWER(RAWTOHEX(HASH('MD5',STRINGTOUTF8(CONCAT(asset_id,':',request_key)))))")
            .replace("{videoTable}",columns.contains("music_video_project.id")?"music_video_project":"(SELECT NULL AS id,NULL AS creator_id,NULL AS work_id,NULL AS state WHERE 1=0)"));
        statements=Map.copyOf(sql);return statements.get(consumption);
    }

    @Transactional(readOnly=true)
    public Page list(String owner,Instant from,Instant to,String scope,String kind,String state,int page) {
        return list(owner,from,to,scope,kind,state,page,null);
    }
    @Transactional(readOnly=true)
    public Page list(String owner,Instant from,Instant to,String scope,String kind,String state,int page,String cursor) {
        if(owner==null||owner.isBlank()||from==null||to==null||!from.isBefore(to)
            ||Duration.between(from,to).compareTo(Duration.ofDays(366))>0||page<0||page>10000
            ||(page>0&&(cursor==null||cursor.isBlank()))
            ||!Set.of("CONSUMPTION","ALL").contains(scope)||!KINDS.contains(kind)||!STATES.contains(state))
            throw new DomainException("INVALID_CREDIT_HISTORY_FILTER","请选择有效的积分记录筛选条件，日期范围最多一年。");
        var args=new ArrayList<Object>(List.of(owner,owner,Timestamp.from(from),Timestamp.from(to)));
        String where=" WHERE created_at>=? AND created_at<?";
        if(!"ALL".equals(kind)){where+=" AND kind=?";args.add(kind);}
        if(!"ALL".equals(state)){where+=" AND status=?";args.add(state);}
        String source=" FROM ("+base("CONSUMPTION".equals(scope))+") history"+where;
        var summary=db.queryForObject("SELECT COUNT(*) AS total,COALESCE(SUM(charged),0) AS charged,COALESCE(SUM(returned),0) AS returned"+source,
            (rs,n)->new long[]{rs.getLong("total"),rs.getLong("charged"),rs.getLong("returned")},args.toArray());
        var pageArgs=new ArrayList<>(args);
        if(cursor!=null&&!cursor.isBlank()) {
            try {
                if(cursor.length()>200)throw new IllegalArgumentException();
                String[] parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
                if(parts.length!=2||!parts[1].matches("[a-f0-9]{64}"))throw new IllegalArgumentException();
                var at=Timestamp.from(Instant.parse(parts[0]));
                // Resolve the opaque ID only within this owner's timestamp tie; never expose business references.
                var anchor=db.queryForList("SELECT entry_type,reference_id FROM credit_ledger WHERE owner_id=? AND created_at=?",owner,at)
                    .stream().filter(r->id((String)r.get("entry_type"),(String)r.get("reference_id")).equals(parts[1])).findFirst().orElseThrow(IllegalArgumentException::new);
                source+=" AND (created_at<? OR (created_at=? AND (entry_type>? OR (entry_type=? AND reference_id>?))))";
                pageArgs.addAll(List.of(at,at,anchor.get("entry_type"),anchor.get("entry_type"),anchor.get("reference_id")));
            } catch(IllegalArgumentException|java.time.DateTimeException error) {
                throw new DomainException("INVALID_CREDIT_HISTORY_CURSOR","翻页信息已失效，请刷新积分记录。");
            }
        }
        pageArgs.add(21);
        var rows=db.query("SELECT *"+source+" ORDER BY created_at DESC,entry_type,reference_id LIMIT ?",(rs,n)->{
            var refunded=rs.getTimestamp("returned_at");
            boolean deleted=rs.getTimestamp("deleted_at")!=null;
            return new Entry(id(rs.getString("entry_type"),rs.getString("reference_id")),rs.getString("kind"),rs.getString("status"),
                rs.getLong("amount"),rs.getLong("charged"),rs.getLong("returned"),rs.getTimestamp("created_at").toInstant(),
                refunded==null?null:refunded.toInstant(),deleted?null:rs.getString("owned_work"),deleted?null:rs.getString("work_title"),deleted,
                instant(rs.getTimestamp("available_from")),instant(rs.getTimestamp("available_until")));
        },pageArgs.toArray());
        boolean more=rows.size()>20;
        var items=List.copyOf(rows.subList(0,Math.min(20,rows.size())));
        String next=null;
        if(more){var last=items.get(items.size()-1);next=Base64.getUrlEncoder().withoutPadding().encodeToString((last.createdAt()+"|"+last.id()).getBytes(StandardCharsets.UTF_8));}
        return new Page(ledger.balance(owner),new Summary(summary[1],summary[2],summary[1]-summary[2]),items,summary[0],page,20,next);
    }
    private static Instant instant(Timestamp value){return value==null?null:value.toInstant();}
    private static String id(String type,String reference) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((type+":"+reference).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
