package com.qingfeng.music.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.*;

/** Single active backend: atomically reserve every dimension before starting a paid/provider operation. */
public final class NativeLoginRateLimiter {
    private static final int MAX_BUCKETS = 32_768;
    private final LoginTrafficPolicy policy;
    private final Clock clock;
    private final Map<String, Bucket> buckets = new HashMap<>();
    private record Rule(String key, int maximum, long duration) {}
    private static final class Bucket {
        final long until;
        int count;
        Bucket(long until) { this.until = until; }
    }
    public static final class Limited extends RuntimeException {
        private final long retryAfter;
        private Limited(long retryAfter) { super("Login traffic budget exhausted"); this.retryAfter = retryAfter; }
        public long retryAfter() { return retryAfter; }
    }

    public NativeLoginRateLimiter(LoginTrafficPolicy policy, Clock clock) {
        this.policy = Objects.requireNonNull(policy); this.clock = Objects.requireNonNull(clock);
    }

    public synchronized void acquire(String ip, String identifier, boolean sending) {
        long now = clock.millis();
        buckets.entrySet().removeIf(e -> e.getValue().until <= now);
        String person = hash(identifier.toLowerCase(Locale.ROOT));
        List<Rule> rules = new ArrayList<>();
        rules.add(new Rule((sending ? "send-ip:" : "verify-ip:") + hash(ip),
                sending ? policy.sendIpPerMinute() : policy.verifyIpPerMinute(), 60_000));
        rules.add(new Rule((sending ? "send-id:" : "verify-id:") + person, sending ? 5 : 15, 3_600_000));
        if (sending) {
            rules.add(new Rule("cooldown:" + person, 1, 60_000));
            rules.add(new Rule("global-minute", policy.sendGlobalPerMinute(), 60_000));
            rules.add(new Rule("global-hour", policy.sendGlobalPerHour(), 3_600_000));
        }
        long retry = 0;
        int missing = 0;
        for (Rule rule : rules) {
            Bucket bucket = buckets.get(rule.key);
            if (bucket == null) missing++;
            else if (bucket.count >= rule.maximum) retry = Math.max(retry, (bucket.until - now + 999) / 1000);
        }
        if (retry > 0) throw new Limited(retry);
        if (buckets.size() + missing > MAX_BUCKETS) throw new Limited(60);
        for (Rule rule : rules) buckets.computeIfAbsent(rule.key, k -> new Bucket(now + rule.duration)).count++;
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
