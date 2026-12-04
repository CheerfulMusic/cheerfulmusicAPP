package com.qingfeng.music.server.payment;

import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Finance-only orchestration. Provider pointers are always authenticated before a binding changes. */
@Service @Profile({"mysql","test"})
public class MembershipRecoveryService {
    private final JdbcTemplate db;
    private final PaymentInbox inbox;
    private final StripeMemberships stripe;
    private final PayPalMemberships paypal;
    private final StripeCheckoutGateway gateway;
    private final Environment env;
    public MembershipRecoveryService(JdbcTemplate db,PaymentInbox inbox,StripeMemberships stripe,
                                     PayPalMemberships paypal,StripeCheckoutGateway gateway,Environment env) {
        this.db=db;this.inbox=inbox;this.stripe=stripe;this.paypal=paypal;this.gateway=gateway;this.env=env;
    }
    public record Case(String kind,String id,String provider,String eventType,String fingerprint,long revision,
                       String owner,String state,Instant createdAt) {}
    public record Page(List<Case> items,boolean hasMore) {}
    private boolean isPayPal(String kind){return "PAYPAL".equals(kind)||"INBOX_PAYPAL".equals(kind);}
    private String merchant(String kind) {return isPayPal(kind)?env.getProperty("qingfeng.paypal.merchant-id",""):gateway.merchantId();}
    private String environment(String kind) {return isPayPal(kind)?env.getProperty("qingfeng.paypal.environment","sandbox"):gateway.environment();}
    private String provider(String kind) {return (isPayPal(kind)?"PAYPAL_":"STRIPE_")+environment(kind).toUpperCase(Locale.ROOT);}
    public Page list(String kind,int page) {
        if(!Set.of("INBOX","INBOX_PAYPAL","UPGRADE","PAYPAL").contains(kind))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        List<Case> rows;
        if(kind.startsWith("INBOX")) rows=db.query("""
            SELECT event_id,event_type,payload_hash,attempts,created_at FROM payment_webhook_inbox
            WHERE provider=? AND merchant_scope=? AND env_scope=? AND status='MANUAL'
            ORDER BY created_at,event_id LIMIT 21 OFFSET ?
            """,(r,n)->new Case(kind,r.getString(1),provider(kind),r.getString(2),r.getString(3),r.getLong(4),"","MANUAL",r.getTimestamp(5).toInstant()),
            provider(kind),merchant(kind),environment(kind),page*20);
        else {
            String table="UPGRADE".equals(kind)?"stripe_membership_upgrade":"paypal_membership_checkout";
            if(!MembershipChannelReservations.installed(db,table))return new Page(List.of(),false);
            rows=db.query("SELECT id,revision,owner_id,state,created_at FROM "+table+" WHERE merchant=? AND environment=? AND active_owner IS NOT NULL AND (state='MANUAL' OR "+("PAYPAL".equals(kind)?"subscription_id IS NULL AND ":"")+"created_at<TIMESTAMPADD(HOUR,-20,CURRENT_TIMESTAMP)) ORDER BY created_at,id LIMIT 21 OFFSET ?",
                (r,n)->new Case(kind,r.getString(1),provider(kind),"","",r.getLong(2),r.getString(3),r.getString(4),r.getTimestamp(5).toInstant()),merchant(kind),environment(kind),page*20);
        }
        return new Page(rows.stream().limit(20).toList(),rows.size()>20);
    }
    public void recover(String kind,String id,long revision,String eventType,String fingerprint,String remoteId,String actor,String note) {
        if(note==null||note.strip().length()<10||note.length()>1000||id==null||id.length()>128)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请填写至少 10 字的实际核对记录");
        try {
            if(Set.of("INBOX","INBOX_PAYPAL").contains(kind)) inbox.resumeReviewed(provider(kind),merchant(kind),environment(kind),id,eventType,fingerprint,actor,note.strip());
            else {
                if(!MembershipChannelReservations.installed(db,"membership_recovery_review"))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
                Runnable audit=()->db.update("INSERT INTO membership_recovery_review(id,kind,target_id,merchant,environment,expected_revision,remote_id,employee_id,note) VALUES(?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),kind,id,merchant(kind),environment(kind),revision,remoteId,actor,note.strip());
                switch(kind) {
                    case "UPGRADE" -> stripe.upgrades().bindReviewedInvoice(id,revision,remoteId,audit);
                    case "UPGRADE_VOID" -> stripe.upgrades().voidReviewedInvoice(id,revision,remoteId,audit);
                    case "PAYPAL" -> paypal.bindReviewedSubscription(id,revision,remoteId,audit);
                    default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                }
            }
        } catch(IllegalStateException|NoSuchElementException changed) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"记录已改变或渠道凭据尚未核实，请刷新核对");
        }
    }
}
