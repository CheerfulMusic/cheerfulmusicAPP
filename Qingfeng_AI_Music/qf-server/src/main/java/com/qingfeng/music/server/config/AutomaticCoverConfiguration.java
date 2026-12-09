package com.qingfeng.music.server.config;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.application.CoverImageProvider;
import com.qingfeng.music.cover.application.CoverService;
import com.qingfeng.music.cover.application.ImageResultDownloader;
import com.qingfeng.music.cover.application.CoverTitleVerifier;
import com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs;
import com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs.Job;
import com.qingfeng.music.infrastructure.provider.ArkCoverImageProvider;
import com.qingfeng.music.infrastructure.provider.ArkCoverTitleVerifier;
import com.qingfeng.music.infrastructure.storage.AllowlistedAudioDownloader;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;
import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.cover.automatic.enabled", havingValue = "true")
public class AutomaticCoverConfiguration {
    @Bean
    JdbcAutomaticCoverJobs automaticCoverJobs(JdbcTemplate jdbc, PlatformTransactionManager manager, Environment env) {
        var jobs = new JdbcAutomaticCoverJobs(jdbc, new TransactionTemplate(manager));
        if (env.getProperty("qingfeng.cover.automatic.provider-recovery",Boolean.class,false)) {
            jobs.withProviderRecovery(env.getProperty("qingfeng.cover.automatic.max-provider-attempts",Integer.class,4),
                env.getProperty("qingfeng.cover.automatic.max-in-flight",Integer.class,128));
        }
        return jobs;
    }

    private static boolean archiveOnly(Environment env) {
        return env.getProperty("qingfeng.cover.automatic.workers", Integer.class, 1)==0 &&
                env.getProperty("qingfeng.cover.automatic.archive-workers", Integer.class, 0)>0;
    }

    @Bean
    @ConditionalOnProperty(name = "qingfeng.cover.automatic.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    CoverImageProvider automaticCoverProvider(Environment env) {
        String key = env.getProperty("qingfeng.providers.byteplus.api-key", env.getProperty("BYTEPLUS_API_KEY", "")).trim();
        if (archiveOnly(env)) return null;
        String model = env.getProperty("qingfeng.cover.automatic.model", ArkCoverImageProvider.MODEL).trim();
        if (key.isBlank() || model.isBlank()) throw new IllegalStateException("自动封面需要配置国际 BytePlus API Key 和模型");
        return new ArkCoverImageProvider(key, model, env.getProperty("qingfeng.providers.byteplus.proxy-url", ""));
    }

    @Bean
    @ConditionalOnProperty(name = "qingfeng.cover.automatic.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    CoverTitleVerifier automaticCoverTitleVerifier(Environment env) {
        String key=env.getProperty("qingfeng.providers.ark.api-key",env.getProperty("ARK_API_KEY","")).trim();
        if (key.isBlank() && archiveOnly(env)) return null;
        if(key.isBlank()) throw new IllegalStateException("AI艺术字封面需要配置视觉文字核对服务");
        return new ArkCoverTitleVerifier(key,env.getProperty("qingfeng.cover.automatic.verifier-model",ArkCoverTitleVerifier.DEFAULT_MODEL));
    }

