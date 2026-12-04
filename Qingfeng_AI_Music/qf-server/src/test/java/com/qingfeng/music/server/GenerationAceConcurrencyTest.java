package com.qingfeng.music.server;

import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.generation.application.AudioReferenceClips;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.ExecutionRepository.Phase;
import com.qingfeng.music.generation.application.GenerationWorker;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.generation.application.ResilientMusicProvider;
import com.qingfeng.music.generation.application.SectionEditRepository;
import com.qingfeng.music.generation.application.port.AudioDownloader;
import com.qingfeng.music.generation.application.port.GeneratedAudioArchive;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.infrastructure.persistence.generation.JdbcAudioCandidates;
import com.qingfeng.music.server.config.ExecutionConfiguration;
import com.qingfeng.music.settings.MusicSettings;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.ContextAnnotationAutowireCandidateResolver;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GenerationAceConcurrencyTest {
    private static final String ACE = MusicAccounts.ACE;
    private static final String KIE = "kie-suno";
    private static final String VOCAL = "kie-suno-vocal-adjustment";
    private static final Instant NOW = Instant.parse("2026-01-02T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration LEASE = Duration.ofMinutes(2);

    private final ExecutionRepository repository = mock(ExecutionRepository.class);
    private final GeneratedAudioArchive archive = mock(GeneratedAudioArchive.class);
    private final MusicProvider aceDelegate = provider(ACE);
    private final ResilientMusicProvider ace = new ResilientMusicProvider(aceDelegate, CLOCK);

    @Test void defaultAndExplicitFallbackKeepTheExistingSplit() {
        try (var worker = worker(101)) {
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runVocalAdjustment(Phase.SUBMIT));
            worker.withAceConcurrencyLimit(140).withAceConcurrencyLimit(-1);
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runVocalAdjustment(Phase.SUBMIT));
        }
        verify(repository, times(2)).claim(eq(ACE), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.SUBMIT), eq(51));
        verify(repository, times(2)).claim(eq(KIE), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.SUBMIT), eq(50));
        verify(repository, times(2)).claim(eq(VOCAL), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.SUBMIT), eq(101));
    }

    @Test void aPositiveOverrideDoesNotResizeKieOrVocalSlots() {
        try (var worker = worker(100).withAceConcurrencyLimit(140)) {
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runVocalAdjustment(Phase.SUBMIT));
        }
        claimed(ACE, Phase.SUBMIT, 140);
        claimed(KIE, Phase.SUBMIT, 50);
        claimed(VOCAL, Phase.SUBMIT, 100);
    }

    @Test void globalPauseWinsOverAnAceOverrideAndKeepsRecovery() {
        try (var worker = worker(0).withAceConcurrencyLimit(140)) {
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runOnce());
            assertFalse(worker.runVocalAdjustment(Phase.SUBMIT));
            assertAceRecovery(worker);
        }
        claimed(ACE, Phase.SUBMIT, 0);
        claimed(ACE, Phase.ANY, 0);
        claimed(KIE, Phase.SUBMIT, 0);
        claimed(VOCAL, Phase.SUBMIT, 0);
    }

    @Test void acePauseKeepsKieSubmissionsAndAceRecovery() {
        try (var worker = worker(100).withAceConcurrencyLimit(0)) {
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runOnce());
            assertAceRecovery(worker);
        }
        claimed(ACE, Phase.SUBMIT, 0);
        claimed(ACE, Phase.ANY, 0);
        claimed(KIE, Phase.SUBMIT, 50);
        verify(aceDelegate, never()).submit(any(), anyString());
    }

    @Test void localAceCooldownStillBlocksSubmissionAndAllowsRecovery() {
        var request = new MusicProvider.Request("Title", "Lyrics", "Style");
        when(aceDelegate.submit(any(), anyString()))
            .thenThrow(new MusicProvider.Rejected("PROVIDER_RATE_LIMITED"));
        assertThrows(MusicProvider.Rejected.class, () -> ace.submit(request, "opening-call"));
        when(repository.claim(eq(ACE), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.SUBMIT), eq(140)))
            .thenReturn(execution("queued", GenerationStatus.QUEUED));
        when(repository.startSubmission("queued", "lease-queued", NOW)).thenReturn(true);

        try (var worker = worker(100).withAceConcurrencyLimit(140)) {
            assertTrue(worker.runOnce(Phase.SUBMIT));
            assertAceRecovery(worker);
        }
        verify(repository).deferUnaccepted("queued", "lease-queued", "PROVIDER_COOLDOWN", NOW, NOW.plusSeconds(60));
        verify(aceDelegate, times(1)).submit(any(), anyString());
    }

    @Test void pooledAceCooldownWinsOverTheOverrideForSubmitAndAny() {
        try (var worker = new GenerationWorker(repository, accounts(Set.of(ACE)), mock(AudioDownloader.class),
            archive, CLOCK, LEASE, 2).withConcurrencyLimit(100).withAceConcurrencyLimit(140)) {
            assertFalse(worker.runOnce(Phase.SUBMIT));
            assertFalse(worker.runOnce());
            assertAceRecovery(worker);
        }
        verify(repository, never()).claim(eq(ACE), anyString(), any(), any(), eq(Phase.SUBMIT), anyInt());
        claimed(ACE, Phase.ANY, 0);
        claimed(KIE, Phase.SUBMIT, 50);
        claimed(KIE, Phase.ANY, 50);
    }

    @Test void productionFactoryBindsTheDefaultAndPositiveOverride() {
        try (var defaultWorker = workerFromProductionFactory(new MockEnvironment());
             var configuredWorker = workerFromProductionFactory(new MockEnvironment()
                 .withProperty("qingfeng.generation.ace-max-in-flight", "140"))) {
            assertFalse(defaultWorker.runOnce(Phase.SUBMIT));
            assertFalse(configuredWorker.runOnce(Phase.SUBMIT));
        }
        verify(repository).claim(eq(ACE), anyString(), any(), any(), eq(Phase.SUBMIT), eq(50));
        verify(repository).claim(eq(ACE), anyString(), any(), any(), eq(Phase.SUBMIT), eq(140));
        verify(repository, times(2)).claim(eq(KIE), anyString(), any(), any(), eq(Phase.SUBMIT), eq(50));
    }

    @Test void productionFactoryRejectsAnInvalidNegativeOverride() {
        var invalid = new MockEnvironment().withProperty("qingfeng.generation.ace-max-in-flight", "-2");
        var failure = assertThrows(BeanCreationException.class, () -> workerFromProductionFactory(invalid));
        assertInstanceOf(IllegalArgumentException.class, failure.getMostSpecificCause());
    }

    @Test void aValueBelowTheFallbackSentinelIsRejected() {
        try (var worker = worker(100)) {
            assertThrows(IllegalArgumentException.class, () -> worker.withAceConcurrencyLimit(-2));
        }
    }

    private GenerationWorker worker(int globalLimit) {
        return new GenerationWorker(repository, accounts(Set.of()), mock(AudioDownloader.class), archive, CLOCK, LEASE, 2)
            .withConcurrencyLimit(globalLimit);
    }

    private MusicProvider accounts(Set<String> cooling) {
        return ace.withAccounts(new MusicAccounts(ace, Map.of(KIE, provider(KIE)), Set.of(), () -> cooling));
    }

    private GenerationWorker workerFromProductionFactory(MockEnvironment environment) {
        environment.setProperty("qingfeng.generation.archive-prefetch-workers", "0");
        var factory = new DefaultListableBeanFactory();
        factory.setAutowireCandidateResolver(new ContextAnnotationAutowireCandidateResolver());
        factory.addEmbeddedValueResolver(environment::resolveRequiredPlaceholders);
        factory.registerSingleton("executionConfiguration", new ExecutionConfiguration());
        factory.registerSingleton("repository", repository);
        factory.registerSingleton("provider", accounts(Set.of()));
        factory.registerSingleton("downloader", mock(AudioDownloader.class));
        factory.registerSingleton("archive", archive);
        factory.registerSingleton("edits", mock(SectionEditRepository.class));
        factory.registerSingleton("settings", mock(MusicSettings.class));
        factory.registerSingleton("candidates", mock(JdbcAudioCandidates.class));
        factory.registerSingleton("references", AudioReferenceClips.NONE);

        var worker = new RootBeanDefinition(GenerationWorker.class);
        worker.setFactoryBeanName("executionConfiguration");
        worker.setFactoryMethodName("generationWorker");
        worker.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
        factory.registerBeanDefinition("generationWorker", worker);
        return factory.getBean("generationWorker", GenerationWorker.class);
    }

    private static MusicProvider provider(String name) {
        var provider = mock(MusicProvider.class);
        when(provider.name()).thenReturn(name);
        when(provider.isConfigured()).thenReturn(true);
        return provider;
    }

    private static Optional<ExecutionRepository.Execution> execution(String id, GenerationStatus status) {
        var task = new GenerationApi.Task(id, "work", "revision", 1, "request-" + id,
            "Title", "Lyrics", "Style", ACE, status, NOW);
        String upstream = status == GenerationStatus.QUEUED ? null : "provider-" + id;
        return Optional.of(new ExecutionRepository.Execution(task, upstream, null, 0, 0, 0, "lease-" + id));
    }

    private void claimed(String provider, Phase phase, int slots) {
        verify(repository).claim(eq(provider), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(phase), eq(slots));
    }

    private void assertAceRecovery(GenerationWorker worker) {
        when(repository.claim(eq(ACE), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.QUERY), anyInt()))
            .thenReturn(execution("query", GenerationStatus.RUNNING));
        when(repository.beginQuery(any(),eq(NOW),any(),anyInt())).thenReturn(new ExecutionRepository.QueryAttempt("query",NOW.plusSeconds(1800)));
        when(aceDelegate.query("provider-query"))
            .thenReturn(new MusicProvider.Result("provider-query", GenerationStatus.RUNNING, null));
        when(repository.claim(eq(ACE), anyString(), eq(NOW), eq(NOW.plus(LEASE)), eq(Phase.ARCHIVE), anyInt()))
            .thenReturn(execution("archive", GenerationStatus.SAVING));
        when(archive.existingCandidate("archive", "primary")).thenReturn(Optional.of("recorded-asset"));

        assertTrue(worker.runOnce(Phase.QUERY));
        assertTrue(worker.runOnce(Phase.ARCHIVE));
        verify(aceDelegate).query("provider-query");
        verify(repository).succeeded("archive", "lease-archive", "recorded-asset", NOW);
    }
}
