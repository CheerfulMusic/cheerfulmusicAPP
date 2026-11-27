package com.qingfeng.music.server.tracing;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounded, process-local diagnostics; never writes into the business database. */
@Component
public class TraceStore {
    private final boolean enabled;
    private final int capacity;
    private final Deque<TraceRecord> records = new ArrayDeque<>();
    private record Grant(String token, long generation) {}
    private final Map<String, Grant> grants = new HashMap<>();
    private long nextGeneration;
    private final AtomicLong dropped = new AtomicLong();

    public TraceStore(@Value("${qingfeng.tracing.enabled:false}") boolean enabled,
                      @Value("${qingfeng.tracing.capacity:2000}") int capacity) {
        this.enabled = enabled;
        this.capacity = Math.max(1, Math.min(capacity, 10000));
    }
    public boolean enabled() { return enabled; }
    public long dropped() { return dropped.get(); }
    public synchronized List<TraceRecord> snapshot() { return List.copyOf(records); }
    public synchronized String grantUser(String userId) {
        if (!enabled || userId == null || userId.isBlank() || (!grants.containsKey(userId) && grants.size() >= 2000)) return null;
        String token = UUID.randomUUID().toString() + UUID.randomUUID();
        grants.put(userId, new Grant(token, ++nextGeneration));
        return token;
    }
    synchronized long authorize(String userId, String token) {
        Grant grant = grants.get(userId);
        if (!enabled || grant == null || token == null || !java.security.MessageDigest.isEqual(grant.token().getBytes(java.nio.charset.StandardCharsets.UTF_8), token.getBytes(java.nio.charset.StandardCharsets.UTF_8))) return -1;
        return grant.generation();
    }
    public synchronized boolean authorized(String userId, String token) { return authorize(userId, token) >= 0; }
    synchronized void add(TraceRecord record, long generation) {
        Grant current = grants.get(record.userId());
        if (!enabled || current == null || current.generation() != generation) return;
        if (records.size() >= capacity) { records.removeFirst(); dropped.incrementAndGet(); }
        records.addLast(record);
    }
    public synchronized void deleteUser(String userId) {
        grants.remove(userId);
        records.removeIf(record -> record.userId().equals(userId));
    }
}
