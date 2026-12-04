package com.qingfeng.music.infrastructure.persistence.usage;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.usage.UsageBudget;
import com.qingfeng.music.lyrics.application.CompositionRequests;
import java.sql.Timestamp;
import java.sql.Connection;
import java.time.*;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;

/** 用数据库行锁串行化准入，跨进程及重启后仍有效。锁只覆盖短事务，不覆盖模型 HTTP 调用。 */
public final class JdbcUsageBudget implements UsageBudget {
    public record Limits(int dailyPerCreator, int dailyGlobal, int concurrentPerCreator, int concurrentGlobal) {
        public Limits {
            if (dailyPerCreator < -1 || dailyGlobal < -1 || concurrentPerCreator < -1 || concurrentGlobal < -1)
                throw new IllegalArgumentException("生成额度仅支持-1、0或正整数：-1为不限制，0为禁止新增请求");
        }
    }
    public record Allowance(int dailyLimit, int dailyRemaining, int concurrentLimit, int active, Instant resetsAt, boolean dailyUnlimited, boolean concurrentUnlimited) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate boundedTransactions;
    private final Map<Kind, Limits> limits;
    private final Clock clock;
    private final ZoneId zone;
    private final String sessionLock;
    public JdbcUsageBudget(JdbcTemplate jdbc, TransactionTemplate transactions, Map<Kind, Limits> limits, Clock clock, ZoneId zone) {
        this.jdbc=jdbc;this.transactions=transactions;this.limits=Map.copyOf(limits);this.clock=clock;this.zone=zone;
        boundedTransactions=new TransactionTemplate(transactions.getTransactionManager(),transactions);
        boundedTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        boolean mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        sessionLock = mysql ? " FOR SHARE" : " FOR UPDATE";
    }
    private MusicAdmissionPermits musicPermits;
    private boolean strictMusicAdmission;
    public JdbcUsageBudget withStrictMusicAdmission(boolean enabled) {
        if (enabled && (limits.get(Kind.MUSIC).concurrentGlobal()<1 || musicPermits!=null))
            throw new IllegalStateException("Bounded music admission requires a positive global limit and disabled permits");
        strictMusicAdmission=enabled;
        return this;
    }
    public JdbcUsageBudget enableMusicPermits() {
        if (strictMusicAdmission) throw new IllegalStateException("Bounded music admission cannot use music permits");
        var cap=limits.get(Kind.MUSIC);
        if(cap.dailyGlobal()>=0 || cap.concurrentGlobal()<1)
            throw new IllegalStateException("Music permits require a positive concurrent limit and unlimited global daily quota");
        musicPermits=new MusicAdmissionPermits(jdbc);
        transactions.executeWithoutResult(tx -> musicPermits.reset());
        return this;
    }
    private com.qingfeng.music.credits.CreditsLedger credits;
    private com.qingfeng.music.credits.CreditConsumptions consumptions;
    private com.qingfeng.music.credits.CreditsPricing pricing;
    private com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance;
    public JdbcUsageBudget withCredits(com.qingfeng.music.credits.CreditsLedger credits, com.qingfeng.music.credits.CreditConsumptions consumptions, com.qingfeng.music.credits.CreditsPricing pricing) {
        this.credits=credits;this.consumptions=consumptions;this.pricing=pricing;return this;
    }
    public JdbcUsageBudget withLyricFreeAllowance(com.qingfeng.music.credits.LyricFreeAllowance allowance) {
        this.lyricFreeAllowance=allowance;return this;
    }
    private String reference(Kind kind,String work,String key){return com.qingfeng.music.credits.CreditReferences.of(kind.name(),work,key);}
    /** 只有音乐和歌词是计费创作；价格来自统一定价服务，扣费与额度预留在同一事务内提交。 */
    private void charge(String owner,String work,String key,Kind kind){
        var approval=com.qingfeng.music.credits.ConfirmedCreation.current();
        if(credits==null||pricing==null||!pricing.enabled()){
            if(approval!=null)approval.checkCharge(owner,work,key,kind,0);
            return;
        }
        var priced=kind==Kind.MUSIC?com.qingfeng.music.credits.CreditsPricing.Kind.MUSIC:kind==Kind.LYRICS?com.qingfeng.music.credits.CreditsPricing.Kind.LYRICS:null;
        if(priced==null)return;
        boolean free=kind==Kind.LYRICS&&lyricFreeAllowance!=null&&lyricFreeAllowance.reserve(owner,work,key);
        long cost=free?0:pricing.cost(priced);
        if(approval!=null)approval.checkCharge(owner,work,key,kind,cost);
        com.qingfeng.music.credits.CreationSpending.consume(owner,work,key,
                com.qingfeng.music.credits.CreationSpending.Item.valueOf(kind.name()),cost);
        if(free)return;
        credits.debit(owner,cost,reference(kind,work,key));
        // 消费流水目前只覆盖歌词生成；歌曲生成沿用原有记账口径，不在本次改动范围内。
        if(consumptions!=null&&kind==Kind.LYRICS)consumptions.reserved(owner,work,key,com.qingfeng.music.credits.CreditConsumptions.TYPE_LYRICS,cost);
    }
    public void reserve(String owner, String work, String key, Kind kind) {
        reserve(owner, work, key, kind, false);
    }

