package com.qingfeng.music.server.config;

import com.qingfeng.music.creation.*;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.LyricsCompositionService;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcQuickCreationRepository;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.core.env.Environment;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"})
public class QuickCreationConfiguration {
    @Bean QuickCreationRepository quickCreationRepository(JdbcTemplate jdbc,PlatformTransactionManager manager,org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.observability.DiagnosticAuthorizations> diagnostics,
            java.util.Optional<com.qingfeng.music.events.WorkflowEvents> events,Environment env) {
        boolean bounded=env.getProperty("qingfeng.generation.kie-first-overflow-enabled",Boolean.class,false)
                || env.getProperty("qingfeng.singer.limited",Boolean.class,false);
        int maximum=bounded?env.getRequiredProperty("qingfeng.creation.quick.max-pending",Integer.class):0;
        if (bounded && maximum<1) throw new IllegalStateException("Bounded Quick creation requires a positive qingfeng.creation.quick.max-pending");
        var repository=new JdbcQuickCreationRepository(jdbc, new TransactionTemplate(manager),
                id -> diagnostics.ifAvailable(d -> d.saveTask(id)), events.orElse(com.qingfeng.music.events.WorkflowEvents.NONE));
        return bounded?repository.withBoundedPendingAdmission(maximum):repository;
    }
    @Bean QuickCreationService quickCreationService(QuickCreationRepository repository,WorkApi works,LyricsApi lyrics,LyricsCompositionService composer,GenerationApi generation,Environment env,@org.springframework.beans.factory.annotation.Qualifier("quickLyricsWriter") com.qingfeng.music.lyrics.application.LyricsWriter writer,com.qingfeng.music.generation.application.port.MusicProvider provider,com.qingfeng.music.server.web.app.CreationQuotes quotes, org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.tracing.QuickTraceObservation> observation){
        return new QuickCreationService(repository,works,lyrics,composer,generation,writer.isConfigured()&&provider.isConfigured()&&env.getProperty("qingfeng.lyrics.enabled",Boolean.class,false)&&env.getProperty("qingfeng.quick.enabled",Boolean.class,true)&&env.getProperty("qingfeng.generation.enabled",Boolean.class,false)&&acceptEnabled(env)).withStageApproval(quotes::quickStage).withObservation(observation.getIfAvailable());
    }
    /** 默认沿用音乐调度开关；显式设置时仅开启写词/提交编排，不领取音乐查询和归档队列。 */
    public static boolean schedulerEnabled(Environment env){return env.getProperty("qingfeng.quick.scheduler-enabled",Boolean.class,env.getProperty("qingfeng.generation.scheduler-enabled",Boolean.class,true));}
    /** API-only acceptance is explicit; disabling local schedulers still disables paid Quick admission by default. */
    public static boolean acceptEnabled(Environment env){return env.getProperty("qingfeng.quick.accept-enabled",Boolean.class,schedulerEnabled(env));}
    @Bean(destroyMethod="close")
    @ConditionalOnExpression("${qingfeng.quick.enabled:true} && ${qingfeng.generation.enabled:false} && ${qingfeng.quick.scheduler-enabled:${qingfeng.generation.scheduler-enabled:true}}")
    QuickRunner quickRunner(QuickCreationService service,Environment env){return new QuickRunner(service,env.getProperty("qingfeng.quick.workers",Integer.class,4),
            env.getProperty("qingfeng.quick.scan-ms",Long.class,1000L));}
    @Bean org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent> quickRunnerStartup(org.springframework.beans.factory.ObjectProvider<QuickRunner> runner){return event->runner.ifAvailable(QuickRunner::start);}
    static final class QuickRunner implements AutoCloseable, com.qingfeng.music.events.TaskEventHandler {
        private static final int DRAIN_LIMIT = 16;
        private static final long DRAIN_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
        // Both flags are protected by this; no monitor is held while advancing business work.
        private boolean wakePending, wakeRequested;
        private volatile boolean closed;
        private final java.util.function.LongSupplier nanoTime;
        private final ScheduledThreadPoolExecutor pool;private final QuickCreationService service;private final int workers;private final long scanMillis;private boolean started;
        QuickRunner(QuickCreationService service,int workers,long scanMillis){
            this(service, workers, scanMillis, System::nanoTime);
        }
        QuickRunner(QuickCreationService service,int workers,long scanMillis,java.util.function.LongSupplier nanoTime){
            if(scanMillis<25||scanMillis>60_000)throw new IllegalArgumentException("一键创作扫描间隔须在25至60000毫秒之间");
            this.scanMillis=scanMillis;
            this.nanoTime=java.util.Objects.requireNonNull(nanoTime);
            if(workers<1||workers>16)throw new IllegalArgumentException("一键创作线程数须在1到16之间");this.workers=workers;this.service=service;
            pool=new ScheduledThreadPoolExecutor(workers,r->{var t=new Thread(r,"quick-creation");t.setDaemon(true);return t;});
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);pool.setRemoveOnCancelPolicy(true);
        }
        synchronized void start() {
            if (started || closed) return;
            started = true;
            for (int i = 0; i < workers; i++) pool.scheduleWithFixedDelay(this::scan, 0, scanMillis, TimeUnit.MILLISECONDS);
        }
        private void scan() {
            if (drain()) requestWake();
        }
        /** Bounds apply between complete lease-protected calls; a running call is never preempted. */
        boolean drain() {
            long begin=nanoTime.getAsLong();
            try {
                for (int i=0;i<DRAIN_LIMIT && !closed && !pool.isShutdown();i++) {
                    if (!service.runOnce()) return false;
                    if (nanoTime.getAsLong()-begin>=DRAIN_NANOS) return true;
                }
                return !closed && !pool.isShutdown();
            }
            catch (RuntimeException e) {
                System.getLogger(QuickRunner.class.getName()).log(System.Logger.Level.WARNING, "Quick scan interrupted: {0}", e.getClass().getSimpleName());
                return false;
            }
        }
        @Override public String topic() { return com.qingfeng.music.events.WorkflowEvents.Stage.QUICK.topic; }
        @Override public synchronized void handle(com.qingfeng.music.events.DurableEvents.Event event) {
            requestWake();
        }
        private synchronized void requestWake() {
            if (!started || closed || pool.isShutdown()) return;
            wakeRequested=true;
            enqueueWake();
        }
        /** At most one extra drain is queued/running on the existing bounded-size worker pool. */
        private void enqueueWake() {
            if (wakePending || closed || pool.isShutdown()) return;
            wakePending=true;
            try {
                pool.execute(() -> {
                    synchronized (QuickRunner.this) { wakeRequested=false; }
                    boolean more=false;
                    try {
                        more=drain();
                    } finally {
                        synchronized (QuickRunner.this) {
                            wakePending=false;
                            // Preserve events received during the last call, even if that call found no work.
                            if (!closed && (more || wakeRequested)) enqueueWake();
                        }
                    }
                });
            } catch (RejectedExecutionException stopping) {
                wakePending=false;
                if (!pool.isShutdown()) throw stopping;
            }
        }
        public void close(){
            synchronized(this){closed=true;wakeRequested=false;pool.shutdown();}
            try{if(!pool.awaitTermination(5,TimeUnit.SECONDS))pool.shutdownNow();}
            catch(InterruptedException e){pool.shutdownNow();Thread.currentThread().interrupt();}
        }
    }
}
