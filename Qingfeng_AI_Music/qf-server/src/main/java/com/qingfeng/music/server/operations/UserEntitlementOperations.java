package com.qingfeng.music.server.operations;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcMembershipGifts;
import com.qingfeng.music.infrastructure.persistence.credits.MembershipPaymentFunding;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Every successful grant and its receipt commit under the existing creator-first lock. */
@Service @Profile({"mysql","test"}) @DependsOnDatabaseInitialization
@ConditionalOnProperty(name="qingfeng.operations.enabled",havingValue="true")
final class UserEntitlementOperations {
    enum Kind { CREDITS, MEMBERSHIP }
    enum Reason { OPERATIONS, COMPENSATION, EVENT, OTHER }
    record Input(Kind kind,long amount,String plan,int days,Reason reason,String note) {}
    record Billing(boolean autoRenew,boolean pending,boolean blocked,String message) {}
    record User(String id,String name,String email,long balance,long downloadBalance,Instant paidUntil,
                JdbcMembershipGifts.Gift gift,Billing billing) {}
    record Users(List<User> items,boolean hasMore) {}
    record Preview(String requestId,String stateKey,Input input,User user,long balanceAfter,Instant startsAt,Instant endsAt) {}
    record Operation(String requestId,String actorId,String actorName,String ownerId,Kind kind,long amount,
                     String plan,int days,Reason reason,String note,long balanceBefore,long balanceAfter,
                     Instant startsAt,Instant endsAt,Instant createdAt) {}
    record History(List<Operation> items,boolean hasMore) {}
    private record Account(String id,String name,String email) {}
    private record Proposal(User user,long balanceAfter,Instant start,Instant end,String stateKey) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CreditsLedger ledger;
    private final JdbcMembershipGifts gifts;
    private final MembershipPaymentFunding funding;
    private final boolean enabled;
    private final Clock clock;
    private static final String ACCOUNT="""
        SELECT c.id,COALESCE(NULLIF(o.display_name,''),NULLIF(a.display_name,''),g.display_name,'') name,
          COALESCE(NULLIF(o.email,''),NULLIF(a.email,''),g.email) email
        FROM creator c LEFT JOIN creator_oidc_identity o ON o.creator_id=c.id
        LEFT JOIN creator_authing_identity a ON a.creator_id=c.id
        LEFT JOIN creator_google_identity g ON g.creator_id=c.id
        """;

