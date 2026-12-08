package com.qingfeng.music.server.ai;

import com.qingfeng.music.common.concurrent.AgentRequestScope;
import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.Job;
import com.qingfeng.music.infrastructure.provider.AiModelUsage;
import com.qingfeng.music.infrastructure.provider.LyricsWireJournal;
import com.qingfeng.music.lyrics.application.LyricsCompositionService;
import com.qingfeng.music.lyrics.application.LyricsDispatchSignal;
import com.qingfeng.music.lyrics.application.LyricsDispatchSignal.Reason;
import com.qingfeng.music.lyrics.application.FallbackLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The queue lease fences each send and credit mutation. The network runs outside every SQL transaction. */
public final class SummitLyrics {
    public record Route(String name,String model,URI endpoint,LyricsWriter writer,long songTokens,long reviewTokens) {
        public Route {
            if (songTokens<=reviewTokens || reviewTokens<1 || model.isBlank() || model.length()>100)
                throw new IllegalArgumentException("Invalid staged lyric budget or model");
        }
    }
    private record Hold(String provider,String model,String scope,Timestamp day,long tokens,int requests) {}
    private record Attempt(String state,String hash,String body,String receipt) {}
    record Dispatch(String key,ReplyCache cache,Timestamp day,Timestamp minute,Timestamp second,long estimate,String scope,
                    long rateEstimate,boolean draft,boolean openAiRate) {
        Dispatch(String key,ReplyCache cache,Timestamp day,Timestamp minute,Timestamp second,long estimate,String scope) {
            this(key,cache,day,minute,second,estimate,scope,estimate,false,false);
        }
    }
    record ReplyCache(String body,String receipt) {}
    private record Budget(long requestDeadline, long providerDeadline) {
        Duration remainingRequest() { return remaining(requestDeadline); }
        Duration remainingProvider() { return remaining(providerDeadline); }
        private static Duration remaining(long deadline) {
            return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
        }
    }
    private static final System.Logger LOG = System.getLogger(SummitLyrics.class.getName());
    private static final String PRIMARY_BUDGET_EXPIRED = "LYRICS_PRIMARY_BUDGET_EXPIRED";
    private static final String BYTEPLUS = "byteplus";
    private static final ObjectMapper JSON=new ObjectMapper();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AiTextQuota quota;
    private final Route primary,backup;
    private final int backupShare, maxAttempts;
    private final boolean acceptNew;
    private final Duration primaryTimeout;
    private final List<Route> drainingRoutes;

    public SummitLyrics(JdbcTemplate db,PlatformTransactionManager manager,AiTextQuota quota,Route primary,Route backup,
                        int backupShare,int maxAttempts,boolean acceptNew) {
        this(db,manager,quota,primary,backup,backupShare,maxAttempts,acceptNew,null,List.of());
    }

    public SummitLyrics(JdbcTemplate db,PlatformTransactionManager manager,AiTextQuota quota,Route primary,Route backup,
                        int backupShare,int maxAttempts,boolean acceptNew,Duration primaryTimeout,List<Route> drainingRoutes) {
        if (backupShare<0 || backupShare>100 || (backupShare>0 && backup==null) || maxAttempts<1 || maxAttempts>8)
            throw new IllegalArgumentException("Invalid staged lyric routing configuration");
        if (primaryTimeout!=null && (backupShare!=0 || backup==null || !BYTEPLUS.equals(backup.name())
                || primaryTimeout.isZero() || primaryTimeout.isNegative()
                || primaryTimeout.compareTo(FallbackLyricsWriter.TOTAL_TIME.minus(FallbackLyricsWriter.MINIMUM_BACKUP_TIME))>0))
            throw new IllegalArgumentException("Invalid staged lyric fallback budget");
        this.db=db;
        tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.quota=quota;
        this.primary=primary;
        this.backup=backup;
        this.backupShare=backupShare;
        this.maxAttempts=maxAttempts;
        this.acceptNew=acceptNew;
        this.primaryTimeout=primaryTimeout;
        this.drainingRoutes=List.copyOf(drainingRoutes);
        if (primaryTimeout!=null) quota.limits(backup.name(),backup.endpoint());
        db.queryForList("SELECT held_tokens,held_requests,outcome,finished_at FROM summit_lyric_run WHERE 1=0");
        db.queryForList("SELECT attempt_key,input_hash,response_body FROM summit_lyric_call WHERE 1=0");
        db.queryForList("SELECT next_send_at FROM summit_text_gate WHERE 1=0");
    }