    @Bean
    @ConditionalOnProperty(name = "qingfeng.cover.automatic.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    Runner automaticCoverRunner(JdbcAutomaticCoverJobs jobs, Optional<CoverImageProvider> provider, CoverService covers,
                                Optional<CoverTitleVerifier> verifier, Environment env) {
        int daily = env.getProperty("qingfeng.cover.automatic.daily-limit", Integer.class, 100);
        if (daily < 1) throw new IllegalArgumentException("自动封面每日上限必须为正数");
        var approved = new ProviderAudioUrls();
        var downloader = new AllowlistedAudioDownloader(Set.of(), approved);
        // Only URLs stored from authenticated provider responses enter this downloader.
        var runner = new Runner(jobs, provider.orElse(null), covers, url -> {
            approved.approve(url);
            return downloader.open(url);
        }, daily, verifier.orElse(null));
        int threads = env.getProperty("qingfeng.cover.automatic.workers", Integer.class, 1);
        int rate = env.getProperty("qingfeng.cover.automatic.images-per-minute", Integer.class, 0);
        boolean defer = env.getProperty("qingfeng.cover.automatic.defer-at-daily-limit", Boolean.class, false);
        Integer archives = env.getProperty("qingfeng.cover.automatic.archive-workers", Integer.class);
        return archives == null ? runner.withScheduling(threads, rate, defer)
                : runner.withStageScheduling(threads, archives, rate, defer);
    }

    static final class Runner implements AutoCloseable {
        private final JdbcAutomaticCoverJobs jobs;
        private final CoverImageProvider provider;
        private final CoverService covers;
        private final ImageResultDownloader downloader;
        private final int dailyLimit;
        private final CoverTitleVerifier verifier;
        private final AutomaticCoverPrompt prompts = new AutomaticCoverPrompt();

        Runner(JdbcAutomaticCoverJobs jobs, CoverImageProvider provider, CoverService covers,
               ImageResultDownloader downloader, int dailyLimit, CoverTitleVerifier verifier) {
            this.jobs = jobs;
            this.provider = provider;
            this.covers = covers;
            this.downloader = downloader;
            this.dailyLimit = dailyLimit;
            this.verifier = verifier;
        }

        private java.util.concurrent.ExecutorService workers;
        private java.util.concurrent.Semaphore slots;
        private int parallelism=1,imagesPerMinute;
        private boolean deferAtDailyLimit,closed;

        Runner withScheduling(int threads,int minuteLimit,boolean defer) {
            if(threads<1 || threads>256 || minuteLimit<0)throw new IllegalArgumentException("自动封面并发或每分钟预算无效");
            parallelism=threads;
            imagesPerMinute=minuteLimit;
            deferAtDailyLimit=defer;
            if(threads>1){
                slots=new java.util.concurrent.Semaphore(threads);
                workers=java.util.concurrent.Executors.newFixedThreadPool(threads);
            }
            return this;
        }

        private StagePool submissions, archives;
        private long nextMaintenance;
        private boolean splitStages;

        Runner withStageScheduling(int submitThreads, int archiveThreads, int minuteLimit, boolean defer) {
            if (submitThreads<0 || submitThreads>256 || archiveThreads<0 || archiveThreads>256
                    || submitThreads+archiveThreads==0 || minuteLimit<0)
                throw new IllegalArgumentException("Invalid automatic cover stage capacity");
            splitStages=true;
            if (submitThreads>0) submissions = new StagePool(submitThreads, "submit",
                    this::reconcileIfDue, () -> jobs.claimSubmission(dailyLimit, minuteLimit, defer, Instant.now()), this::process);
            if (archiveThreads>0) archives = new StagePool(archiveThreads, "archive",
                    () -> {}, () -> jobs.claimArchive(verifier != null), this::archive);
            return this;
        }

        private void reconcileIfDue() {
            long now=System.currentTimeMillis();
            if (now>=nextMaintenance) {
                jobs.reconcileSubmissions();
                nextMaintenance=now+5000;
            }
        }

        @Override public synchronized void close(){
            closed=true;
            if(workers!=null)workers.shutdown();
            if(submissions!=null)submissions.close();
            if(archives!=null)archives.close();
            long deadline=System.nanoTime()+java.time.Duration.ofSeconds(25).toNanos();
            if(submissions!=null)submissions.awaitStop(deadline);
            if(archives!=null)archives.awaitStop(deadline);
        }

