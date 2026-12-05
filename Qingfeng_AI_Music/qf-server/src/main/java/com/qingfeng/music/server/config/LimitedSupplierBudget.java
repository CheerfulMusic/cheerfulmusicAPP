package com.qingfeng.music.server.config;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.provider.LimitedSupplierSpend;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** UTC-day upper bounds in US cents, separate from all customer balances and model token scopes. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="qingfeng.singer.limited", havingValue="true")
public class LimitedSupplierBudget {
    public static final int DAILY_CENTS = 500;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;

    public LimitedSupplierBudget(JdbcTemplate db, PlatformTransactionManager manager) {
        this.db = db;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Bean(destroyMethod="close")
    AutoCloseable limitedSupplierWireGate() { return LimitedSupplierSpend.install(this::reserve); }

    public void reserve(int cents) {
        if (cents < 1 || cents > DAILY_CENTS) throw new IllegalArgumentException("Invalid supplier reserve");
        transactions.executeWithoutResult(status -> {
            long day = db.queryForObject("SELECT FLOOR(UNIX_TIMESTAMP()/86400)*86400", Long.class);
            db.update("""
                    INSERT INTO ai_capacity_model_usage(account_scope,period_kind,period_start,requests,tokens)
                    VALUES ('singer-limited','USCENT',FROM_UNIXTIME(?),0,0)
                    ON DUPLICATE KEY UPDATE account_scope=account_scope
                    """, day);
            int changed = db.update("""
                    UPDATE ai_capacity_model_usage SET requests=requests+1,tokens=tokens+?
                    WHERE account_scope='singer-limited' AND period_kind='USCENT' AND period_start=FROM_UNIXTIME(?)
                    AND tokens<=?
                    """, cents, day, DAILY_CENTS-cents);
            if (changed != 1) throw new DomainException(LimitedSupplierSpend.LIMIT, "当日模型费用额度已用尽，请次日再试。");
        });
    }
}
