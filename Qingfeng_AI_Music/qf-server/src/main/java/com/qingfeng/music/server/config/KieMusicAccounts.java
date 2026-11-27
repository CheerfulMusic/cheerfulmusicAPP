package com.qingfeng.music.server.config;

import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Public route names are stable. Credentials are never stored with music tasks. */
final class KieMusicAccounts {
    record Account(String queue, String key, KieRequestLimiter limiter, boolean acceptNew) {
        @Override public String toString() { return queue; }
    }

    private final List<Account> accounts;
    private final JdbcTemplate database;

    KieMusicAccounts(Environment env, KieRequestLimiter primaryLimiter, JdbcTemplate db,
                     PlatformTransactionManager tx, MeterRegistry metrics) {
        database=db;
        String key = env.getProperty("qingfeng.providers.kie.api-key",env.getProperty("KIE_API_KEY","")).trim();
        String root = "qingfeng.providers.kie.music.";
        var list = new ArrayList<Account>();
        list.add(new Account("kie-suno",key,primaryLimiter,env.getProperty(root+"primary.accept-new",Boolean.class,true)));
        String extra = env.getProperty(root+"extra-accounts","").trim();
        if (!extra.isEmpty()) {
            if (key.isBlank()) throw new IllegalArgumentException("多账号模式需要保留原 KIE 主账号");
            var credentials = new HashSet<String>();
            credentials.add(key);
            var scopes = new HashSet<String>();
            scopes.add(env.getProperty("qingfeng.providers.kie.rate-limit.scope","primary"));
            for (String name : extra.split(",",-1)) {
                String alias = name.trim();
                String scope = "music-"+alias;
                if (!alias.matches("[a-z][a-z0-9-]{0,23}") || "primary".equals(alias) || !scopes.add(scope))
                    throw new IllegalArgumentException("KIE 音乐账号别名为空、重复或不合法");
                String prefix = root+"accounts."+alias+".";
                String credential = env.getProperty(prefix+"api-key","").trim();
                if (credential.isEmpty() || !credentials.add(credential))
                    throw new IllegalArgumentException("KIE 音乐账号 "+alias+" 的凭据缺失或重复");
                var limiter = limiter(db,tx,env,metrics,scope);
                list.add(new Account("kie-suno:"+alias,credential,limiter,env.getProperty(prefix+"accept-new",Boolean.class,true)));
            }
        }
        accounts = List.copyOf(list);
    }

    List<Account> all() { return accounts; }

    java.util.Set<String> cooling() {
        if (accounts.size()<2) return java.util.Set.of();
        return new java.util.HashSet<>(database.query("""
            SELECT provider FROM generation_worker_lock WHERE provider LIKE 'kie-health:%'
                AND lease_until>CURRENT_TIMESTAMP(6)
            """,(rs,n)->rs.getString(1).substring("kie-health:".length())));
    }

    void cooldown(String queue,int seconds) {
        if (accounts.size()<2) return;
        database.update("""
            INSERT INTO generation_worker_lock(provider,lease_until)
            VALUES(?,TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))
            ON DUPLICATE KEY UPDATE lease_until=GREATEST(COALESCE(lease_until,CURRENT_TIMESTAMP(6)),
                TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))
            ""","kie-health:"+queue,seconds,seconds);
    }

    static KieRequestLimiter limiter(JdbcTemplate db, PlatformTransactionManager tx, Environment env,
                                     MeterRegistry metrics, String scope) {
        var creates = metrics.timer("qingfeng.kie.admission.wait","operation","create","scope",scope);
        var reads = metrics.timer("qingfeng.kie.admission.wait","operation","read","scope",scope);
        String prefix = "qingfeng.providers.kie.rate-limit.";
        return new KieRequestLimiter(db,new TransactionTemplate(tx),scope,
            env.getProperty(prefix+"creates-per-ten-seconds",Integer.class,18),
            env.getProperty(prefix+"reads-per-second",Integer.class,8),
            Duration.ofSeconds(env.getProperty(prefix+"max-wait-seconds",Long.class,30L)))
            .recordWaitTimes(ns -> creates.record(ns,TimeUnit.NANOSECONDS),ns -> reads.record(ns,TimeUnit.NANOSECONDS));
    }
}
