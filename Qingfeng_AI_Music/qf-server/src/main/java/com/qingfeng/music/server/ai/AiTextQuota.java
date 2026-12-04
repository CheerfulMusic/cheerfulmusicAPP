package com.qingfeng.music.server.ai;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.provider.AiModelUsage;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.function.LongConsumer;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class AiTextQuota implements AiModelUsage.Gate {
    private static final System.Logger LOG = System.getLogger(AiTextQuota.class.getName());
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Environment environment;

    public AiTextQuota(JdbcTemplate db, TransactionTemplate transactions, Environment environment) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setTimeout(4);
        this.environment = environment;
    }

    @Override public LongConsumer reserve(String provider, URI endpoint, long estimatedTokens) {
        return reserve(limits(provider,endpoint), estimatedTokens, false);
    }

    LongConsumer reserve(Limits limits, long estimatedTokens, boolean sharesDraftBudget) {
        Instant now = databaseTime();
        Timestamp day = limits.day(now);
        Timestamp minute = Timestamp.from(now.truncatedTo(ChronoUnit.MINUTES));
        tx.executeWithoutResult(status -> {
            holdDay(limits,day,estimatedTokens,1);
            if(sharesDraftBudget) takeLyricMinute(limits,minute,estimatedTokens,0);
            else takeMinute(limits,minute,estimatedTokens);
        });
        return actual -> {
            try {
                long delta = Math.subtractExact(actual, estimatedTokens);
                tx.executeWithoutResult(status -> {
                    adjust(limits.scope(), "DAY", day, delta);
                    adjust(limits.scope(), "MINUTE", minute, delta);
                    if(sharesDraftBudget) adjust(limits.scope(), "DRAFT", minute, delta);
                });
            } catch (RuntimeException error) {
                LOG.log(System.Logger.Level.WARNING, "AI quota settlement unavailable: {0}", error.getClass().getSimpleName());
            }
        };
    }

    record Limits(String scope,long rpm,long tpm,long dailyTokens,long rpd,java.time.ZoneId zone,int reviewPercent) {
        Timestamp day(Instant now) { return Timestamp.from(now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()); }
    }

    Instant databaseTime() {
        return Objects.requireNonNull(db.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
    }

    Limits limits(String provider, URI endpoint) {
        String host = Objects.requireNonNull(endpoint.getHost()).toLowerCase(Locale.ROOT).replace('.', '-');
        if (!"byteplus".equals(provider)) {
            provider = environment.getProperty("qingfeng.ai.capacity.text.endpoint-groups." + host, provider);
            if ("byteplus".equals(provider))
                throw new IllegalArgumentException("The BytePlus quota group is reserved for its own transport");
        }
        String prefix = "qingfeng.ai.capacity.text." + provider + ".";
        String scope = environment.getProperty(prefix + "account", provider);
        if (!scope.matches("[a-zA-Z0-9_-]{1,70}")) throw new IllegalArgumentException("Invalid AI quota account");
        if ("byteplus".equals(provider) && (scope.equalsIgnoreCase(environment.getProperty("qingfeng.ai.capacity.text.ark.account","ark"))
                || scope.equalsIgnoreCase(environment.getProperty("qingfeng.ai.capacity.text.openai.account","openai"))))
            throw new IllegalArgumentException("BytePlus requires an independent AI quota account");
        long requestsPerMinute = environment.getProperty(prefix + "rpm", Long.class, 60L);
        long tokensPerMinute = environment.getProperty(prefix + "tpm", Long.class, 1_000_000L);
        long tokensPerDay = environment.getProperty(prefix + "daily-tokens", Long.class, 100_000_000L);
        long requestsPerDay = environment.getProperty(prefix+"daily-requests",Long.class,Long.MAX_VALUE);
        var dayZone = java.time.ZoneId.of(environment.getProperty(prefix+"day-zone",
            "gemini".equals(provider) ? "America/Los_Angeles" : "UTC"));
        int reviewPercent=environment.getProperty(prefix+"review-minute-percent",Integer.class,40);
        if (reviewPercent<1 || reviewPercent>99) throw new IllegalArgumentException("Invalid lyric review minute share");
        return new Limits(scope,requestsPerMinute,tokensPerMinute,tokensPerDay,requestsPerDay,dayZone,reviewPercent);
    }

    void holdDay(Limits limits,Timestamp day,long tokens,int requests) {
        reserveWindow(limits.scope(),"DAY",day,tokens,requests,limits.dailyTokens(),limits.rpd());
    }

    private static long draftShare(long limit,int reviewPercent) {
        int percent=100-reviewPercent;
        return (limit/100)*percent + (limit%100)*percent/100;
    }

    boolean draftAvailable(Limits limits,Timestamp minute,long estimate) {
        long rpm=draftShare(limits.rpm(),limits.reviewPercent());
        long tpm=draftShare(limits.tpm(),limits.reviewPercent());
        if (rpm<1 || tpm<estimate) return false;
        return db.queryForObject("""
            SELECT COUNT(*) FROM ai_capacity_model_usage WHERE account_scope=? AND period_kind='DRAFT'
            AND period_start=? AND (requests>=? OR tokens>?)
            """,Integer.class,limits.scope(),minute,rpm,tpm-estimate)==0;
    }

    void takeLyricMinute(Limits limits,Timestamp minute,long tokens,int step) {
        takeMinute(limits,minute,tokens);
        if (step==0) reserveWindow(limits.scope(),"DRAFT",minute,tokens,1,
            draftShare(limits.tpm(),limits.reviewPercent()),draftShare(limits.rpm(),limits.reviewPercent()));
    }

    void takeMinute(Limits limits,Timestamp minute,long tokens) {
        if (tokens < 1) throw limited();
        reserveWindow(limits.scope(),"MINUTE",minute,tokens,1,limits.tpm(),limits.rpm());
    }

    void releaseHold(String scope,Timestamp day,long tokens,int requests) {
        if (tokens==0 && requests==0) return;
        if (db.update("""
            UPDATE ai_capacity_model_usage SET requests=requests-?,tokens=tokens-?
            WHERE account_scope=? AND period_kind='DAY' AND period_start=? AND requests>=? AND tokens>=?
            """,requests,tokens,scope,day,requests,tokens)!=1) throw new IllegalStateException("Missing daily lyric reservation");
    }

    private void reserveWindow(String scope, String kind, Timestamp window, long estimate, int count, long tokens, long requests) {
        if (estimate<0 || count<0 || tokens<estimate || requests<count) throw limited();
        db.update("""
            INSERT INTO ai_capacity_model_usage(account_scope,period_kind,period_start,requests,tokens)
            VALUES(?,?,?,0,0) ON DUPLICATE KEY UPDATE account_scope=account_scope
            """, scope, kind, window);
        if (db.update("""
            UPDATE ai_capacity_model_usage SET requests=requests+?,tokens=tokens+?
            WHERE account_scope=? AND period_kind=? AND period_start=? AND requests<=? AND tokens<=?
            """, count, estimate, scope, kind, window, requests-count, tokens-estimate) != 1) throw limited();
    }

    void adjust(String scope, String kind, Timestamp window, long delta) {
        db.update("""
            UPDATE ai_capacity_model_usage SET tokens=GREATEST(0,tokens+?)
            WHERE account_scope=? AND period_kind=? AND period_start=?
            """, delta, scope, kind, window);
    }

    private static DomainException limited() {
        return new DomainException("AI_PROVIDER_RATE_LIMITED", "模型服务当前额度已满，请稍后重试。");
    }
}
