package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.*;
import com.qingfeng.music.generation.application.port.*;
import com.qingfeng.music.infrastructure.persistence.generation.*;
import com.qingfeng.music.infrastructure.storage.AllowlistedAudioDownloader;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"}) @Import(PrimarySchedulingConfiguration.class)
public class ExecutionConfiguration {
    @Bean ExecutionRepository executionRepository(ExecutionMapper mapper, org.springframework.jdbc.core.JdbcTemplate jdbc,
            org.springframework.transaction.PlatformTransactionManager manager, com.qingfeng.music.credits.CreditsLedger credits,
            MusicProvider provider, com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance,
            Optional<com.qingfeng.music.events.WorkflowEvents> events,
            com.qingfeng.music.infrastructure.persistence.usage.JdbcUsageBudget budget,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.infrastructure.persistence.cover.JdbcAutomaticCoverJobs> coverJobs,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.lyrics.LyricsPreparation> lyrics,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.summit.SummitRewards> summitRewards,
            org.springframework.beans.factory.ObjectProvider<com.qingfeng.music.server.summit.SummitCertificates> summitCertificates,
            org.springframework.core.env.Environment env,
            @Value("${qingfeng.providers.kie.music.extra-accounts:}") String extraAccounts){
        var repository = new MyBatisExecutionRepository(mapper).shareVocalAccountLimits(!extraAccounts.isBlank())
                .withFirstDispatch(MusicAccounts.of(provider).firstDispatch())
                .withCredits(jdbc,new org.springframework.transaction.support.TransactionTemplate(manager),credits)
                .withLyricFreeAllowance(lyricFreeAllowance).withPermitReset(budget::resetMusicPermits).withWorkflowEvents(events.orElse(com.qingfeng.music.events.WorkflowEvents.NONE));
        boolean limited=env.getProperty("qingfeng.singer.limited",Boolean.class,false);
        if (!limited) coverJobs.ifAvailable(jobs -> repository.withAutomaticCover(jobs::enqueue));
        repository.withCompletedMusic(task -> {
            if (summitCertificates.getObject().issueForFirstSong(task)) summitRewards.getObject().musicCompleted(task);
        });
        if(!limited && env.getProperty("qingfeng.lyrics.preparation.enabled",Boolean.class,false)
                &&env.getProperty("qingfeng.lyrics.preparation.scheduler-enabled",Boolean.class,false)
                &&env.getProperty("qingfeng.lyrics.timing.enabled",Boolean.class,true)
                &&!env.matchesProfiles("sg-reader"))
            repository.withArchivedLyrics(task->lyrics.getObject().enqueueTask(task));
        return repository;
    }
    @Bean io.micrometer.core.instrument.binder.MeterBinder generationCapacityMetrics(
            ExecutionMapper mapper, MusicProvider provider,
            @Value("${qingfeng.providers.kie.music.extra-accounts:}") String extraAccounts) {
        var accounts = MusicAccounts.of(provider);
        var queues = new ArrayList<>(accounts.queues());
        boolean firstDispatch = accounts.firstDispatch() != null;
        var strictQueues = new ArrayList<>(queues);
        if (firstDispatch) {
            queues.stream().filter(MusicAccounts::isSuno).map(MusicAccounts::vocalQueue).forEach(strictQueues::add);
            queues.add(MusicAccounts.UNASSIGNED);
        }
        return registry -> {
            queues.stream().filter(queue -> MusicAccounts.isSuno(queue) && queue.equals(MusicAccounts.musicQueue(queue)))
                    .forEach(queue -> io.micrometer.core.instrument.Gauge.<ExecutionMapper>builder(
                            "qingfeng.generation.kie.account.occupied", mapper, value -> {
                                var now = Instant.now();
                                if (!firstDispatch && extraAccounts.isBlank()) return value.inFlight(queue, now);
                                return value.accountLoad(List.of(queue, MusicAccounts.vocalQueue(queue)), now)
                                        .stream().mapToInt(ExecutionMapper.AccountLoad::occupied).sum();
                            }).tag("account", queue).register(registry));
            io.micrometer.core.instrument.Gauge.<ExecutionMapper>builder("qingfeng.generation.inflight", mapper,
                    value -> {
                        var now=Instant.now();
                        if (firstDispatch) return value.accountLoad(strictQueues,now).stream()
                                .mapToInt(ExecutionMapper.AccountLoad::occupied).sum();
                        return queues.stream().mapToInt(queue -> value.inFlight(queue,now)).sum();
                    }).register(registry);
            if (firstDispatch) {
                io.micrometer.core.instrument.Gauge.builder("qingfeng.generation.waiting.assignment",mapper,
                        ExecutionMapper::unassignedWaiting).register(registry);
                io.micrometer.core.instrument.Gauge.builder("qingfeng.generation.inflight.uncertain",mapper,
                        value -> value.accountLoad(strictQueues,Instant.now()).stream()
                                .mapToInt(ExecutionMapper.AccountLoad::uncertain).sum()).register(registry);
            }
            io.micrometer.core.instrument.Gauge.<ExecutionMapper>builder("qingfeng.generation.oldest.ready.seconds", mapper, value -> {
                Instant now = Instant.now();
                Instant oldest = queues.stream().map(queue -> value.oldestReadySubmission(queue,now))
                    .filter(Objects::nonNull).min(java.util.Comparator.naturalOrder()).orElse(null);
                return oldest == null ? 0 : Duration.between(oldest, now).toMillis() / 1000.0;
            }).register(registry);
        };
    }
    @Bean AudioDownloader audioDownloader(@Value("${qingfeng.generation.audio-hosts:}") String hosts,
            @Value("${qingfeng.generation.audio-range-bytes:0}") int rangeBytes,
            ProviderAudioUrls audioUrls, JdbcAudioCandidates candidates) {
        var approved = Arrays.stream(hosts.split(",")).map(String::trim).map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        return new AllowlistedAudioDownloader(approved, audioUrls, rangeBytes).withRecordedSources(candidates::matchesRecordedUrl);
    }
    @Bean JdbcAudioCandidates audioCandidates(org.springframework.jdbc.core.JdbcTemplate jdbc){return new JdbcAudioCandidates(jdbc);}
    @Bean GenerationWorker generationWorker(ExecutionRepository repository, MusicProvider provider,
            AudioDownloader downloader, GeneratedAudioArchive archive, SectionEditRepository edits,
            com.qingfeng.music.settings.MusicSettings settings, AudioCandidates candidates, AudioReferenceClips audioReferences,
            @Value("${qingfeng.generation.review-after-minutes:30}") long reviewMinutes,
            @Value("${qingfeng.generation.max-query-failures:6}") int queryFailures,
            @Value("${qingfeng.generation.max-in-flight:100}") int maxInFlight,
            @Value("${qingfeng.generation.ace-max-in-flight:-1}") int aceMaxInFlight,
            @Value("${qingfeng.generation.poll-seconds:10}") long pollSeconds,
            @Value("${qingfeng.generation.archive-prefetch-workers:1}") int prefetchWorkers,
            @Value("${qingfeng.media.staging-directory:./data/staging}") String stagingDirectory) throws java.io.IOException {
        var worker = new GenerationWorker(repository, provider, downloader, archive, Clock.systemUTC(), Duration.ofMinutes(2), 5)
                .withSectionEdits(edits).withSettings(settings).withCandidates(candidates).withAudioReferences(audioReferences)
                .withRecoveryPolicy(Duration.ofMinutes(reviewMinutes), queryFailures).withConcurrencyLimit(maxInFlight)
                .withAceConcurrencyLimit(aceMaxInFlight)
                .withPollingInterval(Duration.ofSeconds(pollSeconds));
        if (prefetchWorkers != 0)
            worker.withArchiveReadAhead(new ArchiveReadAhead(java.nio.file.Path.of(stagingDirectory), prefetchWorkers));
        return worker;
    }
    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name={"qingfeng.generation.enabled","qingfeng.generation.scheduler-enabled"},havingValue="true")
    GenerationDispatcher generationRunner(GenerationWorker worker,
            @Value("${qingfeng.generation.scan-ms:500}")long scanMillis,
            @Value("${qingfeng.generation.submit-workers:2}")int submitWorkers,
            @Value("${qingfeng.generation.query-workers:4}")int queryWorkers,
            @Value("${qingfeng.generation.archive-workers:2}")int archiveWorkers){
        return new GenerationDispatcher(Duration.ofMillis(scanMillis),submitWorkers,queryWorkers,archiveWorkers,worker::runOnce,true);
    }
    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name={"qingfeng.generation.enabled","qingfeng.generation.vocal-adjustment-worker-enabled"},havingValue="true")
    GenerationDispatcher vocalAdjustmentRunner(GenerationWorker worker){
        return new GenerationDispatcher(Duration.ofSeconds(2),1,1,1,worker::runVocalAdjustment);
    }
    @Bean
    org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent> generationRunnerStartup(
            org.springframework.beans.factory.ObjectProvider<GenerationDispatcher> dispatcher){
        // 等整个应用就绪后才允许付费提交；Bean创建或其他启动检查失败时不提前处理任务。
        return event->dispatcher.orderedStream().forEach(GenerationDispatcher::start);
    }
}
