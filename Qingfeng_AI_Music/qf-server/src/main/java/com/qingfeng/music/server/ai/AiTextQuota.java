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
import org.springframework.jdbc.core.ResultSetExtractor;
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
        Timestamp second = tx.execute(status -> {
            holdDay(limits,day,estimatedTokens,1);
            return takeMinute(limits,minute,estimatedTokens,sharesDraftBudget);
        });
        return actual -> {
            try {
                long delta = Math.subtractExact(actual, estimatedTokens);
                tx.executeWithoutResult(status -> {
                    adjust(limits.scope(), "DAY", day, delta);
                    adjustMinute(limits.scope(), minute, second, delta, sharesDraftBudget, limits.reserveOutputLimit());
                });
            } catch (RuntimeException error) {
                LOG.log(System.Logger.Level.WARNING, "AI quota settlement unavailable: {0}", error.getClass().getSimpleName());
            }
        };
    }

    record Limits(String scope,long rpm,long tpm,long dailyTokens,long rpd,java.time.ZoneId zone,int reviewPercent,boolean reserveOutputLimit) {
        Timestamp day(Instant now) { return Timestamp.from(now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()); }
    }

    Instant databaseTime() {
        return Objects.requireNonNull(db.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
    }

    boolean providerEnforcedTpm(String provider, URI endpoint) {
        return "openai".equals(provider)
            && URI.create("https://api.openai.com/v1/responses").equals(endpoint)
            && environment.getProperty("qingfeng.ai.capacity.text.openai.provider-enforced-tpm",Boolean.class,false);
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
        boolean reserveOutputLimit = environment.getProperty(prefix+"reserve-output-limit",Boolean.class,
            "openai".equals(provider) || "byteplus".equals(provider));
        return new Limits(scope,requestsPerMinute,tokensPerMinute,tokensPerDay,requestsPerDay,dayZone,reviewPercent,reserveOutputLimit);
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

    Timestamp takeLyricMinute(Limits limits,Timestamp minute,long tokens,int step) {
        return takeMinute(limits,minute,tokens,step==0);
    }

    private Timestamp takeMinute(Limits limits,Timestamp minute,long tokens,boolean draft) {
        if (tokens < 1) throw limited();
        reserveWindow(limits.scope(),"MINUTE",minute,tokens,1,limits.tpm(),limits.rpm());
        long draftTpm = draftShare(limits.tpm(),limits.reviewPercent());
        long draftRpm = draftShare(limits.rpm(),limits.reviewPercent());
        if (draft) reserveWindow(limits.scope(),"DRAFT",minute,tokens,1,draftTpm,draftRpm);

        // This account-wide row also serializes reservations on opposite sides of midnight.
        db.update("""
            INSERT INTO ai_capacity_model_usage(account_scope,period_kind,period_start,requests,tokens)
            VALUES(?,'LOCK',?,0,0) ON DUPLICATE KEY UPDATE account_scope=account_scope
            """,limits.scope(),Timestamp.from(Instant.EPOCH.plusSeconds(86400)));
        Instant now = databaseTime().truncatedTo(ChronoUnit.SECONDS);
        Timestamp second = Timestamp.from(now);
        // A partial oldest second can still contain an unexpired send.
        Timestamp oldest = Timestamp.from(now.minusSeconds(60));
        db.update("""
            DELETE FROM ai_capacity_model_usage WHERE account_scope=?
            AND period_kind IN ('SEC','DSEC') AND period_start<?
            """,limits.scope(),oldest);
        reserveSecond(limits.scope(),"SEC",second,tokens,limits.tpm(),limits.rpm());
        if (draft) reserveSecond(limits.scope(),"DSEC",second,tokens,draftTpm,draftRpm);
        return second;
    }

    private void reserveSecond(String scope,String kind,Timestamp second,long tokens,long tpm,long rpm) {
        db.query("""
            SELECT requests,tokens FROM ai_capacity_model_usage
            WHERE account_scope=? AND period_kind=? ORDER BY period_start FOR UPDATE
            """,(ResultSetExtractor<Void>) rows -> {
                long remainingRequests = rpm;
                long remainingTokens = tpm;
                while (rows.next()) {
                    remainingRequests -= rows.getLong(1);
                    remainingTokens -= rows.getLong(2);
                    if (remainingRequests < 1 || remainingTokens < tokens) throw limited();
                }
                return null;
            },scope,kind);
        db.update("""
            INSERT INTO ai_capacity_model_usage(account_scope,period_kind,period_start,requests,tokens)
            VALUES(?,?,?,1,?) ON DUPLICATE KEY UPDATE requests=requests+1,tokens=tokens+?
            """,scope,kind,second,tokens,tokens);
    }

    void adjustMinute(String scope,Timestamp minute,Timestamp second,long delta,boolean draft,boolean reserveOutputLimit) {
        adjust(scope,"MINUTE",minute,delta);
        if (draft) adjust(scope,"DRAFT",minute,delta);
        // Late receipts update their original second only while that bucket is still present.
        if (delta > 0 || !reserveOutputLimit) adjust(scope,"SEC",second,delta);
        if (draft) adjust(scope,"DSEC",second,delta);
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
