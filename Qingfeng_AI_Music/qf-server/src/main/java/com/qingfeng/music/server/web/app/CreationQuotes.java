package com.qingfeng.music.server.web.app;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.creation.QuickCreationRepository;
import com.qingfeng.music.credits.*;
import com.qingfeng.music.credits.CreationSpending.Item;
import com.qingfeng.music.work.api.WorkApi;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

@Service @Profile({"mysql","test"})
public class CreationQuotes {
    public enum Action { SONG, SECTION, LYRICS, PHOTO, LINE, RHYME, SELECTION, INSPIRATION, NEW_LYRICS, AVATAR, QUICK, RETRY, VIDEO }
    public static final String HEADER = "X-Creation-Confirmation";
    public record Offer(String id, Map<Item,Long> items, long total, Instant expiresAt) {}
    public static final class Required extends RuntimeException {
        public final Offer offer;
        Required(Offer offer) { this.offer=offer; }
    }
    private record Quote(String id,String owner,String key,Action action,String work,long version,String hash,
                         String basis,Map<Item,Long> prices,Instant expiry,boolean confirmed) {
        Offer offer() { return new Offer(id,prices,prices.values().stream().mapToLong(Long::longValue).sum(),expiry); }
        boolean quick() { return action==Action.QUICK || action==Action.RETRY; }
    }
    private record Retry(String basis, boolean needsLyrics, boolean hasTask) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final WorkApi works;
    private final CreditsLedger credits;
    private final CreditsPricing pricing;
    private final LyricFreeAllowance lyrics;
    private final DailyQuota daily;
    private final ObjectMapper json;

    public CreationQuotes(JdbcTemplate db,org.springframework.transaction.PlatformTransactionManager manager,
            WorkApi works,CreditsLedger credits,CreditsPricing pricing,LyricFreeAllowance lyrics,DailyQuota daily,ObjectMapper json) {
        this.db=db;
        this.tx=new TransactionTemplate(manager);
        // The existing creator row serializes this owner's quotes. Other owners must be able
        // to insert into gaps scanned by the request-key lookup and expired-quote cleanup.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.works=works;this.credits=credits;
        this.pricing=pricing;this.lyrics=lyrics;this.daily=daily;this.json=json;
    }

    public <T> T execute(Action action,String owner,String work,String key,Object intent,Supplier<T> run) {
        return execute(action,owner,work,key,intent,null,0,run);
    }

    public <T> T execute(Action action,String owner,String work,String key,Object intent,String flow,long videoCost,Supplier<T> run) {
        if (!pricing.enabled() && action!=Action.VIDEO) return run.get();
        if (key==null || key.isBlank() || key.length()>100) throw error("CREATION_KEY_REQUIRED","请提供本次创作的请求编号。");
        var request=(ServletRequestAttributes)RequestContextHolder.getRequestAttributes();
        String receipt=request==null?null:request.getRequest().getHeader(HEADER);
        String hash=digest(json.writeValueAsBytes(intent));
        var decision=tx.execute(status -> decide(action,owner,work,key,hash,flow,videoCost,receipt));
        if (receipt==null) throw new Required(decision.offer());
        return spending(decision).dispatch(run);
    }