    AiModelUsage.Gate variantQuota() {
        var reviewScopes=new java.util.HashSet<String>();
        reviewScopes.add(quota.limits(primary.name(),primary.endpoint()).scope());
        if(backup!=null)reviewScopes.add(quota.limits(backup.name(),backup.endpoint()).scope());
        return (provider,endpoint,estimate) -> {
            var limits=quota.limits(provider,endpoint);
            return quota.reserve(limits,estimate,reviewScopes.contains(limits.scope()));
        };
    }

    static boolean usesVariantWriter(LyricsCompositionService.Command command) {
        return command.mode()==LyricsCompositionService.Mode.PHOTO || command.baseRevisionId()!=null || command.rewriteSource()!=null;
    }

    public boolean handles(Job job,LyricsCompositionService.Command cmd) {
        return cmd.mode()!=LyricsCompositionService.Mode.PHOTO
            && (exists(job) || acceptNew && (primaryTimeout!=null || !usesVariantWriter(cmd)));
    }
    public boolean exists(Job job) {
        return db.queryForObject("SELECT COUNT(*) FROM summit_lyric_run WHERE job_id=?",Integer.class,job.id())>0;
    }
    private Hold hold(Job job) {
        return db.query("SELECT provider,model_name,account_scope,day_start,held_tokens,held_requests FROM summit_lyric_run WHERE job_id=?",
            (row,index)->new Hold(row.getString(1),row.getString(2),row.getString(3),row.getTimestamp(4),row.getLong(5),row.getInt(6)),
            job.id()).stream().findFirst().orElse(null);
    }
    private void fence(Job job) {
        if (db.queryForList("""
            SELECT id FROM ai_capacity_job WHERE id=? AND lease_token=? AND state='RUNNING'
              AND lease_until>CURRENT_TIMESTAMP(6) FOR UPDATE
            """,String.class,job.id(),job.token()).isEmpty()) throw signal(Reason.STALE,0);
    }
    public void guarded(Job job,Runnable mutation) {
        guardedResult(job,()->{
            mutation.run();
            return null;
        });
    }
    private <T> T guardedResult(Job job,Supplier<T> mutation) {
        return tx.execute(status->{
            db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,job.owner());
            fence(job);
            return mutation.get();
        });
    }
    private static LyricsDispatchSignal signal(Reason reason,long seconds) {
        return new LyricsDispatchSignal(reason,Duration.ofSeconds(seconds));
    }
    private List<Route> candidates(Job job,Hold current) {
        if (current!=null && (BYTEPLUS.equals(current.provider()) || pinned(job,current))) {
            return java.util.stream.Stream.concat(java.util.stream.Stream.of(primary,backup).filter(java.util.Objects::nonNull),
                drainingRoutes.stream()).filter(route->matches(current,route)).findFirst().map(List::of).orElseGet(List::of);
        }
        if (backup==null) return List.of(primary);
        return Math.floorMod(job.id().hashCode(),100)<backupShare ? List.of(backup,primary) : List.of(primary,backup);
    }
    private boolean matches(Hold hold,Route route) {
        return hold.provider().equals(route.name()) && hold.model().equals(route.model())
            && hold.scope().equals(quota.limits(route.name(),route.endpoint()).scope());
    }
    private boolean pinned(Job job,Hold current) {
        return db.queryForObject("""
            SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND provider=? AND model_name=? AND state<>'REJECTED'
            """,Integer.class,job.id(),current.provider(),current.model())>0;
    }
    public Session open(Job job) {
        for (Route route : candidates(job,hold(job))) {
            try {
                boolean selected=Boolean.TRUE.equals(tx.execute(status->select(job,route)));
                if (selected) return new Session(job,route,budget(job,route));
            } catch (DomainException limited) {
                if (!"AI_PROVIDER_RATE_LIMITED".equals(limited.code())) throw limited;
            }
        }
        throw signal(Reason.RETRY,3+Math.floorMod(job.id().hashCode(),5));
    }
    private boolean select(Job job,Route route) {
        fence(job);
        Hold old=hold(job);
        var limit=quota.limits(route.name(),route.endpoint());
        boolean same=old!=null && old.provider().equals(route.name()) && old.model().equals(route.model()) && old.scope().equals(limit.scope());
        boolean pinned=old!=null && pinned(job,old);
        if (old!=null && !same && (pinned || BYTEPLUS.equals(old.provider()))) return false;
        Instant now=quota.databaseTime();
        Timestamp day=limit.day(now);
        if (!same || !pinned) {
            if (cooling(limit.scope())) return false;
            Timestamp minute=Timestamp.from(now.truncatedTo(ChronoUnit.MINUTES));
            if (!quota.draftAvailable(limit,minute,route.songTokens()-route.reviewTokens())) return false;
            if (db.queryForObject("""
                SELECT COUNT(*) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='MINUTE'
                AND period_start=? AND (requests>=? OR tokens>?)
                """,Integer.class,limit.scope(),minute,limit.rpm(),limit.tpm()-(route.songTokens()-route.reviewTokens()))>0) return false;
        }
        boolean reserved=same && (pinned || old.requests()>0 || old.tokens()>0);
        if (reserved && (old.day().equals(day) || pinned)) return true;
        long target=reserved ? old.tokens() : route.songTokens();
        int count=reserved ? old.requests() : 2;
        if (old!=null) quota.releaseHold(old.scope(),old.day(),old.tokens(),old.requests());
        quota.holdDay(limit,day,target,count);
        db.update("""
            INSERT INTO summit_lyric_run(job_id,provider,model_name,account_scope,day_start,held_tokens,held_requests,updated_at)
            VALUES(?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE provider=?,model_name=?,account_scope=?,
              day_start=?,held_tokens=?,held_requests=?,updated_at=CURRENT_TIMESTAMP(6)
            """,job.id(),route.name(),route.model(),limit.scope(),day,target,count,route.name(),route.model(),limit.scope(),day,target,count);
        return true;
    }
    private Budget budget(Job job,Route route) {
        // Existing pinned models retain their original per-claim replay and review budget.
        if (!BYTEPLUS.equals(route.name()) && (primaryTimeout==null || route!=primary)) return null;
        Timestamp first=db.queryForObject("SELECT MIN(sent_at) FROM summit_lyric_call WHERE job_id=?",Timestamp.class,job.id());
        Instant now=quota.databaseTime();
        Instant started=first==null ? now : first.toInstant();
        Instant total=started.plus(FallbackLyricsWriter.TOTAL_TIME);
        if (total.isAfter(job.queueUntil())) total=job.queueUntil();
        long nanos=System.nanoTime();
        long requestEnd=nanos+Duration.between(now,total).toNanos();
        long providerEnd=requestEnd;
        if (primaryTimeout!=null && route==primary)
            providerEnd=Math.min(requestEnd,nanos+Duration.between(now,started.plus(primaryTimeout)).toNanos());
        return new Budget(requestEnd,providerEnd);
    }
    private boolean cooling(String scope) {
        return db.queryForObject("SELECT COUNT(*) FROM summit_text_gate WHERE account_scope=? AND next_send_at>CURRENT_TIMESTAMP(6)",
            Integer.class,scope)>0;
    }
    public boolean unresolved(Job job) {
        return db.queryForObject("""
            SELECT COUNT(*) FROM summit_lyric_call c JOIN summit_lyric_run r
              ON r.job_id=c.job_id AND r.provider=c.provider AND r.model_name=c.model_name
            WHERE c.job_id=? AND c.state IN ('SENDING','UNKNOWN')
            """,Integer.class,job.id())>0;
    }
    public boolean drafted(Job job) {
        return db.queryForObject("""
            SELECT COUNT(*) FROM summit_lyric_call c JOIN summit_lyric_run r
              ON r.job_id=c.job_id AND r.provider=c.provider AND r.model_name=c.model_name
            WHERE c.job_id=? AND c.step_no=0 AND c.state='SAVED'
            """,Integer.class,job.id())>0;
    }
    /** Called while holding the queue row, including from expired-lease recovery. */
    public void restoreQueued(Job job) {
        db.update("""
            UPDATE lyrics_composition_request SET status='QUEUED' WHERE work_id=? AND request_key=? AND status='PENDING'
            """,job.scope(),job.requestKey());
    }
    public void closeHold(Job job) {
        Hold old=hold(job);
        if (old==null) return;
        quota.releaseHold(old.scope(),old.day(),old.tokens(),old.requests());
        db.update("""
            UPDATE summit_lyric_run SET held_tokens=0,held_requests=0,outcome=(
              SELECT status FROM lyrics_composition_request WHERE work_id=? AND request_key=?),
              finished_at=COALESCE(finished_at,CURRENT_TIMESTAMP(6)),updated_at=CURRENT_TIMESTAMP(6) WHERE job_id=?
            """,job.scope(),job.requestKey(),job.id());
        db.update("UPDATE summit_lyric_call SET state='UNKNOWN',resolved_at=CURRENT_TIMESTAMP(6) WHERE job_id=? AND state='SENDING'",job.id());
        db.update("""
            UPDATE summit_lyric_call SET response_body=NULL WHERE job_id=? AND response_body IS NOT NULL
            AND EXISTS (SELECT 1 FROM lyrics_composition_request WHERE work_id=? AND request_key=? AND status IN ('SUCCEEDED','FAILED'))
            """,job.id(),job.scope(),job.requestKey());
    }

    public final class Session implements LyricsWireJournal,LyricsCompositionService.QueuedExecution {
        private final Job job;
        private final Route route;
        private final Budget budget;
        private int step;
        Session(Job job,Route route,Budget budget) { this.job=job; this.route=route; this.budget=budget; }
        @Override public LyricsWriter writer() { return route.writer(); }
        @Override public void guarded(Runnable change) { SummitLyrics.this.guarded(job,change); }
        @Override public void beforeDelivery() { requireRequestTime(); }
        LyricsRequestBudget enterRequestBudget() {
            if (budget==null) return null;
            requireRequestTime();
            Duration remaining=budget.remainingRequest();
            if (remaining.isZero()) throw requestExpired();
            return LyricsRequestBudget.enter(remaining,true);
        }
        @Override public LongConsumer reserve(String provider,URI endpoint,long estimatedTokens) {
            throw new IllegalStateException("A staged lyric call must pass its transport journal");
        }
        @Override public Reply exchange(URI endpoint,String request,Transmission network) throws IOException,InterruptedException {
            int phase=step++;
            JsonNode json=JSON.readTree(request);
            if (phase>2 || !route.endpoint().equals(endpoint) || !route.model().equals(json.path("model").asText()))
                throw signal(Reason.UNKNOWN,0);
            Dispatch dispatch;
            try {
                String hash=hashRequest(json);
                long estimate=AiModelUsage.estimate(request);
                long rateEstimate="openai".equals(route.name()) ? AiModelUsage.rateEstimate(request) : estimate;
                if (quota.providerEnforcedTpm(route.name(),endpoint)) {
                    long outputCap=json.path("max_output_tokens").asLong(-1);
                    if (outputCap<1) throw new DomainException("LYRICS_PROVIDER_REJECTED","歌词服务暂不可用，请稍后重试。");
                    // The official provider enforces unknown input TPM. Its confirmed 429 moves
                    // overflow to the backup; successful input receipts can only increase debt.
                    rateEstimate=outputCap;
                }
                dispatch=reserveCall(phase,hash,estimate,rateEstimate);
            } catch (DomainException limited) {
                boolean clockExpired=PRIMARY_BUDGET_EXPIRED.equals(limited.code());
                if (clockExpired || "AI_PROVIDER_RATE_LIMITED".equals(limited.code())) {
                    if (recordProviderOutcome(this::switchToSeed)) throw signal(Reason.RETRY,0);
                    requireRequestTime();
                    if (clockExpired) throw requestExpired();
                    throw signal(Reason.RETRY,5);
                }
                throw limited;
            }
            if (dispatch.cache()!=null) return new Reply(200,dispatch.cache().body(),dispatch.cache().receipt(),null);
            Reply reply;
            long sentAt = System.nanoTime();
            try {
                if (budget==null) reply=network.send();
                else {
                    Duration remaining=budget.remainingProvider();
                    if (remaining.isZero()) {
                        if (rejected(dispatch,"",0,null,true)) throw signal(Reason.RETRY,0);
                        throw requestExpired();
                    }
                    try(var ignored=LyricsRequestBudget.enter(remaining,true)) {
                        reply=network.send();
                    }
                }
            } catch (DomainException e) {
                if ("AI_QUEUE_EXPIRED".equals(e.code())) throw e;
                if (com.qingfeng.music.infrastructure.provider.LimitedSupplierSpend.LIMIT.equals(e.code())
                        || com.qingfeng.music.infrastructure.provider.LimitedSupplierSpend.CLOSED.equals(e.code())
                        || com.qingfeng.music.infrastructure.provider.LimitedSupplierSpend.UNAVAILABLE.equals(e.code())) {
                    rejected(dispatch,"",0,null);
                    throw e;
                }
                if ("LYRICS_PROVIDER_CONNECT_TIMEOUT".equals(e.code())) {
                    if (rejected(dispatch,"",0,null,true)) throw signal(Reason.RETRY,0);
                    requireRequestTime();
                    throw e;
                }
                if (!"LYRICS_PROVIDER_CONNECT_FAILED".equals(e.code()))
                    throw uncertain(phase,dispatch,sentAt,e,"LYRICS_PROVIDER_EXECUTION_UNKNOWN");
                if (seedPrimary()) {
                    rejected(dispatch,"",0,null);
                    throw e;
                }
                rejected(dispatch,"",0,Duration.ofSeconds(3));
                throw signal(Reason.RETRY,3);
            } catch (HttpTimeoutException timeout) {
                if (seedPrimary() && unknown(dispatch,null,null)) throw signal(Reason.RETRY,0);
                throw uncertain(phase,dispatch,sentAt,timeout,"LYRICS_PROVIDER_TIMEOUT");
            } catch (IOException e) {
                throw uncertain(phase,dispatch,sentAt,e,"LYRICS_PROVIDER_NETWORK_ERROR");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw uncertain(phase,dispatch,sentAt,e,"LYRICS_REQUEST_INTERRUPTED");
            }
            if (reply.statusCode()==200) {
                saveReceipt(phase,dispatch,reply.body(),reply.receipt());
                if (phase==0) throw signal(Reason.REVIEW,0);
                return reply;
            }
            return handleRejection(phase,dispatch,reply);
        }

        private LyricsDispatchSignal uncertain(int phase,Dispatch dispatch,long sentAt,Exception error,String code) {
            // Never include exception messages, response bodies, credentials, or user material.
            Throwable cause=error;
            for (int depth=0; depth<8 && cause.getCause()!=null && cause.getCause()!=cause; depth++) cause=cause.getCause();
            LOG.log(System.Logger.Level.WARNING,
                "Lyrics call outcome unknown: job={0}, phase={1}, provider={2}, model={3}, attempt={4}, elapsedMs={5}, code={6}, type={7}, causeType={8}",
                job.id(),phase,route.name(),route.model(),dispatch.key(),
                Duration.ofNanos(System.nanoTime()-sentAt).toMillis(),code,
                error.getClass().getSimpleName(),cause.getClass().getSimpleName());
            return new LyricsDispatchSignal(Reason.UNKNOWN,Duration.ZERO,code);
        }

        Dispatch reserveCall(int phase,String hash,long estimate) {
            return tx.execute(status->begin(phase,hash,estimate));
        }
        Dispatch reserveCall(int phase,String hash,long estimate,long rateEstimate) {
            return tx.execute(status->begin(phase,hash,estimate,rateEstimate,"openai".equals(route.name())));
        }
        void saveReceipt(int phase,Dispatch dispatch,String body,String receiptId) {
            long actual=reported(body);
            recordProviderOutcome(()->{
                    activeHold();
                    if(db.update("""
                        UPDATE summit_lyric_call SET state='SAVED',response_body=?,actual_tokens=?,receipt_id=?,
                        http_status=200,resolved_at=CURRENT_TIMESTAMP(6) WHERE job_id=? AND step_no=? AND attempt_key=? AND state='SENDING'
                        """,body,actual<0?null:actual,receipt(receiptId),job.id(),phase,dispatch.key())!=1) throw signal(Reason.STALE,0);
                    if (actual>=0) {
                        long delta=actual-dispatch.estimate();
                        quota.adjust(dispatch.scope(),"DAY",dispatch.day(),delta);
                        // OpenAI bills total tokens but rate-limits the input/output-cap estimate.
                        // Never refund that rolling estimate from a shorter billed completion.
                        long rateDelta=dispatch.openAiRate()
                            ? Math.max(0,JSON.readTree(body).path("usage").path("input_tokens").asLong(-1)-dispatch.rateEstimate())
                            : Math.max(0,delta);
                        if (rateDelta>0) {
                            quota.adjustMinute(dispatch.scope(),dispatch.minute(),dispatch.second(),rateDelta,phase==0,true);
                        }
                    }
                    return null;
            });
        }
        // The transport has finished. Retry only the transaction recording its known outcome.
        private <T> T recordProviderOutcome(Supplier<T> write) {
            for (int attempt=1;;attempt++) {
                try {
                    return guardedResult(job,write);
                } catch (PessimisticLockingFailureException contention) {
                    if (attempt>=3 || Thread.currentThread().isInterrupted()) throw contention;
                    try {
                        Thread.sleep(ThreadLocalRandom.current().nextLong(10,35)*attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw contention;
                    }
                }
            }
        }
        private Reply handleRejection(int phase,Dispatch dispatch,Reply reply) {
            int code=reply.statusCode();
            if (seedPrimary() && (code==408 || code==504)) {
                if (unknown(dispatch,reply.receipt(),code)) throw signal(Reason.RETRY,0);
                throw signal(Reason.UNKNOWN,0);
            }
            if (code>=400 && code<500 && code!=408 && code!=409) {
                Duration wait=reply.retryAfter();
                if (code==429 && wait==null) wait=Duration.ofSeconds(20);
                boolean unavailable=code==401 || code==403 || code==404;
                if (unavailable) wait=seedPrimary() ? null : Duration.ofMinutes(5);
                if (rejected(dispatch,reply.receipt(),code,wait,code==429)) throw signal(Reason.RETRY,0);
                if (code==429) requireRequestTime();
                if (code==429 || (phase==0 && backup!=null && primaryTimeout==null && unavailable))
                    throw signal(Reason.RETRY,3);
                return reply;
            }
            throw signal(Reason.UNKNOWN,0);
        }
        private Dispatch begin(int phase,String hash,long estimate) {
            return begin(phase,hash,estimate,estimate,false);
        }
        private Dispatch begin(int phase,String hash,long estimate,long rateEstimate,boolean openAiRate) {
            fence(job);
            Hold plan=activeHold();
            Attempt last=db.query("""
                SELECT state,input_hash,response_body,receipt_id FROM summit_lyric_call
                WHERE job_id=? AND step_no=? AND provider=? AND model_name=? ORDER BY attempt DESC LIMIT 1
                """,(row,i)->new Attempt(row.getString(1),row.getString(2),row.getString(3),row.getString(4)),
                job.id(),phase,route.name(),route.model()).stream().findFirst().orElse(null);
            if (last!=null && !"REJECTED".equals(last.state())) {
                if ("SAVED".equals(last.state()) && hash.equals(last.hash()) && last.body()!=null)
                    return new Dispatch(null,new ReplyCache(last.body(),last.receipt()),null,null,null,0,null);
                throw signal(Reason.UNKNOWN,0);
            }
            requireRequestTime();
            if (budget!=null && budget.remainingProvider().isZero())
                throw new DomainException(PRIMARY_BUDGET_EXPIRED,"歌词服务未在可用时间内完成。");
            int count=db.queryForObject("""
                SELECT COUNT(*) FROM summit_lyric_call WHERE job_id=? AND step_no=? AND provider=? AND model_name=?
                """,Integer.class,job.id(),phase,route.name(),route.model());
            if (count>=maxAttempts) throw new DomainException("LYRICS_RETRIES_EXHAUSTED","写词服务多次明确拒绝了请求。");
            if (cooling(plan.scope())) {
                if (seedPrimary()) throw new DomainException("AI_PROVIDER_RATE_LIMITED","模型服务当前额度已满，请稍后重试。");
                throw signal(Reason.RETRY,5);
            }
            int attempt=db.queryForObject("SELECT COALESCE(MAX(attempt),0)+1 FROM summit_lyric_call WHERE job_id=? AND step_no=?",
                Integer.class,job.id(),phase);
            Instant now=quota.databaseTime();
            var limits=quota.limits(route.name(),route.endpoint());
            Timestamp day=limits.day(now),minute=Timestamp.from(now.truncatedTo(ChronoUnit.MINUTES));
            if (!day.equals(plan.day())) {
                quota.releaseHold(plan.scope(),plan.day(),plan.tokens(),plan.requests());
                quota.holdDay(limits,day,plan.tokens(),plan.requests());
                db.update("UPDATE summit_lyric_run SET day_start=? WHERE job_id=?",day,job.id());
            }
            long held=Math.min(estimate,Math.max(0,plan.tokens()-(phase==0?route.reviewTokens():0)));
            int reserved=plan.requests()>(phase==0?1:0)?1:0;
            if (held<estimate || reserved==0) quota.holdDay(limits,day,estimate-held,1-reserved);
            Timestamp second=quota.takeLyricMinute(limits,minute,rateEstimate,phase);
            db.update("UPDATE summit_lyric_run SET held_tokens=held_tokens-?,held_requests=held_requests-?,updated_at=CURRENT_TIMESTAMP(6) WHERE job_id=?",
                held,reserved,job.id());
            String key=UUID.randomUUID().toString();
            db.update("""
                INSERT INTO summit_lyric_call(job_id,step_no,attempt,provider,model_name,attempt_key,state,input_hash,reserved_tokens,sent_at)
                VALUES(?,?,?,?,?,?,'SENDING',?,?,CURRENT_TIMESTAMP(6))
                """,job.id(),phase,attempt,route.name(),route.model(),key,hash,estimate);
            return new Dispatch(key,null,day,minute,second,estimate,plan.scope(),rateEstimate,phase==0,openAiRate);
        }
        void rejected(Dispatch dispatch,String id,int code,Duration cooldown) {
            rejected(dispatch,id,code,cooldown,false);
        }
        private boolean rejected(Dispatch dispatch,String id,int code,Duration cooldown,boolean switchAllowed) {
            return recordProviderOutcome(()->{
                activeHold();
                int changed=db.update("""
                    UPDATE summit_lyric_call SET state='REJECTED',http_status=?,receipt_id=?,resolved_at=CURRENT_TIMESTAMP(6)
                    WHERE job_id=? AND attempt_key=? AND state='SENDING'
                    """,code,receipt(id),job.id(),dispatch.key());
                if (changed!=1) throw signal(Reason.STALE,0);
                if (code==0) {
                    quota.releaseHold(dispatch.scope(),dispatch.day(),dispatch.estimate(),1);
                    quota.adjustMinute(dispatch.scope(),dispatch.minute(),dispatch.second(),-dispatch.rateEstimate(),dispatch.draft(),false);
                }
                if (cooldown!=null) {
                    long seconds=Math.min(30L*86400,Math.max(1,cooldown.toSeconds()+ (cooldown.getNano()==0?0:1)));
                    Timestamp until=Timestamp.from(quota.databaseTime().plusSeconds(seconds));
                    db.update("""
                        INSERT INTO summit_text_gate(account_scope,next_send_at) VALUES(?,?) ON DUPLICATE KEY UPDATE
                        next_send_at=GREATEST(next_send_at,?)
                        """,dispatch.scope(),until,until);
                }
                return switchAllowed && switchToSeed();
            });
        }
        private boolean unknown(Dispatch dispatch,String id,Integer code) {
            return recordProviderOutcome(()->{
                activeHold();
                if(db.update("""
                    UPDATE summit_lyric_call SET state='UNKNOWN',http_status=?,receipt_id=?,resolved_at=CURRENT_TIMESTAMP(6)
                    WHERE job_id=? AND attempt_key=? AND state='SENDING'
                    """,code,receipt(id),job.id(),dispatch.key())!=1) throw signal(Reason.STALE,0);
                return switchToSeed();
            });
        }
        private Hold activeHold() {
            Hold active=hold(job);
            if (active==null || !matches(active,route)) throw signal(Reason.STALE,0);
            return active;
        }
        private boolean seedPrimary() { return primaryTimeout!=null && route==primary; }
        /** Called under the lease lock. The marker is durable even if Seed has to wait for capacity. */
        private boolean switchToSeed() {
            if (!seedPrimary() || !FallbackLyricsWriter.hasTimeForBackup()
                    || budget.remainingRequest().compareTo(FallbackLyricsWriter.MINIMUM_BACKUP_TIME)<0) return false;
            Hold old=activeHold();
            var limit=quota.limits(backup.name(),backup.endpoint());
            quota.releaseHold(old.scope(),old.day(),old.tokens(),old.requests());
            db.update("""
                UPDATE summit_lyric_run SET provider=?,model_name=?,account_scope=?,day_start=?,
                  held_tokens=0,held_requests=0,updated_at=CURRENT_TIMESTAMP(6) WHERE job_id=?
                """,backup.name(),backup.model(),limit.scope(),limit.day(quota.databaseTime()),job.id());
            return true;
        }
        private void requireRequestTime() {
            if (budget==null) return;
            AgentRequestScope.check();
            if (Thread.currentThread().isInterrupted())
                throw new DomainException("LYRICS_REQUEST_INTERRUPTED","歌词请求已中断，结果尚未确认。");
            if (budget.remainingRequest().isZero()) throw requestExpired();
        }
        private DomainException requestExpired() {
            return new DomainException("AI_QUEUE_EXPIRED","本次歌词请求已超过可用时间。");
        }
    }
    private static String receipt(String s) { return s!=null && s.matches("[a-zA-Z0-9._:/-]{1,160}") ? s : null; }
    private static long reported(String body) {
        try { return JSON.readTree(body).path("usage").path("total_tokens").asLong(-1); }
        catch (RuntimeException invalid) { return -1; }
    }
    static String hashRequest(JsonNode input) {
        try {
            byte[] data=JSON.writeValueAsString(canonical(input,true)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    // JSON encoded inside a chat message is generated from maps whose iteration order may differ across JVMs.
    private static Object canonical(JsonNode value,boolean embedded) {
        if (value.isObject()) {
            var map=new TreeMap<String,Object>();
            for(var entry:value.properties())
                map.put(entry.getKey(),canonical(entry.getValue(),embedded && !"properties".equals(entry.getKey())));
            return map;
        }
        if (value.isArray()) {
            var result=new java.util.ArrayList<>();
            for(var item:value) result.add(canonical(item,embedded));
            return result;
        }
        if (embedded && value.isString() && value.asText().startsWith("{")) {
            try {return JSON.writeValueAsString(canonical(JSON.readTree(value.asText()),false));}
            catch (tools.jackson.core.JacksonException ignored) { return value; }
        }
        return value;
    }
}
