package com.qingfeng.music.infrastructure.persistence.generation;

import com.qingfeng.music.creation.QuickCreationRepository;
import com.qingfeng.music.events.WorkflowEvents;
import com.qingfeng.music.common.exception.DomainException;
import java.util.*;
import java.time.Instant;
import java.sql.Timestamp;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.State;
import com.qingfeng.music.infrastructure.persistence.usage.BoundedMusicAdmission;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;

public final class JdbcQuickCreationRepository implements QuickCreationRepository {
    private final JdbcTemplate jdbc;private final TransactionTemplate transactions;
    private final TransactionTemplate boundedTransactions;
    private int maxPending;
    private static final String RETRY_ELIGIBLE = """
        work_id=? AND id=? AND task_id IS NULL
        AND (status='FAILED' OR (status='SUBMISSION_UNKNOWN' AND error_code='LYRICS_SUBMISSION_UNKNOWN'))
        AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(6))
        AND NOT EXISTS (SELECT 1 FROM lyrics_composition_request r
          WHERE r.work_id=quick_creation.work_id AND r.request_key=quick_creation.lyrics_key
            AND r.status IN ('QUEUED','PENDING','UNKNOWN'))
        AND NOT EXISTS (SELECT 1 FROM generation_task g
          WHERE g.work_id=quick_creation.work_id AND g.request_key=quick_creation.music_key)
        """;
    private static final String SELECT="SELECT q.*,w.owner_id FROM quick_creation q JOIN music_work w ON w.id=q.work_id AND w.deleted_at IS NULL ";
    private final java.util.function.Consumer<String> diagnosticTask;
    public JdbcQuickCreationRepository(JdbcTemplate jdbc,TransactionTemplate transactions){this(jdbc,transactions,id->{});}
    private final WorkflowEvents events;
    private final String lyricJobMatch;
    public JdbcQuickCreationRepository(JdbcTemplate jdbc, TransactionTemplate transactions, java.util.function.Consumer<String> diagnosticTask) {
        this(jdbc, transactions, diagnosticTask, WorkflowEvents.NONE);
    }
    public JdbcQuickCreationRepository(JdbcTemplate jdbc, TransactionTemplate transactions,
            java.util.function.Consumer<String> diagnosticTask, WorkflowEvents events) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.boundedTransactions=new TransactionTemplate(transactions.getTransactionManager(),transactions);
        this.boundedTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.diagnosticTask = diagnosticTask;
        this.events = events;
        boolean mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        // Legacy workflow tables can retain a different collation from the AI queue.
        // Cast the workflow keys only so the queue's indexed columns remain available.
        lyricJobMatch = mysql
                ? "j.scope_id=CAST(q.work_id AS BINARY) AND j.request_key=CAST(q.lyrics_key AS BINARY)"
                : "j.scope_id=q.work_id AND j.request_key=q.lyrics_key";
    }
    public JdbcQuickCreationRepository withBoundedPendingAdmission(int maximum) {
        if (maximum<1) throw new IllegalArgumentException("Bounded Quick creation requires a positive max-pending");
        maxPending=maximum;
        return this;
    }
    private TransactionTemplate admissionTransactions() { return maxPending>0?boundedTransactions:transactions; }
    private void lockBoundedMusicGate() {
        if (maxPending<1) return;
        Integer isolation=jdbc.execute((ConnectionCallback<Integer>)java.sql.Connection::getTransactionIsolation);
        if (isolation==null || isolation!=java.sql.Connection.TRANSACTION_READ_COMMITTED)
            throw new IllegalStateException("Bounded Quick admission requires a READ_COMMITTED transaction");
        jdbc.queryForObject("SELECT kind FROM model_usage_lock WHERE kind='MUSIC' FOR UPDATE",String.class);
    }
    private int pending(String suffix,Object... args) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM quick_creation q JOIN music_work w ON w.id=q.work_id WHERE ("+BoundedMusicAdmission.PRE_GENERATION+") "+suffix,Integer.class,args);
    }
    private int musicActive(String owner) {
        String predicate=maxPending>0
                ? BoundedMusicAdmission.ACTIVE_GENERATION
                : "w.deleted_at IS NULL AND g.status IN ('QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN')";
        return jdbc.queryForObject("SELECT COUNT(*) FROM generation_task g JOIN music_work w ON w.id=g.work_id WHERE w.owner_id=? AND "+predicate,Integer.class,owner);
    }
    private void requirePendingCapacity() {
        if (maxPending>0 && pending("")>=maxPending)
            throw new DomainException("GLOBAL_GENERATION_BUSY","一键创作前置队列已满，请稍后重试。");
    }
    public Entry create(Entry entry){return admissionTransactions().execute(tx->{
        // 与额度准入及访客迁移保持相同顺序：创建者锁在作品锁之前。
        if(jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,entry.owner()).isEmpty())throw new DomainException("CREATOR_SESSION_CHANGED","登录身份已改变，请刷新后继续。");
        // 仅锁一个作品做去重准入；事务在模型调用前结束。
        lockBoundedMusicGate();
        var versions=jdbc.queryForList("SELECT version FROM music_work WHERE id=? AND owner_id=? AND deleted_at IS NULL FOR UPDATE",Long.class,entry.workId(),entry.owner());
        if(versions.isEmpty())throw new DomainException("WORK_NOT_FOUND","作品不存在或你无权访问");
        var prior=query("WHERE q.work_id=? AND q.request_key=?",entry.workId(),entry.requestKey());
        if(!prior.isEmpty()){
            var saved=prior.get(0);
            if(saved.workVersion()!=entry.workVersion()||!saved.language().equals(entry.language()))throw new DomainException("REQUEST_KEY_CONFLICT","请求标识已用于其他创作内容。");
            var approval=com.qingfeng.music.credits.CreationSpending.current();
            if (approval!=null && jdbc.queryForObject("SELECT COUNT(*) FROM quick_creation WHERE id=? AND quote_id IS NULL",Long.class,saved.id())==1)
                bindQuote(saved.id());
            return saved;
        }
        if(maxPending<1 && !query("WHERE w.owner_id=? AND q.work_id<>? AND q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC') LIMIT 1",entry.owner(),entry.workId()).isEmpty())
            throw new DomainException("PERSONAL_GENERATION_BUSY","你已有一键创作正在处理，请先查看原作品。");
        if(versions.get(0)!=entry.workVersion())throw new DomainException("WORK_VERSION_CONFLICT","作品已修改，请载入当前内容后继续。");
        if(jdbc.queryForObject("""
            SELECT COUNT(*) FROM quick_creation WHERE work_id=?
              AND (status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')
                   OR (status='SUBMISSION_UNKNOWN' AND COALESCE(error_code,'')<>'LYRICS_SUBMISSION_UNKNOWN'))
            """,Integer.class,entry.workId())>0||
           jdbc.queryForObject("SELECT COUNT(*) FROM generation_task WHERE work_id=? AND status IN ('QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN')",Integer.class,entry.workId())>0)
            throw new DomainException("QUICK_CREATION_PENDING","这份作品正在制作，请先查看原任务进度。");
        if ((maxPending>0 && pending("AND w.owner_id=?",entry.owner())>0) || musicActive(entry.owner())>0)
            throw new DomainException("PERSONAL_GENERATION_BUSY","你已有音乐正在制作，请先查看原作品。");
        requirePendingCapacity();
        jdbc.update("INSERT INTO quick_creation(id,work_id,work_version,request_key,language,status,lyrics_key,music_key,next_attempt_at,created_at,updated_at) VALUES(?,?,?,?,?,'QUEUED',?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
            entry.id(),entry.workId(),entry.workVersion(),entry.requestKey(),entry.language(),entry.lyricsKey(),entry.musicKey());
        bindQuote(entry.id());
        events.schedule(WorkflowEvents.Stage.QUICK, entry.id(), "created", null);
        // Same transaction as task creation: no worker can claim the task before its context commits.
        // Diagnostics remain optional; a failed observation must not reject a paid creation.
        try { diagnosticTask.accept(entry.id()); } catch (RuntimeException ignored) { }
        return find(entry.workId(),entry.id()).orElseThrow();
    });}
    private void bindQuote(String flow) {
        var approval=com.qingfeng.music.credits.CreationSpending.current();
        if (approval==null) return;
        if (jdbc.update("UPDATE creation_quote SET quick_flow=? WHERE id=? AND confirmed_at IS NOT NULL AND (quick_flow IS NULL OR quick_flow=?)",
                flow,approval.quoteId(),flow)!=1) throw new DomainException("CREATION_QUOTE_STALE","一键创作报价已变化。");
        jdbc.update("UPDATE quick_creation SET quote_id=? WHERE id=?",approval.quoteId(),flow);
    }
    public Optional<Entry> find(String work,String id){return query("WHERE q.work_id=? AND q.id=?",work,id).stream().findFirst();}
    public Optional<Entry> latest(String work){return query("WHERE q.work_id=? ORDER BY q.created_at DESC,q.id DESC LIMIT 1",work).stream().findFirst();}
    public Optional<Entry> claim(String token){
        var due=query("WHERE q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC') AND q.next_attempt_at<=CURRENT_TIMESTAMP(6) AND (q.lease_until IS NULL OR q.lease_until<CURRENT_TIMESTAMP(6)) ORDER BY q.next_attempt_at,q.created_at,q.id LIMIT 16");
        for(var entry:due)if(jdbc.update("UPDATE quick_creation SET lease_token=?,lease_until=TIMESTAMPADD(SECOND,180,CURRENT_TIMESTAMP(6)) WHERE id=? AND status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC') AND next_attempt_at<=CURRENT_TIMESTAMP(6) AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(6)) AND EXISTS(SELECT 1 FROM music_work w WHERE w.id=quick_creation.work_id AND w.deleted_at IS NULL)",token,entry.id())==1)return find(entry.workId(),entry.id());
        return Optional.empty();
    }
    public Optional<Entry> claim(String work,String id,String token){
        int changed=jdbc.update("""
            UPDATE quick_creation SET lease_token=?,lease_until=TIMESTAMPADD(SECOND,180,CURRENT_TIMESTAMP(6))
            WHERE work_id=? AND id=? AND status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')
              AND next_attempt_at<=CURRENT_TIMESTAMP(6) AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(6))
              AND EXISTS(SELECT 1 FROM music_work w WHERE w.id=quick_creation.work_id AND w.deleted_at IS NULL)
            """,token,work,id);
        return changed==1?find(work,id):Optional.empty();
    }
    public boolean renew(String id,String token){
        return jdbc.update("UPDATE quick_creation SET lease_until=TIMESTAMPADD(SECOND,180,CURRENT_TIMESTAMP(6)) WHERE id=? AND lease_token=?",id,token)==1;
    }
    public boolean checkpoint(String id,String token,String status,String revision,String task,String error,int delay){
        return jdbc.update("UPDATE quick_creation SET status=?,revision_id=?,task_id=?,error_code=?,next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND lease_token=? AND EXISTS(SELECT 1 FROM music_work w WHERE w.id=quick_creation.work_id AND w.deleted_at IS NULL)",status,revision,task,error,delay,id,token)==1;
    }
    public void release(String id, String token) {
        String release = "UPDATE quick_creation SET lease_token=NULL,lease_until=NULL WHERE id=? AND lease_token=?";
        if (events == WorkflowEvents.NONE) {
            jdbc.update(release, id, token);
            return;
        }
        transactions.executeWithoutResult(tx -> {
            if (jdbc.update(release, id, token) != 1) return;
            // Only the final checkpoint of this lease is actionable. The DB owns its deadline.
            record FollowUp(Instant due, Instant clock, String lyricsState) {}
            var rows = jdbc.query("""
                SELECT q.next_attempt_at,CURRENT_TIMESTAMP(6),j.state FROM quick_creation q
                LEFT JOIN ai_capacity_job j ON q.status='WRITING' AND j.lane='LYRICS'
                  AND %s
                WHERE q.id=? AND q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')
                """.formatted(lyricJobMatch), (r,n) -> new FollowUp(r.getTimestamp(1).toInstant(), r.getTimestamp(2).toInstant(), r.getString(3)), id);
            if (rows.isEmpty()) return;
            var row = rows.get(0);
            var due = row.due();
            if (row.lyricsState() != null) {
                // Completion normally wakes us immediately. A timed scan also repairs a lost notification.
                Instant recoveryScan = row.clock().plusSeconds(30);
                if (State.valueOf(row.lyricsState()).terminal()) due = row.clock();
                else if (due.isBefore(recoveryScan)) due = recoveryScan;
                jdbc.update("UPDATE quick_creation SET next_attempt_at=? WHERE id=?", Timestamp.from(due), id);
            }
            events.schedule(WorkflowEvents.Stage.QUICK, id, token, due);
        });
    }
    public boolean retry(String work,String id,String lyricsKey){return admissionTransactions().execute(tx->{
        var entry=find(work,id);
        if (entry.isEmpty()) return false;
        String owner=entry.get().owner();
        if (jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner).isEmpty()) return false;
        lockBoundedMusicGate();
        if (jdbc.queryForList("SELECT version FROM music_work WHERE id=? AND owner_id=? AND deleted_at IS NULL FOR UPDATE",Long.class,work,owner).isEmpty()) return false;
        var approval=com.qingfeng.music.credits.CreationSpending.current();
        if (approval!=null) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM creation_quote WHERE id=? AND quick_flow=?",Long.class,approval.quoteId(),id)==1) return true;
            if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM creation_quote c JOIN quick_creation q ON q.id=? WHERE c.id=?
                    AND c.retry_basis=CONCAT(q.lyrics_key,'/',COALESCE(q.quote_id,'')) AND c.confirmed_at IS NOT NULL AND c.quick_flow IS NULL
                """,Long.class,id,approval.quoteId())!=1)
                throw new DomainException("CREATION_QUOTE_STALE","原一键创作已更新，请重新核对费用。");
        }
        if (maxPending<1 && !query("""
            WHERE w.owner_id=? AND q.id<>?
              AND (q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')
                   OR (w.id=? AND q.status='SUBMISSION_UNKNOWN' AND COALESCE(q.error_code,'')<>'LYRICS_SUBMISSION_UNKNOWN'))
            LIMIT 1 FOR UPDATE
            """,owner,id,work).isEmpty()) return false;
        if (maxPending>0) {
            // Keep the existing same-work flow fence; cross-work admission uses the shared stage predicates.
            if (!query("""
                WHERE w.owner_id=? AND q.id<>? AND q.work_id=?
                  AND (q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC')
                    OR (q.status='SUBMISSION_UNKNOWN' AND COALESCE(q.error_code,'')<>'LYRICS_SUBMISSION_UNKNOWN'))
                LIMIT 1 FOR UPDATE
                """,owner,id,work).isEmpty()) return false;
            if (jdbc.queryForObject("SELECT COUNT(*) FROM quick_creation WHERE "+RETRY_ELIGIBLE,Integer.class,work,id)==0) return false;
            if (pending("AND w.owner_id=? AND q.id<>?",owner,id)>0 || musicActive(owner)>0)
                throw new DomainException("PERSONAL_GENERATION_BUSY","你已有创作正在处理，请先查看原作品。");
            // A still-held unknown flow keeps its original slot; a terminal flow needs a new one.
            if (pending("AND q.id=?",id)==0) requirePendingCapacity();
        }
        boolean changed=jdbc.update("""
            UPDATE quick_creation
            SET status=CASE WHEN revision_id IS NULL THEN 'QUEUED' ELSE 'LYRICS_READY' END,
                lyrics_key=CASE WHEN revision_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM lyrics_composition_request r
                    WHERE r.work_id=quick_creation.work_id AND r.request_key=quick_creation.lyrics_key AND r.status='SUCCEEDED'
                ) THEN ? ELSE lyrics_key END,
                error_code=NULL,next_attempt_at=CURRENT_TIMESTAMP(6),lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP(6)
            WHERE work_id=? AND id=? AND task_id IS NULL
              AND (status='FAILED' OR (status='SUBMISSION_UNKNOWN' AND error_code='LYRICS_SUBMISSION_UNKNOWN'))
              AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(6))
              AND NOT EXISTS (
                  SELECT 1 FROM lyrics_composition_request r WHERE r.work_id=quick_creation.work_id
                    AND r.request_key=quick_creation.lyrics_key AND r.status IN ('QUEUED','PENDING','UNKNOWN'))
              AND NOT EXISTS (SELECT 1 FROM generation_task g WHERE g.work_id=quick_creation.work_id AND g.request_key=quick_creation.music_key)
            """,lyricsKey,work,id)==1;
        if (changed) {
            bindQuote(id);
            events.schedule(WorkflowEvents.Stage.QUICK, id, "retry-" + lyricsKey, null);
        }
        return changed;
    });}
    private List<Entry> query(String suffix,Object...args){return jdbc.query(SELECT+suffix,(r,n)->new Entry(r.getString("id"),r.getString("owner_id"),r.getString("work_id"),r.getLong("work_version"),r.getString("request_key"),r.getString("language"),r.getString("status"),r.getString("lyrics_key"),r.getString("music_key"),r.getString("revision_id"),r.getString("task_id"),r.getString("error_code"),r.getString("lease_token"),r.getTimestamp("created_at").toInstant()),args);}
}