    private Quote decide(Action action,String owner,String work,String key,String hash,String flow,long videoCost,String receipt) {
        if (db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner).isEmpty())
            throw error("CREATOR_SESSION_CHANGED","请刷新登录身份。");
        if (work!=null) works.requireAdjustmentAccess(owner,work);
        long version=work==null?-1:works.get(owner,work).version();
        var prior=db.query("SELECT * FROM creation_quote WHERE creator_id=? AND request_key=? FOR UPDATE",this::read,owner,key)
                .stream().findFirst().orElse(null);
        if (prior!=null && (prior.action()!=action || !Objects.equals(prior.work(),work) || !prior.hash().equals(hash)))
            throw error("REQUEST_KEY_CONFLICT","该请求编号已用于其他创作内容。");
        if (receipt!=null && (prior==null || !prior.id().equals(receipt))) throw stale();
        if (prior!=null && prior.confirmed() && usedOrLinked(prior)) return prior;
        Retry retry=action==Action.RETRY?retry(owner,work,flow):null;
        String basis=retry==null?null:retry.basis();
        var items=prices(action,owner,work,retry,videoCost);
        var now=db.queryForObject("SELECT CURRENT_TIMESTAMP",Timestamp.class).toInstant();
        if (prior!=null && (version!=prior.version() || !prior.prices().equals(items) || !Objects.equals(basis,prior.basis()) || !prior.expiry().isAfter(now))) {
            if (receipt!=null) throw stale();
            db.update("DELETE FROM creation_quote WHERE id=?",prior.id());
            prior=null;
        }
        if (prior==null) {
            db.update("DELETE FROM creation_quote WHERE creator_id=? AND confirmed_at IS NULL AND expires_at<=CURRENT_TIMESTAMP",owner);
            String id=UUID.randomUUID().toString();var expiry=now.plusSeconds(600);
            db.update("INSERT INTO creation_quote(id,creator_id,request_key,action_name,work_id,work_version,intent_hash,retry_basis,music_price,lyrics_price,rewrite_price,video_price,avatar_price,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    id,owner,key,action.name(),work,version,hash,basis,items.getOrDefault(Item.MUSIC,-1L),items.getOrDefault(Item.LYRICS,-1L),
                    items.getOrDefault(Item.REWRITE,-1L),items.getOrDefault(Item.VIDEO,-1L),items.getOrDefault(Item.AVATAR,-1L),Timestamp.from(expiry));
            return new Quote(id,owner,key,action,work,version,hash,basis,items,expiry,false);
        }
        if (receipt!=null) {
            if (credits.balance(owner)<prior.offer().total()) throw error("INSUFFICIENT_CREDITS","积分余额不足。");
            db.update("UPDATE creation_quote SET confirmed_at=COALESCE(confirmed_at,CURRENT_TIMESTAMP) WHERE id=?",prior.id());
        }
        return prior;
    }

    private boolean usedOrLinked(Quote q) {
        if (db.queryForObject("SELECT COUNT(*) FROM creation_quote_use WHERE quote_id=?",Long.class,q.id())>0) return true;
        return q.quick() && db.queryForObject("SELECT COUNT(*) FROM creation_quote WHERE id=? AND quick_flow IS NOT NULL",Long.class,q.id())>0;
    }

    private Retry retry(String owner,String work,String flow) {
        var found=db.query("""
                SELECT q.lyrics_key,q.quote_id,q.revision_id,r.status,g.id
                FROM quick_creation q JOIN music_work w ON w.id=q.work_id
                LEFT JOIN lyrics_composition_request r ON r.work_id=q.work_id AND r.request_key=q.lyrics_key
                LEFT JOIN generation_task g ON g.work_id=q.work_id AND g.request_key=q.music_key
                WHERE q.id=? AND q.work_id=? AND w.owner_id=? AND w.deleted_at IS NULL
                """,(r,n)-> {
                    boolean needsLyrics=r.getString(3)==null && !"SUCCEEDED".equals(r.getString(4));
                    boolean hasTask=r.getString(5)!=null;
                    if (!hasTask && needsLyrics && ("UNKNOWN".equals(r.getString(4)) || "PENDING".equals(r.getString(4))))
                        throw error("LYRICS_SUBMISSION_UNKNOWN","原写词请求仍在核对中，请稍后刷新原任务。");
                    return new Retry(r.getString(1)+"/"+Objects.toString(r.getString(2),""),needsLyrics,hasTask);
                },flow,work,owner);
        if (found.isEmpty()) throw error("QUICK_CREATION_NOT_FOUND","创作记录不存在。");
        return found.get(0);
    }

    private Map<Item,Long> prices(Action action,String owner,String work,Retry retry,long videoCost) {
        var items=new EnumMap<Item,Long>(Item.class);
        switch(action) {
            case SONG, SECTION -> items.put(Item.MUSIC,pricing.cost(CreditsPricing.Kind.MUSIC));
            case LYRICS, PHOTO -> items.put(Item.LYRICS,lyrics.freeAvailable(owner,work)?0:pricing.cost(CreditsPricing.Kind.LYRICS));
            case NEW_LYRICS -> items.put(Item.LYRICS,0L);
            case AVATAR -> items.put(Item.AVATAR,com.qingfeng.music.server.avatar.AvatarGenerationService.AVATAR_COST);
            case QUICK, RETRY -> {
                if (retry!=null && retry.hasTask()) { items.put(Item.MUSIC,0L); break; }
                if (retry==null || retry.needsLyrics())
                    items.put(Item.LYRICS,lyrics.freeAvailable(owner,work)?0:pricing.cost(CreditsPricing.Kind.LYRICS));
                items.put(Item.MUSIC,pricing.cost(CreditsPricing.Kind.MUSIC));
            }
            case LINE, RHYME, SELECTION, INSPIRATION -> {
                long limit=pricing.freePerDay(CreditsPricing.Kind.REWRITE);
                items.put(Item.REWRITE,limit<0 || limit>0 && daily.remaining(owner,DailyQuota.REWRITE,limit)>0?0:pricing.cost(CreditsPricing.Kind.REWRITE));
            }
            case VIDEO -> items.put(Item.VIDEO,videoCost);
        }
        return items;
    }

    public Offer offerForConversation(Action action,String owner,String work,String key,Object intent,String flow) {
        String fingerprint=digest(json.writeValueAsBytes(intent));
        return tx.execute(status -> decide(action,owner,work,key,fingerprint,flow,0,null)).offer();
    }
    public CreationSpending confirmForConversation(Action action,String owner,String work,String key,Object intent,String flow,String receipt) {
        if (receipt==null || receipt.isBlank()) throw stale();
        String fingerprint=digest(json.writeValueAsBytes(intent));
        return spending(tx.execute(status -> decide(action,owner,work,key,fingerprint,flow,0,receipt)));
    }

    public CreationSpending quickStage(QuickCreationRepository.Entry flow) {
        if (!pricing.enabled()) return null;
        var found=db.query("SELECT c.* FROM creation_quote c JOIN quick_creation q ON q.quote_id=c.id WHERE q.id=? AND q.work_id=? AND c.work_id=q.work_id AND c.creator_id=? AND c.confirmed_at IS NOT NULL",
                this::read,flow.id(),flow.workId(),flow.owner());
        if (found.size()!=1) throw error("CREATION_QUOTE_REQUIRED","请重新确认一键创作的剩余费用。");
        return spending(found.get(0));
    }

    private CreationSpending spending(Quote q) {
        return new CreationSpending(q.id(),(owner,work,key,item,actual)->consume(q,owner,work,key,item,actual));
    }

    private void consume(Quote q,String owner,String work,String key,Item item,long actual) {
        if (!q.owner().equals(owner) || !Objects.equals(q.prices().get(item),actual)) throw stale();
        if (q.action()==Action.NEW_LYRICS) {
            // Applying the user's chosen music settings may already have advanced this new draft's version.
            if (!q.key().equals(work) || !q.key().equals(key)) throw stale();
            works.get(owner,work);
        } else if (work!=null && !work.equals(q.work())) throw stale();
        if (q.work()!=null) {
            var versions=db.queryForList("SELECT version FROM music_work WHERE owner_id=? AND id=? AND deleted_at IS NULL FOR UPDATE",Long.class,owner,q.work());
            if (versions.isEmpty() || versions.get(0)!=q.version()) throw stale();
        }
        var active=db.queryForList("SELECT id FROM creation_quote WHERE id=? AND confirmed_at IS NOT NULL AND (expires_at>CURRENT_TIMESTAMP OR quick_flow IS NOT NULL) FOR UPDATE",String.class,q.id());
        if (active.isEmpty()) throw stale();
        if (q.quick()) {
            String field=item==Item.LYRICS?"lyrics_key":"music_key";
            if (db.queryForList("SELECT id FROM quick_creation WHERE work_id=? AND quote_id=? AND "+field+"=? FOR UPDATE",String.class,q.work(),q.id(),key).isEmpty())
                throw stale();
        } else if (q.action()!=Action.SELECTION && !q.key().equals(key)) throw stale();
        var previous=db.queryForList("SELECT business_key FROM creation_quote_use WHERE quote_id=? AND item=?",String.class,q.id(),item.name());
        if (previous.isEmpty())
            db.update("INSERT INTO creation_quote_use(quote_id,item,business_key,amount) VALUES(?,?,?,?)",q.id(),item.name(),key,actual);
        else if (!key.equals(previous.get(0))) throw stale();
    }

    private Quote read(ResultSet rs,int row) throws SQLException {
        var prices=new EnumMap<Item,Long>(Item.class);
        for (var item:Item.values()) {
            long value=rs.getLong(item.name().toLowerCase(Locale.ROOT)+"_price");
            if (value>=0) prices.put(item,value);
        }
        return new Quote(rs.getString("id"),rs.getString("creator_id"),rs.getString("request_key"),Action.valueOf(rs.getString("action_name")),
                rs.getString("work_id"),rs.getLong("work_version"),rs.getString("intent_hash"),rs.getString("retry_basis"),prices,
                rs.getTimestamp("expires_at").toInstant(),rs.getTimestamp("confirmed_at")!=null);
    }
    public static String digest(byte[] bytes) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static DomainException stale(){return error("CREATION_QUOTE_STALE","创作内容、权益或报价已变化，请重新核对费用并确认。");}
    private static DomainException error(String code,String message){return new DomainException(code,message);}
}