    @Override public void reserveQueued(String owner, String work, String key, Kind kind) {
        if (kind != Kind.LYRICS && kind != Kind.COVER) throw new IllegalArgumentException("Invalid queued usage kind");
        reserve(owner, work, key, kind, true);
    }

    private void reserve(String owner, String work, String key, Kind kind, boolean queued) {
        boolean boundedMusic=strictMusicAdmission && kind==Kind.MUSIC;
        (boundedMusic?boundedTransactions:transactions).executeWithoutResult(tx -> {
            if (boundedMusic) requireFreshAdmissionReads();
            // Serialize with guest migration before charging or creating an owner-scoped reservation.
            if(jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).isEmpty()
                // The creator lock serializes ownership changes. A shared session lock also
                // fences expiry/revocation while supporting the worker's SELECT-only account.
                ||jdbc.queryForList("SELECT token_hash FROM creator_session WHERE creator_id=? AND expires_at>CURRENT_TIMESTAMP"+sessionLock,owner).isEmpty())
                throw new DomainException("CREATOR_SESSION_CHANGED","登录身份已改变，请刷新后重试；本机草稿已保留");
            if (boundedMusic) lockMusicAdmission();
            var owners=jdbc.query("SELECT owner_id FROM music_work WHERE id=? AND deleted_at IS NULL"+(boundedMusic?" FOR UPDATE":""),(rs,n)->rs.getString(1),work);
            if(owners.isEmpty()||!owner.equals(owners.get(0)))throw new DomainException("CREATOR_SESSION_CHANGED","作品归属已改变，请刷新后重试");
            boolean usePermits=kind==Kind.MUSIC && musicPermits!=null;
            var cap=limits.get(kind);
            if (!boundedMusic && !usePermits && (!queued || cap.dailyGlobal()>=0)) jdbc.queryForObject("SELECT kind FROM model_usage_lock WHERE kind=? FOR UPDATE", String.class, kind.name());
            boolean reserved=count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind=? AND work_id=? AND request_key=?", kind.name(),work,key)>0;
            if (boundedMusic && reserved && count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind='MUSIC' AND work_id=? AND request_key=? AND owner_id=?",work,key,owner)!=1)
                throw new DomainException("CREATOR_SESSION_CHANGED","原创作预留归属已变化，请核对原任务。");
            if (reserved) {
                if (boundedMusic && count("SELECT COUNT(*) FROM generation_task WHERE work_id=? AND request_key=?",work,key)==0)
                    throw new DomainException("MUSIC_RESERVATION_UNRESOLVED","原创作预留缺少任务回执，请核对原请求，勿重复生成。");
                return;
            }
            var day=LocalDate.now(clock.withZone(zone));
            if (cap.dailyPerCreator()>=0 && count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind=? AND usage_day=? AND owner_id=?",kind.name(),java.sql.Date.valueOf(day),owner)>=cap.dailyPerCreator())
                throw new DomainException("PERSONAL_DAILY_QUOTA_EXCEEDED","今日创作次数已用完，请明天再来；已保存的内容不会丢失。");
            if (cap.dailyGlobal()>=0 && count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind=? AND usage_day=?",kind.name(),java.sql.Date.valueOf(day))>=cap.dailyGlobal())
                throw new DomainException("GLOBAL_DAILY_QUOTA_EXCEEDED","今日创作名额已满，请明天再来。");
            if (cap.concurrentPerCreator()>=0 && active(kind,owner)+(boundedMusic?quickPending(owner,work,key):0)>=cap.concurrentPerCreator())
                throw new DomainException("PERSONAL_GENERATION_BUSY","你已有创作正在处理或核对中，请完成后再试。");
            if (!queued && (usePermits ? !musicPermits.take(cap.concurrentGlobal(),()->active(kind,null))
                    : cap.concurrentGlobal()>=0 && active(kind,null)>=cap.concurrentGlobal()))
                throw new DomainException("GLOBAL_GENERATION_BUSY","当前创作人数较多，请稍后再试。");
            var approval=com.qingfeng.music.credits.ConfirmedCreation.current();
            if(approval!=null){
                var version=jdbc.queryForObject("SELECT version FROM music_work WHERE owner_id=? AND id=? AND deleted_at IS NULL FOR UPDATE",Long.class,owner,work);
                approval.checkWork(owner,work,version);
            }
            charge(owner,work,key,kind);
            jdbc.update("INSERT INTO model_usage_reservation(kind,work_id,request_key,owner_id,usage_day,created_at) VALUES(?,?,?,?,?,?)",kind.name(),work,key,owner,java.sql.Date.valueOf(day),Timestamp.from(clock.instant()));
        });
    }
    @Override public void retryArchive(java.util.function.BooleanSupplier transition) {
        if (strictMusicAdmission) throw new IllegalStateException("Bounded archive admission requires owner, work and task context");
        transactions.executeWithoutResult(tx -> UsageBudget.super.retryArchive(transition));
    }
    @Override public void retryArchive(String owner,String work,String task,java.util.function.BooleanSupplier transition) {
        if (!strictMusicAdmission) { retryArchive(transition); return; }
        boundedTransactions.executeWithoutResult(tx -> {
            requireFreshAdmissionReads();
            if (jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).isEmpty())
                throw new DomainException("CREATOR_SESSION_CHANGED","创作者归属已变化，请刷新后重试。");
            lockMusicAdmission();
            if (jdbc.queryForList("SELECT id FROM music_work WHERE id=? AND owner_id=? AND deleted_at IS NULL FOR UPDATE",work,owner).isEmpty())
                throw new DomainException("CREATOR_SESSION_CHANGED","作品归属已变化，请刷新后重试。");
            record ArchiveState(String status,String providerTask,String error) {}
            var rows=jdbc.query("SELECT status,provider_task_id,last_error_code FROM generation_task WHERE id=? AND work_id=? FOR UPDATE",
                    (r,n)->new ArchiveState(r.getString(1),r.getString(2),r.getString(3)),task,work);
            if (rows.isEmpty()) throw archiveConflict();
            var current=rows.get(0);
            // A repeat of the same already-admitted repair must not consume another slot.
            if ("SAVING".equals(current.status())) return;
            if (!"SUCCEEDED".equals(current.status()) && !"FAILED".equals(current.status())) throw archiveConflict();
            boolean alreadyCounted=current.providerTask()==null && "CHECKING_CLOSED".equals(current.error());
            var cap=limits.get(Kind.MUSIC);
            int otherActive=active(Kind.MUSIC,owner)-(alreadyCounted?1:0)+quickPending(owner,null,null);
            if (cap.concurrentPerCreator()>=0 && otherActive>=cap.concurrentPerCreator())
                throw new DomainException("PERSONAL_GENERATION_BUSY","你已有创作正在处理，请完成后再恢复归档。");
            if (!alreadyCounted && active(Kind.MUSIC,null)>=cap.concurrentGlobal())
                throw new DomainException("GLOBAL_GENERATION_BUSY","当前创作任务较多，请稍后恢复归档。");
            if (!transition.getAsBoolean()) throw archiveConflict();
        });
    }
    private DomainException archiveConflict() {
        return new DomainException("ARCHIVE_RETRY_CONFLICT","当前任务不能重新归档，请刷新状态。");
    }
    private void lockMusicAdmission() {
        jdbc.queryForObject("SELECT kind FROM model_usage_lock WHERE kind='MUSIC' FOR UPDATE",String.class);
    }
    private void requireFreshAdmissionReads() {
        Integer isolation=jdbc.execute((ConnectionCallback<Integer>)Connection::getTransactionIsolation);
        if (isolation==null || isolation!=Connection.TRANSACTION_READ_COMMITTED)
            throw new IllegalStateException("Bounded music admission requires a READ_COMMITTED transaction");
    }
    private int quickPending(String owner,String work,String key) {
        String sql="SELECT COUNT(*) FROM quick_creation q JOIN music_work w ON w.id=q.work_id WHERE ("
                +BoundedMusicAdmission.PRE_GENERATION+") AND w.owner_id=?";
        // Only the same owner's exact work and music request may hand its held slot to generation.
        return work==null?count(sql,owner):count(sql+" AND NOT (q.work_id=? AND q.music_key=?)",owner,work,key);
    }
    @Override
    public void reserveArchiveRetry() {
        if (strictMusicAdmission) throw new IllegalStateException("Bounded archive admission requires owner, work and task context");
        if (musicPermits!=null && !musicPermits.take(limits.get(Kind.MUSIC).concurrentGlobal(),()->active(Kind.MUSIC,null)))
            throw new DomainException("GLOBAL_GENERATION_BUSY","当前创作人数较多，请稍后再试。");
    }
    public void resetMusicPermits() {
        if (musicPermits!=null) musicPermits.reset();
    }
    public Allowance allowance(String owner, Kind kind) {
        var day=LocalDate.now(clock.withZone(zone));var cap=limits.get(kind);
        int used=count("SELECT COUNT(*) FROM model_usage_reservation WHERE kind=? AND usage_day=? AND owner_id=?",kind.name(),java.sql.Date.valueOf(day),owner);
        int ownerActive=active(kind,owner)+(strictMusicAdmission && kind==Kind.MUSIC?quickPending(owner,null,null):0);
        return new Allowance(cap.dailyPerCreator(),cap.dailyPerCreator()<0?-1:Math.max(0,cap.dailyPerCreator()-used),cap.concurrentPerCreator(),ownerActive,day.plusDays(1).atStartOfDay(zone).toInstant(),cap.dailyPerCreator()<0,cap.concurrentPerCreator()<0);
    }
    public boolean cancelMusic(String work,String key,java.util.function.BooleanSupplier cancel){
        return Boolean.TRUE.equals(transactions.execute(tx->{
            // 统一锁序：先读归属（非锁定），再按 creator → usage_lock → credit_lock 加锁，与 reserve 保持一致。
            var owners=jdbc.query("SELECT owner_id FROM model_usage_reservation WHERE kind='MUSIC' AND work_id=? AND request_key=?",(rs,n)->rs.getString(1),work,key);
            if(!owners.isEmpty() && owners.get(0)!=null) jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owners.get(0));
            jdbc.queryForObject("SELECT kind FROM model_usage_lock WHERE kind='MUSIC' FOR UPDATE",String.class);
            if(!cancel.getAsBoolean())return false;
            if(credits!=null && !owners.isEmpty()) credits.refund(owners.get(0),reference(Kind.MUSIC,work,key));
            jdbc.update("DELETE FROM model_usage_reservation WHERE kind='MUSIC' AND work_id=? AND request_key=?",work,key);
            return true;
        }));
    }
    private int active(Kind kind, String owner) {
        if (kind==Kind.MUSIC && strictMusicAdmission) {
            String from=owner==null?"generation_task g":"generation_task g JOIN music_work w ON w.id=g.work_id";
            String sql="SELECT COUNT(*) FROM "+from+" WHERE "+BoundedMusicAdmission.ACTIVE_GENERATION;
            return owner==null?count(sql):count(sql+" AND w.owner_id=?",owner);
        }
        String table=switch(kind){case MUSIC->"generation_task";case LYRICS->"lyrics_composition_request";case TIMING->"media_lyrics_timeline";case COVER->"cover_edit_task";};
        String states=switch(kind){case MUSIC,COVER->"'QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN'";case LYRICS->"'PENDING','QUEUED'";case TIMING->"'FETCHING'";};
        String column=kind==Kind.TIMING?"state":"status";
        if (kind==Kind.MUSIC && owner==null) return count("""
            SELECT COUNT(*) FROM generation_task WHERE status IN ('QUEUED','SUBMITTING','RUNNING','SAVING')
              OR (status='SUBMISSION_UNKNOWN' AND (provider_task_id IS NOT NULL
                OR updated_at>TIMESTAMPADD(SECOND,-?,CURRENT_TIMESTAMP)))
            """, com.qingfeng.music.generation.application.ExecutionRepository.CHECKING_GRACE_SECONDS);
        String sql="SELECT COUNT(*) FROM "+table+" r JOIN music_work w ON w.id=r.work_id WHERE r."+column+" IN ("+states+")";
        if (kind==Kind.LYRICS) {
            sql+=" AND w.deleted_at IS NULL AND (r.status='QUEUED' OR r.created_at>TIMESTAMPADD(SECOND,-"+CompositionRequests.PENDING_TIMEOUT_SECONDS+",CURRENT_TIMESTAMP))";
        }
        if (kind==Kind.TIMING) {
            sql+=" AND w.deleted_at IS NULL AND r.updated_at>=TIMESTAMPADD(SECOND,-"
                +com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository.FETCH_TIMEOUT_SECONDS+",CURRENT_TIMESTAMP)";
        }
        return owner==null?count(sql):count(sql+" AND w.owner_id=?",owner);
    }
    private int count(String sql, Object... args) { return jdbc.queryForObject(sql,Integer.class,args); }
}
