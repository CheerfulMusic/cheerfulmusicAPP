package com.qingfeng.music.server.security;

import io.lettuce.core.SslVerifyMode;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Uses an independent Redis identity that can observe, but cannot open, a production canary. */
public final class LogtoCanaryLease implements AutoCloseable {
    private static final DefaultRedisScript<Long> OPEN = new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) == 'open' and redis.call('PTTL',KEYS[1]) > 0 then return 1 end
        return 0
        """, Long.class);

    private final StringRedisTemplate redis;
    private final List<String> keys;
    private final Runnable dispose;

    LogtoCanaryLease(StringRedisTemplate redis, String leaseId) {
        this(redis, leaseId, () -> {});
    }

    private LogtoCanaryLease(StringRedisTemplate redis, String leaseId, Runnable dispose) {
        this.redis = redis;
        keys = List.of("qingfeng:login:canary:lease:" + leaseId);
        this.dispose = dispose;
    }

    public static LogtoCanaryLease connect(StringRedisTemplate state, String leaseId, String username, String password) {
        if (!leaseId.matches("[0-9a-f]{32}"))
            throw new IllegalStateException("Logto canary requires a fresh activation ID and a read-only Redis login");
        var connection = observationConnection(state, username, password);
        try {
            connection.afterPropertiesSet();
            return new LogtoCanaryLease(new StringRedisTemplate(connection), leaseId, connection::destroy);
        } catch (RuntimeException failure) {
            connection.destroy();
            throw failure;
        }
    }

    static LettuceConnectionFactory observationConnection(StringRedisTemplate state, String username, String password) {
        if (username.isBlank() || password.isBlank())
            throw new IllegalStateException("Login observation requires a read-only Redis login");
        if (!(state.getConnectionFactory() instanceof LettuceConnectionFactory upstream)
                || !upstream.getClientConfiguration().isUseSsl()
                || upstream.getClientConfiguration().getVerifyMode() != SslVerifyMode.FULL
                || upstream.getClientConfiguration().getRedisCredentialsProviderFactory().isPresent()
                || upstream.getStandaloneConfiguration() == null
                || upstream.getClusterConfiguration() != null || upstream.getSentinelConfiguration() != null)
            throw new IllegalStateException("Login observation requires the private standalone Redis TLS profile");
        var source = upstream.getStandaloneConfiguration();
        if (username.equals(source.getUsername()))
            throw new IllegalStateException("The Redis observation identity must be separate from login state");
        var target = new RedisStandaloneConfiguration(source.getHostName(), source.getPort());
        target.setDatabase(source.getDatabase());
        target.setUsername(username);
        target.setPassword(RedisPassword.of(password));
        return new LettuceConnectionFactory(target, upstream.getClientConfiguration());
    }

    boolean active() {
        try {
            return Long.valueOf(1).equals(redis.execute(OPEN, keys));
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    @Override public void close() {
        dispose.run();
    }
}
