package com.qingfeng.music.generation.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.EnumMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 提交、只读查询和音频归档各有固定数量的循环，没有无界任务队列。
 * 每个循环完成后才等待扫描间隔；网络或上传阻塞不会占用其他阶段的线程。
 */
public final class GenerationDispatcher implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(GenerationDispatcher.class.getName());
    private final java.util.function.Predicate<ExecutionRepository.Phase> scan;
    private final long scanMillis;
    private final int submissions, queries, archives;
    private final boolean drainSubmissions;
    private final List<ScheduledThreadPoolExecutor> pools = new ArrayList<>();
    private final EnumMap<ExecutionRepository.Phase,ScheduledThreadPoolExecutor> phasePools=new EnumMap<>(ExecutionRepository.Phase.class);
    private final EnumMap<ExecutionRepository.Phase,AtomicBoolean> wakeups=new EnumMap<>(ExecutionRepository.Phase.class);
    private boolean started, closed;

    public GenerationDispatcher(Consumer<ExecutionRepository.Phase> scan, Duration interval,
                                int submissions, int queries, int archives) {
        this(interval, submissions, queries, archives, asPredicate(scan));
    }

    private static java.util.function.Predicate<ExecutionRepository.Phase> asPredicate(Consumer<ExecutionRepository.Phase> scan) {
        java.util.Objects.requireNonNull(scan);
        return phase -> { scan.accept(phase); return true; };
    }

    public GenerationDispatcher(Duration interval, int submissions, int queries, int archives,
                                java.util.function.Predicate<ExecutionRepository.Phase> scan) {
        this(interval, submissions, queries, archives, scan, false);
    }

    /** Only the ordinary music runner opts into bounded, work-conserving submission. */
    public GenerationDispatcher(Duration interval, int submissions, int queries, int archives,
                                java.util.function.Predicate<ExecutionRepository.Phase> scan,
                                boolean drainSubmissions) {
        this.drainSubmissions = drainSubmissions;
        this.scan = java.util.Objects.requireNonNull(scan);
        this.scanMillis = interval.toMillis();
        if (scanMillis < 1) throw new IllegalArgumentException("任务扫描间隔必须大于0");
        validateWorkers(submissions, 16);
        validateWorkers(queries, 16);
        validateWorkers(archives, 64);
        if (submissions + queries + archives == 0) throw new IllegalArgumentException("至少启用一个音乐执行阶段");
        this.submissions = submissions;
        this.queries = queries;
        this.archives = archives;
    }

    public boolean supports(ExecutionRepository.Phase phase) {
        return switch (phase) {
            case SUBMIT -> submissions > 0;
            case QUERY -> queries > 0;
            case ARCHIVE -> archives > 0;
            case ANY -> false;
        };
    }

    private static void validateWorkers(int count, int maximum) {
        if (count < 0 || count > maximum) throw new IllegalArgumentException("音乐执行阶段的线程数须在0到" + maximum + "之间");
    }

    public synchronized void start() {
        if (closed) throw new IllegalStateException("音乐任务执行器已经关闭");
        if (started) return;
        started = true;
        startPool(ExecutionRepository.Phase.SUBMIT, submissions);
        startPool(ExecutionRepository.Phase.QUERY, queries);
        startPool(ExecutionRepository.Phase.ARCHIVE, archives);
    }

    private void startPool(ExecutionRepository.Phase phase, int workers) {
        if (workers == 0) return;
        var sequence = new AtomicInteger();
        var pool = new ScheduledThreadPoolExecutor(workers, runnable -> {
            var thread = new Thread(runnable, "music-" + phase.name().toLowerCase(java.util.Locale.ROOT)
                    + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        pools.add(pool);
        phasePools.put(phase,pool);wakeups.put(phase,new AtomicBoolean());
        for (int i = 0; i < workers; i++) {
            pool.execute(new Runnable() {
                private long delay = scanMillis;
                public void run() {
                    if (pool.isShutdown()) return;
                    int limit = drainSubmissions && phase == ExecutionRepository.Phase.SUBMIT ? 8 : 1;
                    int completed = 0;
                    while (completed < limit && !pool.isShutdown()) {
                        if (!scanOnce(phase)) break;
                        completed++;
                    }
                    boolean worked = completed > 0;
                    boolean continueBatch = limit > 1 && completed == limit;
                    long ceiling = Math.max(scanMillis, 4000L);
                    delay = worked ? scanMillis : delay >= ceiling / 2 ? ceiling : delay * 2;
                    long jitter = worked ? 0 : java.util.concurrent.ThreadLocalRandom.current().nextLong(delay / 8 + 1);
                    if (!pool.isShutdown()) {
                        try { pool.schedule(this, continueBatch ? 0 : delay - jitter, TimeUnit.MILLISECONDS); }
                        catch (RejectedExecutionException stopping) { if (!pool.isShutdown()) throw stopping; }
                    }
                }
            });
        }
    }

    /** Broker notifications share the existing phase pool, with at most one extra queued/running scan. */
    public boolean wakeup(ExecutionRepository.Phase phase) { return wakeup(phase, 1); }

    /** Broker bursts can be coalesced into a bounded drain on the same phase pool. */
    public boolean drainReady(ExecutionRepository.Phase phase) { return wakeup(phase, 16); }

    private synchronized boolean wakeup(ExecutionRepository.Phase phase, int maxScans) {
        if(!started||closed||!phasePools.containsKey(phase))return false;
        var pending=wakeups.get(phase);if(!pending.compareAndSet(false,true))return false;
        try {
            var pool = phasePools.get(phase);
            pool.execute(() -> {
                try {
                    for (int i = 0; i < maxScans && !pool.isShutdown(); i++) {
                        if (!scanOnce(phase)) break;
                    }
                } finally { pending.set(false); }
            });
            return true;
        }
        catch(RejectedExecutionException stopping){pending.set(false);return false;}
    }
    private boolean scanOnce(ExecutionRepository.Phase phase){
        try{return scan.test(phase);}catch(RuntimeException error){
            LOG.warning("music_scan_failed phase="+phase+" exception="+error.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        pools.forEach(ScheduledThreadPoolExecutor::shutdown);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean interrupted = false;
        for (var pool : pools) {
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                if (!pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) pool.shutdownNow();
            } catch (InterruptedException error) {
                interrupted = true;
                pool.shutdownNow();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