        @Scheduled(fixedDelayString = "${qingfeng.cover.automatic.scan-ms:3000}")
        synchronized void run() {
            if(closed)return;
            if (splitStages) {
                if (archives!=null) archives.wake();
                if (submissions!=null) submissions.wake();
                return;
            }
            try {
                if(workers==null){
                    jobs.claim(dailyLimit,imagesPerMinute,deferAtDailyLimit,Instant.now()).ifPresent(this::process);
                    return;
                }
                for(int i=0;i<parallelism && slots.tryAcquire();i++){
                    boolean dispatched=false;
                    try {
                        var job=jobs.claim(dailyLimit,imagesPerMinute,deferAtDailyLimit,Instant.now());
                        if(job.isEmpty()) return;
                        workers.execute(()->{
                            try { process(job.get()); }
                            catch(RuntimeException failure){LoggerFactory.getLogger(Runner.class).warn("自动封面执行异常，类型={}",failure.getClass().getSimpleName());}
                            finally { slots.release(); }
                        });
                        dispatched=true;
                    } finally { if(!dispatched) slots.release(); }
                }
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(Runner.class).warn("自动封面处理异常，类型={}", failure.getClass().getSimpleName());
            }
        }

        private void process(Job job) {
            if ("COVER_QUEUED".equals(job.state())) submit(job);
            else if ("COVER_REPAIR".equals(job.state())) repair(job);
            else archive(job);
        }

        private void submit(Job job) {
            String url;
            try {
                url = provider.generate(prompts.create(job.id(), job.title(), job.lyrics(), job.story(), job.style()));
            } catch (CoverImageProvider.Rejected rejection) {
                if (!jobs.retryRejected(job,rejection)) jobs.rejected(job, "PROVIDER_HTTP_" + rejection.status());
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                jobs.unknown(job);
                return;
            } catch (IOException | RuntimeException failure) {
                jobs.unknown(job);
                return;
            }
            jobs.accepted(job, url);
        }

