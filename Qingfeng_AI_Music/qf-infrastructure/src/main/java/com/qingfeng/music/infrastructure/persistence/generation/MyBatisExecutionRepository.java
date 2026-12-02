package com.qingfeng.music.infrastructure.persistence.generation;

import com.qingfeng.music.generation.application.ExecutionRepository;
import java.time.Instant;
import java.util.function.IntSupplier;
import com.qingfeng.music.events.WorkflowEvents;
import com.qingfeng.music.events.WorkflowEvents.Stage;
import java.util.*;

public final class MyBatisExecutionRepository implements ExecutionRepository {
    private final ExecutionMapper mapper;
    public MyBatisExecutionRepository(ExecutionMapper mapper) { this.mapper=mapper; }
    private boolean mysql;
    private boolean sharedAccountLimits;
    public MyBatisExecutionRepository shareVocalAccountLimits(boolean value) {
        sharedAccountLimits=value;
        return this;
    }
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    private org.springframework.transaction.support.TransactionTemplate transactions;
    private org.springframework.transaction.support.TransactionTemplate claimTransactions;
    private com.qingfeng.music.credits.CreditsLedger credits;
    private com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance;
    private java.util.function.Consumer<String> automaticCover = task -> {};
    private java.util.function.Consumer<String> archivedLyrics;
    private java.util.function.Consumer<String> completedMusic = task -> {};
    public MyBatisExecutionRepository withCompletedMusic(java.util.function.Consumer<String> callback) {
        this.completedMusic = java.util.Objects.requireNonNull(callback);
        return this;
    }
    public MyBatisExecutionRepository withArchivedLyrics(java.util.function.Consumer<String> callback){this.archivedLyrics=callback;return this;}
    public MyBatisExecutionRepository withCredits(org.springframework.jdbc.core.JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate transactions, com.qingfeng.music.credits.CreditsLedger credits){
        mysql=Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        this.jdbc=jdbc;this.transactions=transactions;this.credits=credits;
        this.claimTransactions=new org.springframework.transaction.support.TransactionTemplate(transactions.getTransactionManager());
        this.claimTransactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.claimTransactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.claimTransactions.setTimeout(10);
        return this;
    }
    public MyBatisExecutionRepository withLyricFreeAllowance(com.qingfeng.music.credits.LyricFreeAllowance allowance){
        this.lyricFreeAllowance=allowance;return this;
    }
    public MyBatisExecutionRepository withAutomaticCover(java.util.function.Consumer<String> enqueue){
        this.automaticCover=enqueue;return this;
    }
    public boolean lockProvider(String provider,String token,Instant now,Instant until) { mapper.ensureProvider(provider);return mapper.lock(provider,token,now,until)==1; }
    public void unlockProvider(String provider,String token) { mapper.unlock(provider,token); }
    public Optional<Execution> claim(String provider,String token,Instant now,Instant until,Phase phase,int maxInFlight) {
        if(maxInFlight<0)throw new IllegalArgumentException("音乐在途并发上限不能为负数");
        if(claimTransactions==null)throw new IllegalStateException("任务领取必须配置独立短事务");
        return claimTransactions.execute(tx->{
            if (mysql && phase == Phase.ARCHIVE) {
                // Avoid touching account gates on idle scans. With work ready, always lock the
                // legacy provider gate before the task, in the same order as older workers.
                if (mapper.nextArchive(provider,now,false) == null || !gate(provider,token,now,true))
                    return Optional.empty();
                String id = mapper.nextArchive(provider,now,true);
                if (id == null || mapper.claim(id,provider,phase.name(),false,token,now,until) != 1)
                    return Optional.empty();
                return Optional.of(claimed(id,token,now));
            }
            var candidates=mapper.candidates(provider,now,phase.name(),true);
            if(candidates.isEmpty())return Optional.empty();
            boolean submitting=phase==Phase.SUBMIT || phase==Phase.ANY;
            // Readers share the legacy lease gate. Only new submissions serialize capacity decisions.
            boolean shared=mysql && !submitting;
            boolean grouped = submitting && sharedAccountLimits && com.qingfeng.music.generation.application.MusicAccounts.isSuno(provider);
            String account = grouped ? com.qingfeng.music.generation.application.MusicAccounts.musicQueue(provider) : provider;
            if (!account.equals(provider) && !gate(account,token,now,false)) return Optional.empty();
            if (!gate(provider,token,now,shared)) return Optional.empty();
            int occupied = submitting ? mapper.inFlight(account,now) : 0;
            if (grouped) occupied += mapper.inFlight(com.qingfeng.music.generation.application.MusicAccounts.vocalQueue(account),now);
            boolean allowSubmission=submitting && occupied<maxInFlight;
            if(!allowSubmission && phase==Phase.SUBMIT)return Optional.empty();
            if(!allowSubmission && phase==Phase.ANY)candidates=mapper.candidates(provider,now,phase.name(),false);
            for(String id:candidates) if(mapper.claim(id,provider,phase.name(),allowSubmission,token,now,until)==1) {
                return Optional.of(claimed(id,token,now));
            }
            return Optional.empty();
        });
    }
    private Execution claimed(String id, String token, Instant now) {
        var row = mapper.find(id);
        if ("SAVING".equals(row.status)) {
            mapper.interruptArchiveAttempts(id, now);
            mapper.attempt(token, id, "ARCHIVE", now);
        }
        return new Execution(MyBatisTaskRepository.toTask(row),row.providerTaskId,row.audioUrl,row.submitAttempts,row.archiveAttempts,row.queryFailures,token);
    }
    private boolean gate(String queue,String token,Instant now,boolean shared) {
        String held=shared ? mapper.sharedGate(queue,token,now) : mapper.claimGate(queue,token,now);
        if (held!=null) return true;
        mapper.ensureProvider(queue);
        return mapper.claimGate(queue,token,now)!=null;
    }
    public void release(String task,String token) { mapper.release(task,token); }
    public boolean renew(String provider,String task,String token,Instant now,Instant until){return mapper.renewTask(task,token,now,until)==1;}
    public boolean startSubmission(String task,String token,Instant now) { return mapper.start(task,token,now)==1; }
    private Runnable resetMusicPermits = () -> {};
    public MyBatisExecutionRepository withPermitReset(Runnable reset) {
        resetMusicPermits=reset;
        return this;
    }
    private WorkflowEvents events = WorkflowEvents.NONE;

