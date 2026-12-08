package com.qingfeng.music.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.*;

/** atomically reserve every dimension before starting a paid/provider operation. */
public final class NativeLoginRateLimiter {
    private static final int MAX_BUCKETS = 32_768;
    private final LoginTrafficPolicy policy;
    private final Clock clock;
    private final Map<String, Bucket> buckets = new HashMap<>();
    record Rule(String key, int maximum, long duration) {}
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

    private final RedisNativeLoginBudget shared;
    public NativeLoginRateLimiter(LoginTrafficPolicy policy, Clock clock) { this(policy,clock,null); }
    private NativeLoginRateLimiter(LoginTrafficPolicy policy, Clock clock, RedisNativeLoginBudget shared) {
        this.policy = Objects.requireNonNull(policy); this.clock = Objects.requireNonNull(clock); this.shared=shared;
    }
    public static NativeLoginRateLimiter shared(LoginTrafficPolicy policy,org.springframework.data.redis.core.StringRedisTemplate redis) {
        return new NativeLoginRateLimiter(policy,Clock.systemUTC(),new RedisNativeLoginBudget(redis));
    }

    public void acquire(String ip, String identifier, boolean sending) {
        String person = hash(identifier.toLowerCase(Locale.ROOT));
        List<Rule> rules = new ArrayList<>();
        rules.add(new Rule((sending ? "send-ip:" : "verify-ip:") + hash(ip),
                sending ? policy.sendIpPerMinute() : policy.verifyIpPerMinute(), 60_000));
        rules.add(new Rule((sending ? "send-id:" : "verify-id:") + person, sending ? 5 : 15, 3_600_000));
        if (sending) {
            rules.add(new Rule("cooldown:" + person, 1, 60_000));
            rules.add(new Rule("global-minute", policy.sendGlobalPerMinute(), 60_000));
            rules.add(new Rule("global-hour", policy.sendGlobalPerHour(), 3_600_000));
            if (policy.sendGlobalPerDay() > 0) {
                rules.add(new Rule("global-day", policy.sendGlobalPerDay(), 86_400_000));
            }
        }
        reserve(rules);
    }

    /** Bound routed requests independently of actual code delivery and verification attempts. */
    public void acquireRoutedCodeRequest(String ip,boolean sending) {
        String key = (sending ? "directory-probe-ip:" : "directory-resume-ip:") + hash(ip);
        reserve(List.of(new Rule(key, sending ? policy.sendIpPerMinute() : policy.verifyIpPerMinute(), 60_000)));
    }

    private void reserve(List<Rule> rules) {
        if(shared!=null){
            long retry=shared.reserve(rules,MAX_BUCKETS);
            if(retry>0)throw new Limited(retry);
            return;
        }
        acquireLocal(rules);
    }
    private synchronized void acquireLocal(List<Rule> rules) {
        long now = clock.millis();
        buckets.entrySet().removeIf(e -> e.getValue().until <= now);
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