        private void archive(Job job) {
            String cover;
            byte[] image = null;
            boolean artwork = JdbcAutomaticCoverJobs.ART_SAVING.equals(job.state());
            try {
                String candidate = candidateKey(job);
                cover = covers.archiveGenerated(job.owner(), job.work(), candidate, job.id(), job.token(),
                        () -> downloader.open(job.url())).id();
                // Only old title-bearing results still need a visual title check.
                if (!artwork) {
                    try (var input = covers.open(job.owner(), job.work(), cover).source().open()) {
                        image = input.readNBytes(5 * 1024 * 1024 + 1);
                    }
                    if (image.length > 5 * 1024 * 1024) {
                        throw new DomainException("INVALID_COVER_IMAGE", "封面图片超过大小限制");
                    }
                }
            } catch (DomainException failure) {
                if ("COVER_ARCHIVE_LEASE_LOST".equals(failure.code())) return;
                jobs.archiveFailed(job, Set.of("INVALID_COVER_IMAGE","INVALID_COVER_TITLE","COVER_FONT_UNAVAILABLE").contains(failure.code()));
                return;
            } catch (IOException | RuntimeException failure) {
                jobs.archiveFailed(job, false);
                return;
            }
            String review = covers.reviewStatus(job.work(), cover);
            if (!"APPROVED".equals(review)) {
                if ("REJECTED".equals(review) || "SUPERSEDED".equals(review)) jobs.archiveFailed(job, true);
                else jobs.awaitImageReview(job);
                return;
            }
            if (artwork) {
                jobs.finish(job, cover);
                return;
            }
            try {
                if (!verifier.matches(image,job.title())) {
                    if ("COVER_SAVING".equals(job.state())) jobs.repair(job);
                    else jobs.titleFailed(job);
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();jobs.verificationFailed(job);return;
            } catch (IOException | RuntimeException failure) {
                jobs.verificationFailed(job);return;
            }
            jobs.finish(job, cover);
        }

        private String candidateKey(Job job) {
            return "COVER_RESAVE".equals(job.state())
                    ? java.util.UUID.nameUUIDFromBytes((job.id()+":repair").getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString()
                    : job.id();
        }

        private byte[] download(String url) throws IOException {
            try (var input=downloader.open(url)) {
                var bytes=input.readNBytes(5*1024*1024+1);
                if (bytes.length>5*1024*1024) throw new DomainException("INVALID_COVER_IMAGE","封面图片超过大小限制");
                return bytes;
            }
        }

        private void repair(Job job) {
            String url;
            try {
                byte[] image;
                var original=covers.generated(job.work(),job.id());
                if(original.isPresent()) {
                    try(var input=covers.open(job.owner(),job.work(),original.get().id()).source().open()) {
                        image=input.readNBytes(5*1024*1024+1);
                    }
                } else image=download(job.url()); // Compatibility with jobs created before candidates were persisted.
                String title=new tools.jackson.databind.ObjectMapper().writeValueAsString(job.title());
                url=provider.edit(image,"精确修正这张唱片封面的主标题，歌名完整准确为"+title+"。"
                        +"保留原有艺术字风格、颜色与清晰的阅读顺序，删除主标题中多余的文字、符号和分隔斜线。"
                        +"可以自然换行，保持人物、场景、色调与构图协调，标题完整、醒目并保留安全边距。");
            } catch (CoverImageProvider.Rejected rejected) {
                if (!jobs.retryRejected(job,rejected)) jobs.repairRejected(job);
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();jobs.unknown(job);return;
            } catch (IOException | RuntimeException failure) {
                jobs.unknown(job);return;
            }
            jobs.repaired(job,url);
        }
    }

    /** One bounded claiming loop per stage. No lease is taken before an execution slot is free. */
    private static final class StagePool implements AutoCloseable {
        private final ExecutorService coordinator;
        private final ExecutorService workers;
        private final Semaphore slots;
        private final AtomicBoolean scanning = new AtomicBoolean();
        private final Runnable beforeScan;
        private final Supplier<Optional<Job>> claim;
        private final Consumer<Job> process;
        private volatile boolean closed;

        StagePool(int threads, String stage, Runnable beforeScan, Supplier<Optional<Job>> claim, Consumer<Job> process) {
            this.beforeScan=beforeScan;
            this.claim=claim;
            this.process=process;
            slots = new Semaphore(threads);
            coordinator = Executors.newSingleThreadExecutor(task -> new Thread(task, "cover-"+stage+"-claim"));
            var ids = new java.util.concurrent.atomic.AtomicInteger();
            workers = Executors.newFixedThreadPool(threads, task -> new Thread(task, "cover-"+stage+"-"+ids.incrementAndGet()));
        }

        synchronized void wake() {
            if (closed || !scanning.compareAndSet(false, true)) return;
            coordinator.execute(() -> {
                try {
                    beforeScan.run();
                    int available=slots.availablePermits();
                    for (int i=0; !closed && i<available && slots.tryAcquire(); i++) {
                        boolean dispatched=false;
                        try {
                            var job=claim.get();
                            if (job.isEmpty()) break;
                            workers.execute(() -> {
                                try { process.accept(job.get()); }
                                catch (RuntimeException e) { failure(e); }
                                finally { slots.release(); }
                            });
                            dispatched=true;
                        } finally {
                            if (!dispatched) slots.release();
                        }
                    }
                } catch (RuntimeException e) { failure(e); }
                finally { scanning.set(false); }
            });
        }

        private static void failure(RuntimeException error) {
            LoggerFactory.getLogger(StagePool.class).warn("自动封面调度异常，类型={}",error.getClass().getSimpleName());
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed=true;
            coordinator.execute(workers::shutdown);
            coordinator.shutdown();
        }

        void awaitStop(long deadline) {
            try {
                for (var pool : java.util.List.of(coordinator, workers)) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0 || !pool.awaitTermination(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)) return;
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

}