    public MyBatisExecutionRepository withWorkflowEvents(WorkflowEvents events) {
        this.events = Objects.requireNonNull(events);
        return this;
    }

    private boolean transition(Stage stage, String task, String occurrence, Instant due, IntSupplier update) {
        if (events == WorkflowEvents.NONE) return update.getAsInt() == 1;
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            if (update.getAsInt() != 1) return false;
            events.schedule(stage, task, occurrence, due);
            return true;
        }));
    }

    public boolean deferUnaccepted(String task,String token,String code,Instant now,Instant next){
        return transition(Stage.SUBMIT, task, token, next, () -> mapper.deferUnaccepted(task,token,code,now,next));
    }
    public void accepted(String task,String external,Instant now,Instant next) {
        if (transition(Stage.QUERY, task, "accepted", next, () -> mapper.accepted(task,external,now,next))) return;
        // A paid provider can acknowledge after the user closed checking. Persist that receipt
        // and force other writers to recount capacity before the next new admission.
        if(transactions==null){mapper.acceptedAfterClose(task,external,now,next);return;}
        transactions.executeWithoutResult(tx->{
            resetMusicPermits.run();
            if (mapper.acceptedAfterClose(task,external,now,next) == 1) events.schedule(Stage.QUERY, task, "accepted", next);
        });
    }
    public void unknown(String task,String token,String code,Instant now) { if(mapper.unknown(task,token,code,now)==1)mapper.interrupted(task,now); }
    public void running(String task,String token,int failures,String code,Instant now,Instant next) {
        transition(Stage.QUERY, task, token, next, () -> mapper.running(task,token,failures,code,now,next));
    }
    public void review(String task,String token,String code,Instant now,Instant next){
        transition(Stage.QUERY, task, token, next, () -> mapper.review(task,token,code,now,next));
    }
    public void saving(String task,String token,String url,Instant now) {
        transition(Stage.ARCHIVE, task, token, now, () -> mapper.saving(task,token,url,now));
    }
    public void refreshAudioUrl(String task,String token,String url){mapper.refreshUrl(task,token,url);}
    public void archiveFailed(String task,String token,int attempts,boolean terminal,Instant now,Instant next) {
        if (transactions==null) { mapper.archiveFailed(task,token,attempts,terminal?"FAILED":"SAVING",now,next); return; }
        transactions.executeWithoutResult(tx -> {
            if (mapper.archiveFailed(task,token,attempts,terminal?"FAILED":"SAVING",now,next)==1) {
                mapper.finishArchiveAttempt(task,token,terminal?"FAILED":"RETRY","AUDIO_ARCHIVE_FAILED",now);
                if (!terminal) events.schedule(Stage.ARCHIVE, task, token, next);
            }
        });
    }
    public void succeeded(String task,String token,String asset,Instant now) {
        if (transactions==null) { mapper.succeeded(task,token,asset,now); return; }
        transactions.executeWithoutResult(tx->{
            if (lyricFreeAllowance==null) {
                if (mapper.succeeded(task,token,asset,now)==1) {
                    mapper.finishArchiveAttempt(task,token,"COMPLETED",null,now);
                    completedMusic.accept(task);
                }
                return;
            }
            var owners=jdbc.query("SELECT w.owner_id,t.work_id FROM generation_task t JOIN music_work w ON w.id=t.work_id WHERE t.id=?",
                (rs,n)->new String[]{rs.getString(1),rs.getString(2)},task);
            if(owners.size()!=1)throw new IllegalStateException("Music task owner missing");
            var row=owners.get(0);
            lockCreator(row[0]);
            jdbc.queryForObject("SELECT kind FROM model_usage_lock WHERE kind='LYRICS' FOR UPDATE",String.class);
            if(mapper.finishRepair(task,token,asset,now)==1){
                mapper.finishArchiveAttempt(task,token,"COMPLETED",null,now);
                enqueueLyricsAfterCommit(task);
                return;
            }
            if(mapper.succeeded(task,token,asset,now)==1){
                completedMusic.accept(task);
                lyricFreeAllowance.grantMusic(row[0],row[1],task);
                automaticCover.accept(task);
                mapper.finishArchiveAttempt(task,token,"COMPLETED",null,now);
                enqueueLyricsAfterCommit(task);
            }
        });
    }
    private void enqueueLyricsAfterCommit(String task) {
        var callback=archivedLyrics;
        if(callback==null)return;
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
            @Override public void afterCommit(){
                try{callback.accept(task);}
                catch(RuntimeException error){org.slf4j.LoggerFactory.getLogger(MyBatisExecutionRepository.class).warn("Lyrics enqueue deferred to recovery scan: {}",error.getClass().getSimpleName());}
            }
        });
    }
    public void failed(String task,String token,String code,Instant now) {
        if(transactions==null){mapper.failed(task,token,code,now);return;}
        transactions.executeWithoutResult(tx->{
            // 非锁定读出任务归属（owner/work/request_key），在更新 generation_task 之前先取 creator 行锁，
            // 统一锁序为 creator → generation_task → credit_lock，消除与 cancelMusic 的 creator↔task 反转。
            var owners=jdbc.query("SELECT r.owner_id,r.work_id,r.request_key FROM generation_task t JOIN model_usage_reservation r ON r.kind='MUSIC' AND r.work_id=t.work_id AND r.request_key=t.request_key WHERE t.id=?",(rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},task);
            if(!owners.isEmpty()) lockCreator(owners.get(0)[0]);
            if(mapper.failed(task,token,code,now)!=1)return;
            for(var row:owners) credits.refund(row[0],"music:"+row[1]+":"+row[2]);
            // 只对确定未受理的请求释放每日占额；结果未知和已完成音乐的归档失败不能释放。
            if(code.equals("LOCAL_PREPARATION_FAILED")||code.equals("PROVIDER_REJECTED")||code.equals("PROVIDER_INPUT_REJECTED")||code.equals("PROVIDER_AUTH_FAILED")||code.equals("PROVIDER_BALANCE_LOW")||code.equals("PROVIDER_RATE_LIMITED")||code.equals("PROVIDER_ENDPOINT_UNAVAILABLE")||code.equals("PROVIDER_CONNECT_FAILED")||code.equals("PROVIDER_COOLDOWN")||code.equals("PROVIDER_DISPATCH_UNAVAILABLE"))
                jdbc.update("DELETE FROM model_usage_reservation WHERE kind='MUSIC' AND work_id=(SELECT work_id FROM generation_task WHERE id=?) AND request_key=(SELECT request_key FROM generation_task WHERE id=?)",task,task);
        });
    }
    /** 以 creator 行的排他锁作为任务失败事务的第一把锁，与 cancelMusic / 账本保持一致。 */
    private void lockCreator(String owner){ if(owner!=null && !owner.isBlank()) jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner); }
    public boolean repairArchive(String work,String task,Instant now) {
        return transition(Stage.ARCHIVE, task, "repair-" + now, now, () -> mapper.repair(work,task,now));
    }
    public boolean retryArchive(String work,String task,Instant now) {
        return transition(Stage.ARCHIVE, task, "retry-" + now, now, () -> mapper.retry(work,task,now));
    }
    public boolean closeChecking(String work,String task,Instant now){return mapper.closeChecking(work,task,now,now.minusSeconds(CHECKING_GRACE_SECONDS))==1;}
    public String attempt(String task,String phase,Instant now) { String id=UUID.randomUUID().toString();mapper.attempt(id,task,phase,now);return id; }
    public void finishAttempt(String id,String outcome,String code,Instant now) { mapper.finish(id,outcome,code,now); }
}
