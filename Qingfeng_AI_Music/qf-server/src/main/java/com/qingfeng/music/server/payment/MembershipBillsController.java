package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Local verified billing history, never performs provider writes or grants credits. */
@RestController @Profile({"mysql","test"})
final class MembershipBillsController {
    private final JdbcTemplate db;
    private final ObjectMapper json=new ObjectMapper();
    MembershipBillsController(JdbcTemplate db){this.db=db;}
    record Bill(String id,String kind,String plan,long amountMinor,long credits,String currency,String state,
                Instant startsAt,Instant endsAt,Instant createdAt,long refundMinor) {}
    record Page(List<Bill> items,boolean hasMore) {}
    Page list(CreatorPrincipal principal,int page) { return list(principal,page,false,"all"); }
    @GetMapping("/api/app/membership/bills")
    Page list(@AuthenticationPrincipal CreatorPrincipal principal,@RequestParam(defaultValue="0") int page,
              @RequestParam(defaultValue="false") boolean excludeWeChat,@RequestParam(defaultValue="all") String filter) {
        if(principal==null||principal.id()==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if(page<0||page>1000)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if(!Set.of("all","pending","paid","closed","refund").contains(filter))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String owner=principal.id();
        if(!installed("membership_period"))return new Page(List.of(),false);
        var queries=new ArrayList<String>();var args=new ArrayList<Object>();
        boolean stripe=installed("stripe_membership_payment"),paypal=installed("paypal_membership_payment");
        boolean wechat=installed("wechat_payment_quote");
        String paidRefund=stripe?(wechat?"COALESCE(f.refund_minor,w.refund_minor,0)":"COALESCE(f.refund_minor,0)"):(wechat?"COALESCE(w.refund_minor,0)":"0");
        queries.add("""
            SELECT p.invoice_ref id,CASE WHEN EXISTS(SELECT 1 FROM membership_period prior
              WHERE prior.owner_id=p.owner_id AND prior.subscription_ref=p.subscription_ref AND prior.starts_at<p.starts_at)
              THEN 'RENEWAL' ELSE 'SUBSCRIPTION' END kind,p.plan_code plan,p.price_minor amount,p.monthly_credits credits,
              p.currency,p.starts_at,p.ends_at,p.starts_at created_at,
            """+(stripe?"CASE WHEN f.review_required=TRUE THEN 'REVIEW' WHEN f.unfunded=TRUE THEN 'REFUNDED' WHEN f.refund_minor>0 THEN 'PARTIAL_REFUND' ":"CASE ")+
            (paypal?"WHEN pp.unfunded=TRUE THEN 'REFUNDED' ":"")+(wechat?"WHEN w.unfunded=TRUE THEN 'REFUNDED' WHEN w.review_required=TRUE THEN 'REVIEW' WHEN w.refund_minor>0 THEN 'PARTIAL_REFUND' ":"")+(!stripe&&!paypal?"WHEN 1=0 THEN 'REVIEW' ":"")+"ELSE 'PAID' END state,"+paidRefund+" refund_minor,NULL financial_evidence,NULL review_flag,NULL unfunded_flag "+
            "FROM membership_period p "+(stripe?"LEFT JOIN stripe_membership_payment f ON f.invoice_ref=p.invoice_ref AND f.owner_id=p.owner_id ":"")+
            (paypal?"LEFT JOIN paypal_membership_payment pp ON pp.invoice_ref=p.invoice_ref AND pp.owner_id=p.owner_id ":"")+
            (wechat?"LEFT JOIN wechat_payment_quote w ON w.period_ref=p.invoice_ref AND w.owner_id=p.owner_id AND w.kind='MONTH' ":"")+"WHERE p.owner_id=?");
        if(excludeWeChat)queries.set(0,queries.get(0)+" AND p.invoice_ref NOT LIKE 'wechat:%'");
        args.add(owner);
        if(wechat && !excludeWeChat) {
            queries.add("SELECT q.id,'UPGRADE' kind,q.plan_code plan,q.cny_minor amount,q.credits,'CNY' currency,q.starts_at,q.ends_at,q.created_at,CASE WHEN q.unfunded=TRUE THEN 'REFUNDED' WHEN q.review_required=TRUE THEN 'REVIEW' ELSE o.status END state,q.refund_minor,NULL financial_evidence,NULL review_flag,NULL unfunded_flag FROM wechat_payment_quote q JOIN payment_order o ON o.id=q.order_id WHERE q.owner_id=? AND q.kind='UPGRADE'");args.add(owner);
        }
        if(installed("stripe_membership_upgrade")) {
            boolean gross=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(var r=c.getMetaData().getColumns(c.getCatalog(),null,"stripe_membership_upgrade","total_minor")){return r.next();}}));
            boolean summary=column("stripe_membership_upgrade","review_required");
            queries.add("SELECT id,'UPGRADE' kind,to_plan plan,"+(gross?"COALESCE(total_minor,to_minor-from_minor)":"to_minor-from_minor")+" amount,to_credits-from_credits credits,'USD' currency,starts_at,ends_at,created_at,state,0 refund_minor,financial_evidence,"+(summary?"review_required review_flag,unfunded unfunded_flag":"NULL review_flag,NULL unfunded_flag")+" FROM stripe_membership_upgrade WHERE owner_id=?");args.add(owner);
        }
        if(installed("stripe_membership_invoice")) {
            queries.add("SELECT CONCAT(f.merchant,':',f.environment,':',f.invoice_id) id,CASE WHEN EXISTS(SELECT 1 FROM membership_period prior WHERE prior.owner_id=f.owner_id AND prior.subscription_ref=CONCAT(f.merchant,':',f.environment,':',f.subscription_id)) THEN 'RENEWAL' ELSE 'SUBSCRIPTION' END kind,f.plan_code plan,f.amount_minor amount,f.monthly_credits credits,f.currency,f.starts_at,f.ends_at,f.provider_created_at created_at,f.state,0 refund_minor,NULL financial_evidence,NULL review_flag,NULL unfunded_flag FROM stripe_membership_invoice f WHERE f.owner_id=? AND NOT EXISTS(SELECT 1 FROM membership_period p WHERE p.owner_id=f.owner_id AND p.invoice_ref=CONCAT(f.merchant,':',f.environment,':',f.invoice_id))");args.add(owner);
        }
        for(String table:List.of("stripe_membership_checkout","paypal_membership_checkout")) if(installed(table)) {
            boolean pp=table.startsWith("paypal");
            queries.add("SELECT c.id,'SUBSCRIPTION' kind,c.plan_code plan,c.price_minor amount,c.monthly_credits credits,'USD' currency,NULL starts_at,NULL ends_at,c.created_at,"+
                (pp?(installed("paypal_checkout_lifecycle")?"CASE WHEN EXISTS(SELECT 1 FROM paypal_checkout_lifecycle l WHERE l.attempt_id=c.id AND l.owner_id=c.owner_id AND l.phase='CANCELLED') THEN 'CANCELLED' ELSE c.state END":"c.state"):"c.status")+" state,0 refund_minor,NULL financial_evidence,NULL review_flag,NULL unfunded_flag FROM "+table+" c WHERE c.owner_id=? AND NOT EXISTS(SELECT 1 FROM membership_period p WHERE p.owner_id=c.owner_id AND p.subscription_ref=CONCAT("+(pp?"'paypal:',":"")+"c.merchant,':',c.environment,':',c.subscription_id))"+
                (!pp&&installed("stripe_membership_invoice")?" AND NOT EXISTS(SELECT 1 FROM stripe_membership_invoice f WHERE f.owner_id=c.owner_id AND f.subscription_id=c.subscription_id AND f.merchant=c.merchant AND f.environment=c.environment)":""));args.add(owner);
        }
        if(installed("paypal_checkout_refund")) {
            queries.add("SELECT CONCAT('paypal-cancel:',r.merchant,':',r.environment,':',r.transaction_id) id,'REFUND' kind,c.plan_code plan,r.amount_minor amount,0 credits,'USD' currency,NULL starts_at,NULL ends_at,r.created_at,CASE WHEN r.state='REFUNDED' THEN 'REFUNDED' WHEN r.state='REVIEW' THEN 'REVIEW' ELSE 'REFUND_PENDING' END state,CASE WHEN r.state='REFUNDED' THEN r.amount_minor ELSE 0 END refund_minor,NULL financial_evidence,NULL review_flag,NULL unfunded_flag FROM paypal_checkout_refund r JOIN paypal_membership_checkout c ON c.id=r.attempt_id AND c.owner_id=r.owner_id AND c.merchant=r.merchant AND c.environment=r.environment WHERE r.owner_id=?");args.add(owner);
        }
        if(Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->
                Set.of("MySQL","MariaDB").contains(c.getMetaData().getDatabaseProductName()))))
            queries.replaceAll(MembershipBillsController::mysqlBillQuery);
        String sql="SELECT * FROM ("+String.join(" UNION ALL ",queries)+") bills ORDER BY created_at DESC,id LIMIT ? OFFSET ?";
        org.springframework.jdbc.core.RowMapper<Bill> mapper=(r,n)->{
            String state=r.getString("state");if("VOID".equals(state))state="CLOSED";
            long refund=r.getLong("refund_minor");
            String evidence=r.getString("financial_evidence");
            if(evidence!=null) {
                var facts=json.readValue(evidence,StripeMembershipFunds.Evidence.class);
                refund=facts.refunds().values().stream().mapToLong(Long::longValue).sum();
                Boolean review=r.getObject("review_flag",Boolean.class),unfunded=r.getObject("unfunded_flag",Boolean.class);
                boolean lost=facts.loss()!=null||!facts.fullRefundBasis().isEmpty();
                boolean unresolved=facts.disputes().size()>1||facts.disputes().values().stream().anyMatch(value->!Set.of("won","warning_closed").contains(value.split(":",2)[0]));
                if(Boolean.TRUE.equals(unfunded)||unfunded==null&&lost)state="REFUNDED";
                else if(Boolean.TRUE.equals(review)||review==null&&(!facts.refundsForReview().isEmpty()||unresolved||refund>0&&refund<r.getLong("amount")))state="REVIEW";
                else if(refund>0)state="PARTIAL_REFUND";
            }
            var start=r.getTimestamp("starts_at");var end=r.getTimestamp("ends_at");
            return new Bill(r.getString("id"),r.getString("kind"),r.getString("plan"),r.getLong("amount"),r.getLong("credits"),r.getString("currency"),state,
                start==null?null:start.toInstant(),end==null?null:end.toInstant(),r.getTimestamp("created_at").toInstant(),refund);
        };
        // Financial evidence is normalized by the mapper, including older upgrade records.
        // Filter that verified state before pagination; keep each database read bounded.
        var rows=new ArrayList<Bill>();int offset=filter.equals("all")?page*20:0,skipped=0;
        int chunkSize=filter.equals("all")?21:200;
        while(rows.size()<21) {
            var parameters=new ArrayList<>(args);parameters.add(chunkSize);parameters.add(offset);
            var chunk=db.query(sql,mapper,parameters.toArray());
            for(var bill:chunk)if(matches(bill.state(),filter)) {
                if(!filter.equals("all") && skipped++<page*20)continue;
                rows.add(bill);if(rows.size()==21)break;
            }
            if(chunk.size()<chunkSize)break;
            offset+=chunkSize;
        }
        return new Page(rows.stream().limit(20).toList(),rows.size()>20);
    }
    private static boolean matches(String state,String filter) {
        boolean refund=Set.of("REFUNDED","PARTIAL_REFUND","REFUND_PENDING").contains(state);
        boolean closed=Set.of("CLOSED","CANCELLED","EXPIRED","canceled","expired","FAILED").contains(state);
        return switch(filter) {
            case "paid" -> "PAID".equals(state);
            case "closed" -> closed;
            case "refund" -> refund;
            case "pending" -> !refund&&!closed&&!"PAID".equals(state);
            default -> true;
        };
    }
    /** Old/new production tables may have different utf8mb4 collations. Normalize only this read, never stored data. */
    static String mysqlBillQuery(String sql) {
        String column="[a-zA-Z_][a-zA-Z0-9_]*\\.(?:invoice_ref|owner_id|subscription_ref|subscription_id|order_id|period_ref|merchant|environment|attempt_id|id)";
        sql=sql.replaceAll("\\b("+column+")\\s*=\\s*("+column+")\\b",
                "($1 COLLATE utf8mb4_unicode_ci)=($2 COLLATE utf8mb4_unicode_ci)");
        sql=sql.replaceAll("\\b("+column+")\\s*=\\s*(CONCAT\\([^()]+\\))",
                "($1 COLLATE utf8mb4_unicode_ci)=($2 COLLATE utf8mb4_unicode_ci)");
        // Explicit aliases preserve the mapper contract; owner_id=? predicates retain their native indexed comparison.
        return "SELECT CONVERT(normalized.id USING utf8mb4) COLLATE utf8mb4_unicode_ci id,"
                +"CONVERT(normalized.kind USING utf8mb4) COLLATE utf8mb4_unicode_ci kind,"
                +"CONVERT(normalized.plan USING utf8mb4) COLLATE utf8mb4_unicode_ci plan,normalized.amount,normalized.credits,"
                +"CONVERT(normalized.currency USING utf8mb4) COLLATE utf8mb4_unicode_ci currency,"
                +"normalized.starts_at,normalized.ends_at,normalized.created_at,"
                +"CONVERT(normalized.state USING utf8mb4) COLLATE utf8mb4_unicode_ci state,normalized.refund_minor,"
                +"CONVERT(normalized.financial_evidence USING utf8mb4) COLLATE utf8mb4_unicode_ci financial_evidence,"
                +"normalized.review_flag,normalized.unfunded_flag FROM ("+sql+") normalized";
    }
    private boolean installed(String table){return MembershipChannelReservations.installed(db,table);}
    private boolean column(String table,String name){return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(var r=c.getMetaData().getColumns(c.getCatalog(),null,table,name)){return r.next();}}));}
}
