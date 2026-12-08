package com.qingfeng.music.server.security;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Shared admission for contacts already confirmed as new by the account router. */
public final class NewRegistrationRollout implements AutoCloseable {
    public static final String KEY = "qingfeng:login:registration:rollout:v1";
    private static final int MAX_ALLOWLIST = 256;
    private static final int MAX_POLICY_LENGTH = 48 + 65 * MAX_ALLOWLIST;
    private static final Pattern CONTACT_HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern PERCENT = Pattern.compile("0|[1-9][0-9]{0,2}");
    private final StringRedisTemplate redis;
    private final Runnable dispose;

    public NewRegistrationRollout(StringRedisTemplate redis) {
        this(redis, () -> {});
    }

    private NewRegistrationRollout(StringRedisTemplate redis, Runnable dispose) {
        this.redis = Objects.requireNonNull(redis);
        this.dispose = dispose;
    }

    public static NewRegistrationRollout connect(StringRedisTemplate state, String username, String password) {
        var connection = LogtoCanaryLease.observationConnection(state, username, password);
        try {
            connection.afterPropertiesSet();
            return new NewRegistrationRollout(new StringRedisTemplate(connection), connection::destroy);
        } catch (RuntimeException failure) {
            connection.destroy();
            throw failure;
        }
    }

    @Override public void close() {
        dispose.run();
    }

    /** The input is the existing HMAC of the normalized, channel-qualified registration contact. */
    public boolean allows(String locatorHash) {
        return allowedRevision(locatorHash) != null;
    }

    public String allowedRevision(String locatorHash) {
        if (locatorHash == null || !CONTACT_HASH.matcher(locatorHash).matches()) return null;
        try {
            // Always consult the primary through the bounded shared connection so a pause takes effect on both APIs.
            return revisionFor(redis.opsForValue().get(KEY), locatorHash);
        } catch (DataAccessException unavailable) {
            return null;
        }
    }

    private static String revisionFor(String policy, String locatorHash) {
        if (policy == null || policy.length() > MAX_POLICY_LENGTH) return null;
        String[] fields = policy.split("\\|", -1);
        if (fields.length != 5 || !"v1".equals(fields[0]) || !"open".equals(fields[1])
            || !PERCENT.matcher(fields[2]).matches() || !REVISION.matcher(fields[3]).matches()) return null;

        int percent = Integer.parseInt(fields[2]);
        if (percent > 100) return null;
        Set<String> allowlist = new HashSet<>();
        if (!fields[4].isEmpty()) {
            String[] allowed = fields[4].split(",", -1);
            if (allowed.length > MAX_ALLOWLIST) return null;
            for (String hash : allowed) {
                if (!CONTACT_HASH.matcher(hash).matches() || !allowlist.add(hash)) return null;
            }
        }
        long cohort = Long.remainderUnsigned(Long.parseUnsignedLong(locatorHash, 0, 16, 16), 100);
        return allowlist.contains(locatorHash) || cohort < percent ? fields[3] : null;
    }
}
