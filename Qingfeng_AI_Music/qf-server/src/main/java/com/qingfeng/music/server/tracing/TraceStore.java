package com.qingfeng.music.server.tracing;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Bounded, process-local diagnostics; never writes into the business database. */
@Component
public class TraceStore implements AsyncTraceLinks {
    private final boolean enabled;
    private final int capacity;
    private final Deque<TraceRecord> records = new ArrayDeque<>();
    private record Grant(String token, long generation, Instant expiresAt) {}
    private final Map<String, Grant> grants = new HashMap<>();
    private final Clock clock;
    private ScheduledExecutorService reaper;
    private static final Duration RETENTION = Duration.ofHours(24);
    private long nextGeneration;
    private final LinkedHashMap<String, Link> taskLinks = new LinkedHashMap<>();
    @Override public synchronized void registerTask(String id, String userId, String parentTraceId, long generation) {
        expire(false);
        Grant current = grants.get(userId);
        if (!enabled || id == null || current == null || current.generation() != generation || !current.expiresAt().isAfter(clock.instant())) return;
        if (!taskLinks.containsKey(id) && taskLinks.size() >= 2000) taskLinks.remove(taskLinks.keySet().iterator().next());
        taskLinks.put(id, new Link(userId, parentTraceId, generation, current.expiresAt()));
    }
    @Override public synchronized Link taskLink(String id, String userId) {
        expire(false);
        Link link = taskLinks.get(id);
        Grant current = grants.get(userId);
        if (link == null || !link.userId().equals(userId) || current == null || current.generation() != link.generation() || !current.expiresAt().isAfter(clock.instant())) return null;
        return link;
    }
    private final AtomicLong dropped = new AtomicLong();
    private final long[] bounds = {10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000, 30000, 60000, Long.MAX_VALUE};
    private final long[] histogram = new long[bounds.length];
    private static final int MAX_ROUTES = 128;
    private final Map<String, long[]> routes = new LinkedHashMap<>();
    private final java.time.Instant startedAt = java.time.Instant.now();
    private long requests, errors, overflowRequests;

    @Autowired
    public TraceStore(@Value("${qingfeng.tracing.enabled:false}") boolean enabled,
                      @Value("${qingfeng.tracing.capacity:2000}") int capacity) {
        this(enabled, capacity, Clock.systemUTC());
    }
    TraceStore(boolean enabled, int capacity, Clock clock) {
        this.enabled = enabled;
        this.capacity = Math.max(1, Math.min(capacity, 10000));
        this.clock = clock;
    }
    public boolean enabled() { return enabled; }
    @PostConstruct void startReaper() {
        if (!enabled) return;
        reaper = Executors.newSingleThreadScheduledExecutor(r -> { Thread thread = new Thread(r, "diagnostic-retention"); thread.setDaemon(true); return thread; });
        reaper.scheduleWithFixedDelay(() -> { try { sweep(); } catch (RuntimeException ignored) { } }, 1, 1, TimeUnit.MINUTES);
    }
    @PreDestroy void stopReaper() { if (reaper != null) reaper.shutdownNow(); }
    public long dropped() { return dropped.get(); }
    synchronized void recordRequest(String route, int status, long durationMs) {
        requests++;
        if (status >= 500) errors++;
        String statusClass = status >= 100 && status < 600 ? (status / 100) + "xx" : "unknown";
        String key = route + " " + statusClass;
        if (!routes.containsKey(key) && routes.size() >= MAX_ROUTES) { key = "other " + statusClass; overflowRequests++; }
        long[] buckets = routes.computeIfAbsent(key, ignored -> new long[bounds.length]);
        for (int i = 0; i < bounds.length; i++) if (durationMs <= bounds[i]) { histogram[i]++; buckets[i]++; break; }
    }
    public synchronized Map<String, Object> metrics() {
        var routeMetrics = new ArrayList<Map<String, Object>>();
        routes.forEach((key, buckets) -> {
            int split = key.lastIndexOf(' ');
            routeMetrics.add(Map.of("route", key.substring(0, split), "statusClass", key.substring(split + 1), "buckets", Arrays.stream(buckets).boxed().toList()));
        });
        return Map.of("requests", requests, "errors", errors, "p50Ms", percentile(50), "p95Ms", percentile(95), "p99Ms", percentile(99), "startedAt", startedAt.toString(), "boundsMs", Arrays.stream(bounds).map(bound -> bound == Long.MAX_VALUE ? -1 : bound).boxed().toList(), "routes", routeMetrics, "overflowRequests", overflowRequests);
    }
    private long percentile(int percentile) {
        if (requests == 0) return 0;
        long target = Math.max(1, (long) Math.ceil(requests * (percentile / 100.0))), total = 0;
        for (int i = 0; i < bounds.length; i++) {
            total += histogram[i];
            if (total >= target) return bounds[i] == Long.MAX_VALUE ? -1 : bounds[i];
        }
        return 0;
    }
    private Instant nextSweep = Instant.MIN;
    private void expire(boolean force) {
        Instant now = clock.instant();
        if (!force && now.isBefore(nextSweep)) return;
        grants.values().removeIf(grant -> !grant.expiresAt().isAfter(now));
        taskLinks.values().removeIf(link -> !link.expiresAt().isAfter(now));
        records.removeIf(record -> !record.startedAt().plus(RETENTION).isAfter(now));
        nextSweep = now.plusSeconds(60);
    }
    synchronized void sweep() { expire(true); }
    public synchronized List<TraceRecord> snapshot() { expire(true); return List.copyOf(records); }
    public synchronized String grantUser(String userId) {
        expire(true);
        if (!enabled || userId == null || userId.isBlank() || (!grants.containsKey(userId) && grants.size() >= 2000)) return null;
        String token = UUID.randomUUID().toString() + UUID.randomUUID();
        taskLinks.values().removeIf(link -> link.userId().equals(userId));
        grants.put(userId, new Grant(token, ++nextGeneration, clock.instant().plus(RETENTION)));
        return token;
    }
    synchronized long authorize(String userId, String token) {
        expire(false);
        Grant grant = grants.get(userId);
        if (!enabled || grant == null || !grant.expiresAt().isAfter(clock.instant()) || token == null || !java.security.MessageDigest.isEqual(grant.token().getBytes(java.nio.charset.StandardCharsets.UTF_8), token.getBytes(java.nio.charset.StandardCharsets.UTF_8))) return -1;
        return grant.generation();
    }
    public synchronized boolean authorized(String userId, String token) { return authorize(userId, token) >= 0; }
    synchronized void add(TraceRecord record, long generation) {
        expire(false);
        Grant current = grants.get(record.userId());
        if (!enabled || current == null || !current.expiresAt().isAfter(clock.instant()) || current.generation() != generation || !record.startedAt().plus(RETENTION).isAfter(clock.instant())) return;
        if (records.size() >= capacity) { records.removeFirst(); dropped.incrementAndGet(); }
        records.addLast(record);
    }
    public synchronized void deleteUser(String userId) {
        grants.remove(userId);
        taskLinks.values().removeIf(link -> link.userId().equals(userId));
        records.removeIf(record -> record.userId().equals(userId));
    }
}