    @Autowired UserEntitlementOperations(JdbcTemplate db,TransactionTemplate tx,CreditsLedger ledger,
            @Value("${qingfeng.operations.user-entitlements.enabled:false}") boolean enabled) {
        this(db,tx,ledger,enabled,Clock.systemUTC());
    }
    UserEntitlementOperations(JdbcTemplate db,TransactionTemplate tx,CreditsLedger ledger,boolean enabled,Clock clock) {
        this.db=db;this.tx=tx;this.ledger=ledger;this.enabled=enabled;this.clock=clock;this.gifts=new JdbcMembershipGifts(db);
        this.funding=new MembershipPaymentFunding(db);
    }
    private void ready() {
        if(!enabled)throw failure(HttpStatus.SERVICE_UNAVAILABLE,"当前环境尚未开启用户权益管理");
        if(!(ledger instanceof JdbcFencedCreditsLedger fenced)||!fenced.hasMembershipPeriods()||!gifts.installed())
            throw failure(HttpStatus.SERVICE_UNAVAILABLE,"用户权益数据或积分账本尚未就绪，请联系管理员");
    }
    Users search(String query,int page) {
        ready();page(page);
        String q=query==null?"":query.strip();
        if(q.length()>320)throw failure(HttpStatus.BAD_REQUEST,"查询内容过长");
        if(q.isEmpty())return new Users(List.of(),false);
        var accounts=db.query(ACCOUNT+" WHERE c.id=? OR LOWER(o.email)=LOWER(?) OR LOWER(a.email)=LOWER(?) OR LOWER(g.email)=LOWER(?) ORDER BY c.id LIMIT 21 OFFSET ?",
                (r,n)->account(r),q,q,q,q,page*20);
        return new Users(accounts.stream().limit(20).map(a->user(a,clock.instant())).toList(),accounts.size()>20);
    }
    User detail(String owner) {ready();return user(requireAccount(owner),clock.instant());}
    private Account requireAccount(String owner) {
        if(owner==null||owner.isBlank()||owner.length()>36)throw failure(HttpStatus.BAD_REQUEST,"用户编号不正确");
        return db.query(ACCOUNT+" WHERE c.id=?",(r,n)->account(r),owner).stream().findFirst()
                .orElseThrow(()->failure(HttpStatus.NOT_FOUND,"没有找到该用户，请核对用户编号"));
    }
    private static Account account(ResultSet row)throws SQLException {
        return new Account(row.getString("id"),row.getString("name"),row.getString("email"));
    }
    private User user(Account account,Instant now) {
        var balance=ledger.balances(account.id());
        return new User(account.id(),account.name(),account.email(),balance.total(),balance.forDownload(),paidUntil(account.id(),now,false),
                gifts.summary(account.id(),now).orElse(null),billing(account.id()));
    }
    private Instant paidUntil(String owner,Instant now,boolean includeFuture) {
        var end=db.queryForObject("SELECT MAX(p.ends_at) FROM membership_period p WHERE p.owner_id=? AND p.ends_at>?"+
                (includeFuture?"":" AND p.starts_at<=?")+funding.eligiblePeriodFilter(),Timestamp.class,
                includeFuture?new Object[]{owner,Timestamp.from(now)}:new Object[]{owner,Timestamp.from(now),Timestamp.from(now)});
        return end==null?null:end.toInstant();
    }
    private Billing billing(String owner) {
        var rows=db.queryForList("SELECT subscription_id,status,cancel_at_end FROM stripe_membership_checkout WHERE owner_id=? AND active_owner IS NOT NULL",owner);
        if(rows.isEmpty())return new Billing(false,false,false,"");
        var row=rows.get(0);String state=(String)row.get("status");
        if(Set.of("canceled","incomplete_expired","expired").contains(state))return new Billing(false,false,false,"");
        boolean subscription=row.get("subscription_id")!=null;
        boolean stopping=Boolean.TRUE.equals(row.get("cancel_at_end"))||row.get("cancel_at_end") instanceof Number number&&number.intValue()!=0;
        boolean renewing=subscription&&!stopping;
        boolean pending=!subscription||!Set.of("active","trialing").contains(state);
        return new Billing(renewing,pending,renewing||pending,renewing?"该用户正在自动续费，请先处理续费状态后再赠送会员":
                pending?"该用户有待处理的会员订单，请先完成或取消订单后再赠送会员":"");
    }
    private static Input normalized(Input input) {
        if(input==null||input.kind()==null||input.reason()==null)throw failure(HttpStatus.BAD_REQUEST,"请选择操作类型和发放原因");
        String note=input.note()==null?"":input.note().strip();
        if(note.isEmpty()||note.length()>1000)throw failure(HttpStatus.BAD_REQUEST,"请填写 1 至 1000 字的操作备注");
        String plan=input.plan()==null||input.plan().isBlank()?null:input.plan().strip();
        if(input.kind()==Kind.CREDITS&&(input.amount()<1||input.amount()>1_000_000||input.days()!=0||plan!=null))
            throw failure(HttpStatus.BAD_REQUEST,"每次可增加 1 至 1000000 积分，会员时长需单独设置");
        if(input.kind()==Kind.MEMBERSHIP&&(input.amount()!=0||input.days()<1||input.days()>365||!Set.of("basic","standard","premium").contains(plan==null?"":plan)))
            throw failure(HttpStatus.BAD_REQUEST,"请选择会员类型及 1 至 365 天的赠送时长，积分需单独增加");
        return new Input(input.kind(),input.amount(),plan,input.days(),input.reason(),note);
    }
    Preview preview(String owner,Input requested) {
        ready();Input input=normalized(requested);
        return tx.execute(status->{
            var proposal=propose(owner,input);
            return new Preview(UUID.randomUUID().toString(),proposal.stateKey(),input,proposal.user(),proposal.balanceAfter(),proposal.start(),proposal.end());
        });
    }
    private Proposal propose(String owner,Input input) {
        Instant now=clock.instant().truncatedTo(ChronoUnit.MICROS);
        var account=requireAccount(owner);var user=user(account,now);
        if(user.balance()>9_007_199_254_740_991L||user.balance()<-9_007_199_254_740_991L)
            throw failure(HttpStatus.CONFLICT,"用户积分余额超出可安全确认的范围，请联系管理员核对");
        if(db.queryForObject("SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?)+(SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)+(SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)",Integer.class,owner,owner,owner)==0)
            throw failure(HttpStatus.CONFLICT,"该用户尚未绑定登录账号，请确认用户已登录后再发放");
        Instant paidEnd=paidUntil(owner,now,true),start=null,end=null;
        long after=user.balance();
        if(input.kind()==Kind.CREDITS) {
            try {after=Math.addExact(user.balance(),input.amount());}
            catch(ArithmeticException tooLarge){throw failure(HttpStatus.CONFLICT,"积分余额过大，无法继续发放");}
            if(after>9_007_199_254_740_991L)throw failure(HttpStatus.CONFLICT,"发放后的余额超出可安全确认的范围");
        } else {
            if(user.billing().blocked())throw failure(HttpStatus.CONFLICT,user.billing().message());
            var unexpired=gifts.unexpired(owner,now);
            if(unexpired.stream().anyMatch(g->!g.plan().equals(input.plan())))
                throw failure(HttpStatus.CONFLICT,"该用户已有其他类型的赠送会员，请等待到期后再更换类型");
            start=now;
            if(paidEnd!=null&&paidEnd.isAfter(start))start=paidEnd;
            for(var gift:unexpired)if(gift.endsAt().isAfter(start))start=gift.endsAt();
            end=start.plus(input.days(),ChronoUnit.DAYS);
        }
        // Start time for an immediate gift is assigned at commit; it is not part of the optimistic state key.
        String key=hash(input+"|"+user+"|"+paidEnd+"|"+gifts.unexpired(owner,now));
        return new Proposal(user,after,start,end,key);
    }
    Operation grant(String actor,String actorName,String owner,String requestId,Input requested,String stateKey) {
        ready();Input input=normalized(requested);
        try {UUID.fromString(requestId);}catch(RuntimeException invalid){throw failure(HttpStatus.BAD_REQUEST,"操作编号不正确");}
        String payload=hash(actor+"|"+owner+"|"+input);
        try {return tx.execute(status->{
            if(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).isEmpty())throw failure(HttpStatus.NOT_FOUND,"用户不存在");
            var replay=db.queryForList("SELECT payload_hash FROM ops_user_entitlement_operation WHERE request_id=?",requestId);
            if(!replay.isEmpty()) {
                if(!payload.equals(replay.get(0).get("payload_hash")))throw failure(HttpStatus.CONFLICT,"操作编号已用于其他发放，请重新核对");
                return receipt(requestId);
            }
            var proposal=propose(owner,input);
            if(stateKey==null||!proposal.stateKey().equals(stateKey))throw failure(HttpStatus.CONFLICT,"用户权益已变化，请刷新用户信息并重新预览确认");
            if(input.kind()==Kind.CREDITS)ledger.credit(owner,input.amount(),"admin:grant:"+requestId);
            long after=ledger.balances(owner).total();
            Instant at=clock.instant().truncatedTo(ChronoUnit.MICROS);
            db.update("""
                INSERT INTO ops_user_entitlement_operation(request_id,actor_id,actor_name,owner_id,kind,amount,plan_code,days,
                  reason,note,payload_hash,balance_before,balance_after,starts_at,ends_at,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,requestId,actor,actorName,owner,input.kind().name(),input.amount(),input.plan(),input.days(),input.reason().name(),input.note(),payload,
                    proposal.user().balance(),after,stamp(proposal.start()),stamp(proposal.end()),Timestamp.from(at));
            if(input.kind()==Kind.MEMBERSHIP)db.update("INSERT INTO membership_gift(operation_id,owner_id,plan_code,starts_at,ends_at) VALUES(?,?,?,?,?)",
                    requestId,owner,input.plan(),stamp(proposal.start()),stamp(proposal.end()));
            return receipt(requestId);
        });} catch(org.springframework.dao.DuplicateKeyException conflict) {
            throw failure(HttpStatus.CONFLICT,"操作编号已用于其他发放，请刷新核对原操作记录");
        }
    }
    Operation receipt(String requestId) {
        ready();return db.query("SELECT * FROM ops_user_entitlement_operation WHERE request_id=?",(r,n)->operation(r),requestId)
                .stream().findFirst().orElseThrow(()->failure(HttpStatus.NOT_FOUND,"尚未查到发放记录，请用原操作重试核对"));
    }
    History history(String owner,int page) {
        ready();page(page);
        var items=db.query("SELECT * FROM ops_user_entitlement_operation"+(owner==null||owner.isBlank()?"":" WHERE owner_id=?")+
                " ORDER BY created_at DESC,request_id DESC LIMIT 21 OFFSET ?",(r,n)->operation(r),
                owner==null||owner.isBlank()?new Object[]{page*20}:new Object[]{owner,page*20});
        return new History(items.stream().limit(20).toList(),items.size()>20);
    }
    private static Operation operation(ResultSet r)throws SQLException {
        return new Operation(r.getString("request_id"),r.getString("actor_id"),r.getString("actor_name"),r.getString("owner_id"),
                Kind.valueOf(r.getString("kind")),r.getLong("amount"),r.getString("plan_code"),r.getInt("days"),Reason.valueOf(r.getString("reason")),r.getString("note"),
                r.getLong("balance_before"),r.getLong("balance_after"),instant(r,"starts_at"),instant(r,"ends_at"),instant(r,"created_at"));
    }
    private static Timestamp stamp(Instant value){return value==null?null:Timestamp.from(value);}
    private static Instant instant(ResultSet row,String name)throws SQLException {var stamp=row.getTimestamp(name);return stamp==null?null:stamp.toInstant();}
    private static String hash(String value) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static void page(int page){if(page<0||page>10000)throw failure(HttpStatus.BAD_REQUEST,"页码不正确");}
    private static ResponseStatusException failure(HttpStatus status,String message){return new ResponseStatusException(status,message);}
}
