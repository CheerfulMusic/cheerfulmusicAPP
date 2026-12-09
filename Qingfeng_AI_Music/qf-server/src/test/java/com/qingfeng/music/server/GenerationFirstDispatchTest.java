package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.api.GenerationApi.Task;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.GenerationService;
import com.qingfeng.music.generation.application.GenerationWorker;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.generation.application.ResilientMusicProvider;
import com.qingfeng.music.generation.application.TaskRepository;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.settings.MusicSettings;
import com.qingfeng.music.usage.UsageBudget;
import com.qingfeng.music.work.api.WorkApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GenerationFirstDispatchTest {
    private static final Instant NOW = Instant.parse("2026-12-04T01:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private final MusicProvider kie = provider("kie-suno");
    private final MusicProvider second = provider("kie-suno:b");
    private final MusicProvider third = provider("kie-suno:c");
    private final MusicProvider ace = provider(MusicAccounts.ACE);
    private final WorkApi works = mock(WorkApi.class);
    private final LyricsApi lyrics = mock(LyricsApi.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final ExecutionRepository execution = mock(ExecutionRepository.class);
    private final UsageBudget budget = mock(UsageBudget.class);

    @Test void enqueueValidatesBothProvidersWithTheSameFrozenInputAndReplayUsesOriginalTask() {
        var service = service(true);
        var key = UUID.randomUUID().toString();
        var preferences = new MusicSettings.Preferences(1,"recipe",Map.of(),"AUTO","","");
        var arrangement = new MusicSettings.Direction(preferences,"cinematic","no backing vocals","zh","en",1);
        when(tasks.insertOrRead(any())).thenAnswer(call -> call.getArgument(0));
        var queued = service.submitArrangement("owner","work","revision",key,arrangement);
        var request = new MusicProvider.Request("title","原歌词\n第二行","cinematic","AUTO","no backing vocals",true);
        assertEquals(MusicAccounts.UNASSIGNED,queued.provider());
        assertEquals(GenerationStatus.QUEUED,queued.status());
        verify(kie).validate(request);
        verify(ace).validate(request);
        verify(second,never()).validate(any());
        verify(third,never()).validate(any());
        verify(budget).reserve("owner","work",key,UsageBudget.Kind.MUSIC);
        when(tasks.findRequest("work",key)).thenReturn(Optional.of(queued));
        assertEquals(queued,service.submitArrangement("owner","work","revision",key,arrangement));
        verify(tasks,times(1)).insertOrRead(queued);
        verify(ace,never()).submit(any(),anyString());
        verify(kie,never()).submit(any(),anyString());
    }

    @Test void secondEquivalentRequestReadsConcurrentCommitBeforeAttemptingAdmission() {
        var service = service(true);
        var key = UUID.randomUUID().toString();
        var original = new Task("original","work","revision",1,key,"title","lyrics","folk",MusicAccounts.UNASSIGNED,
                GenerationStatus.QUEUED,NOW);
        when(tasks.findRequest("work",key)).thenReturn(Optional.empty(),Optional.of(original));
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","fixture")).when(kie).checkAdmission();
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","fixture")).when(second).checkAdmission();
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","fixture")).when(third).checkAdmission();
        assertEquals(original,service.submit("owner","work","revision",key));
        verify(tasks,never()).insertOrRead(any());
        verify(kie,never()).validate(any());
    }

    @Test void allKieAccountsCoolingStillAllowANewRequestWhenAceIsReady() {
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","offline")).when(kie).checkAdmission();
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","offline")).when(second).checkAdmission();
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","offline")).when(third).checkAdmission();
        when(tasks.insertOrRead(any())).thenAnswer(call->call.getArgument(0));
        assertEquals(MusicAccounts.UNASSIGNED,service(true).submit("owner","work","revision",UUID.randomUUID().toString()).provider());
        doThrow(new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","offline")).when(ace).checkAdmission();
        assertThrows(DomainException.class,()->service(true).submit("owner","work","revision",UUID.randomUUID().toString()));
    }

    @Test void incompatibleAceInputIsRejectedBeforeEnqueue() {
        var service = service(true);
        doThrow(new DomainException("PROVIDER_INPUT_REJECTED","fixture")).when(ace).validate(any());
        var error = assertThrows(DomainException.class,
                () -> service.submit("owner","work","revision",UUID.randomUUID().toString()));
        assertEquals("PROVIDER_INPUT_REJECTED",error.code());
        verify(tasks,never()).insertOrRead(any());
    }

    @Test void workerCanDrainAnExistingUnassignedTaskWithIntakeDisabled() {
        var primary = primary(false);
        var task = new Task("task","work","revision",1,"request","title","lyrics","folk","kie-suno:b",
                GenerationStatus.QUEUED,NOW);
        var token = "lease";
        when(execution.claimUnassigned(anySet(),anyString(),eq(NOW),eq(NOW.plusSeconds(120))))
                .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,0,0,0,token)));
        when(execution.startSubmission("task",token,NOW)).thenReturn(true);
        when(second.submit(any(),eq("task"))).thenReturn(new MusicProvider.Submission("external"));
        try (var worker = new GenerationWorker(execution,primary,null,null,CLOCK,Duration.ofSeconds(120),1)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
        }
        verify(second).submit(any(),eq("task"));
        verify(execution).accepted("task","external",NOW,NOW.plusSeconds(10));
        verify(execution).release("task",token);
        verify(ace,never()).submit(any(),anyString());

        var service = service(false);
        assertThrows(DomainException.class, () -> service.submit("owner","work","revision",UUID.randomUUID().toString()));
        verify(tasks,never()).insertOrRead(any());
    }

    @Test void aProvenUnsentConnectionFailureQueuesTheSameTaskForBoundedAceFallback() {
        var task=new Task("task","work","revision",1,"request","title","lyrics","folk","kie-suno:b",GenerationStatus.QUEUED,NOW);
        when(execution.claimUnassigned(anySet(),anyString(),any(),any()))
            .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,0,0,0,"lease")));
        when(execution.startSubmission("task","lease",NOW)).thenReturn(true);
        when(execution.attempt("task","SUBMIT",NOW)).thenReturn("attempt");
        when(second.submit(any(),eq("task"))).thenThrow(new MusicProvider.NotSubmitted("PROVIDER_CONNECT_FAILED"));
        when(execution.fallbackUnaccepted("task","lease","attempt",NOW)).thenReturn(true);
        try(var worker=new GenerationWorker(execution,primary(true),null,null,CLOCK,Duration.ofMinutes(2),1)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
        }
        var order=inOrder(execution);
        order.verify(execution).finishAttempt("attempt","NOT_SENT","PROVIDER_CONNECT_FAILED",NOW);
        order.verify(execution).fallbackUnaccepted("task","lease","attempt",NOW);
        verify(execution,never()).failed(anyString(),anyString(),anyString(),any());
        verify(execution,never()).deferUnaccepted(anyString(),anyString(),anyString(),any(),any());
        verify(ace,never()).submit(any(),anyString()); // The next normal claim enforces the ACE cap.
    }

    @ParameterizedTest @ValueSource(strings={"PROVIDER_AUTH_FAILED","PROVIDER_BALANCE_LOW","PROVIDER_ENDPOINT_UNAVAILABLE","PROVIDER_RATE_LIMITED"})
    void explicitAvailabilityRejectionIsJournaledBeforeRerouting(String code) {
        prepareFailure(new MusicProvider.Rejected(code));
        runFailure();
        var order=inOrder(execution);
        order.verify(execution).finishAttempt("attempt","REJECTED",code,NOW);
        order.verify(execution).fallbackUnaccepted("task","lease","attempt",NOW);
        verify(execution,never()).deferUnaccepted(anyString(),anyString(),anyString(),any(),any());
        verify(execution,never()).failed(anyString(),anyString(),anyString(),any());
        verify(ace,never()).submit(any(),anyString());
    }

    @Test void provenUnsentCooldownCanTryTheRemainingKieAccounts() {
        prepareFailure(new MusicProvider.NotSubmitted("PROVIDER_COOLDOWN"));
        runFailure();
        var order=inOrder(execution);
        order.verify(execution).finishAttempt("attempt","NOT_SENT","PROVIDER_COOLDOWN",NOW);
        order.verify(execution).fallbackUnaccepted("task","lease","attempt",NOW);
    }

    @ParameterizedTest @ValueSource(strings={"PROVIDER_INPUT_REJECTED","PROVIDER_REJECTED"})
    void rejectedInputNeverHopsAccounts(String code) {
        prepareFailure(new MusicProvider.Rejected(code));
        runFailure();
        verify(execution,never()).fallbackUnaccepted(anyString(),anyString(),anyString(),any());
    }

    @Test void localDispatchFailureDoesNotHopAccounts() {
        prepareFailure(new MusicProvider.NotSubmitted("PROVIDER_DISPATCH_UNAVAILABLE"));
        runFailure();
        verify(execution,never()).fallbackUnaccepted(anyString(),anyString(),anyString(),any());
    }

    @Test void rejectionDuringPreparationDoesNotHopAccounts() {
        prepareFailure(new MusicProvider.Rejected("PROVIDER_BALANCE_LOW"));
        doThrow(new MusicProvider.Rejected("PROVIDER_AUTH_FAILED")).when(second).validate(any());
        runFailure();
        verify(execution,never()).startSubmission(anyString(),anyString(),any());
        verify(execution,never()).fallbackUnaccepted(anyString(),anyString(),anyString(),any());
    }

    @ParameterizedTest @ValueSource(strings={"reference","edit","vocal"})
    void unsupportedRequestsKeepTheirOriginalProvider(String mode) {
        prepareFailure(new MusicProvider.Rejected("PROVIDER_BALANCE_LOW"));
        var clips=mock(com.qingfeng.music.generation.application.AudioReferenceClips.class);
        var edits=mock(com.qingfeng.music.generation.application.SectionEditRepository.class);
        var settings=mock(MusicSettings.class);
        if(mode.equals("reference")) {
            var clip=new com.qingfeng.music.generation.application.AudioReferenceClips.Clip("private-key",0.5);
            when(clips.frozen("task")).thenReturn(Optional.of(clip));
            when(clips.sign(clip)).thenReturn(java.net.URI.create("https://example.invalid/reference"));
            when(second.submitWithReference(any(),anyString(),any(),anyDouble())).thenThrow(new MusicProvider.Rejected("PROVIDER_BALANCE_LOW"));
        } else {
            var edit=new com.qingfeng.music.generation.application.SectionEditRepository.Edit("task","asset","source","audio",0,1,2,0,1,"new lyrics","hash");
            when(edits.edit("task")).thenReturn(Optional.of(edit));
            when(second.replace(any(),any(),anyString())).thenThrow(new MusicProvider.Rejected("PROVIDER_BALANCE_LOW"));
        }
        var task=new Task("task","work","revision",1,"request","title","lyrics","folk",
            mode.equals("vocal")?MusicAccounts.vocalQueue("kie-suno:b"):"kie-suno:b",GenerationStatus.QUEUED,NOW);
        if(mode.equals("vocal")) {
            var direction=mock(MusicSettings.Direction.class);
            when(direction.style()).thenReturn("folk");
            when(direction.negativeTags()).thenReturn("");
            when(direction.vocalAdjustment()).thenReturn(MusicProvider.VocalAdjustment.HIGHER);
            when(settings.frozen("work","task")).thenReturn(Optional.of(direction));
            when(execution.claim(eq(task.provider()),anyString(),any(),any(),eq(ExecutionRepository.Phase.SUBMIT),anyInt()))
                .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,0,0,0,"lease")));
        }
        try(var worker=new GenerationWorker(execution,primary(true),null,null,CLOCK,Duration.ofMinutes(2),1)
                .withAudioReferences(clips).withSectionEdits(edits).withSettings(settings)) {
            if(mode.equals("vocal")) worker.runVocalAdjustment(ExecutionRepository.Phase.SUBMIT);
            else worker.runOnce(ExecutionRepository.Phase.SUBMIT);
        }
        verify(execution,never()).fallbackUnaccepted(anyString(),anyString(),anyString(),any());
        if(mode.equals("reference")) verify(second).submitWithReference(any(),eq("task"),any(),anyDouble());
        else verify(second).replace(any(),any(),eq("task"));
        verify(ace,never()).submit(any(),anyString());
    }

    @Test void theFourthAccountCanSubmitAfterThreeRejectedAttemptsWereClearedByRerouting() {
        var task=new Task("task","work","revision",1,"request","title","lyrics","folk",MusicAccounts.ACE,GenerationStatus.QUEUED,NOW);
        when(execution.claim(eq(MusicAccounts.ACE),anyString(),any(),any(),eq(ExecutionRepository.Phase.SUBMIT),anyInt()))
            .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,3,0,0,"lease")));
        when(execution.startSubmission("task","lease",NOW)).thenReturn(true);
        when(ace.submit(any(),eq("task"))).thenReturn(new MusicProvider.Submission("external"));
        runFailure();
        verify(ace).submit(any(),eq("task"));
        verify(execution).accepted("task","external",NOW,NOW.plusSeconds(10));
        verify(execution,never()).failed(anyString(),anyString(),anyString(),any());
    }

    private void prepareFailure(RuntimeException failure) {
        var task=new Task("task","work","revision",1,"request","title","lyrics","folk","kie-suno:b",GenerationStatus.QUEUED,NOW);
        when(execution.claimUnassigned(anySet(),anyString(),any(),any()))
            .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,0,0,0,"lease")));
        when(execution.startSubmission("task","lease",NOW)).thenReturn(true);
        when(execution.attempt("task","SUBMIT",NOW)).thenReturn("attempt");
        when(second.submit(any(),eq("task"))).thenThrow(failure);
        when(execution.fallbackUnaccepted("task","lease","attempt",NOW)).thenReturn(true);
    }

    private void runFailure() {
        try(var worker=new GenerationWorker(execution,primary(true),null,null,CLOCK,Duration.ofMinutes(2),1)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
        }
    }

    @Test void anUncertainConnectionResultNeverSwitchesProvider() {
        var task=new Task("task","work","revision",1,"request","title","lyrics","folk","kie-suno:b",GenerationStatus.QUEUED,NOW);
        when(execution.claimUnassigned(anySet(),anyString(),any(),any()))
            .thenReturn(Optional.of(new ExecutionRepository.Execution(task,null,null,0,0,0,"lease")));
        when(execution.startSubmission("task","lease",NOW)).thenReturn(true);
        when(second.submit(any(),eq("task"))).thenThrow(new IllegalStateException("response lost"));
        try(var worker=new GenerationWorker(execution,primary(true),null,null,CLOCK,Duration.ofMinutes(2),1)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
        }
        verify(execution).unknown("task","lease","SUBMISSION_UNKNOWN",NOW);
        verify(execution,never()).fallbackUnaccepted(anyString(),anyString(),anyString(),any());
        verify(ace,never()).submit(any(),anyString());
    }

    @Test void aDrainingAccountStillUsesItsOriginalAdapterForReads() {
        var primary = primary(true,Set.of("kie-suno:c"));
        var task = new Task("task","work","revision",1,"request","title","lyrics","folk","kie-suno:c",
                GenerationStatus.RUNNING,NOW);
        when(execution.claim(eq("kie-suno:c"),anyString(),eq(NOW),eq(NOW.plusSeconds(120)),
                eq(ExecutionRepository.Phase.QUERY),eq(2)))
                .thenReturn(Optional.of(new ExecutionRepository.Execution(task,"external",null,1,0,0,"lease")));
        when(execution.beginQuery(any(),eq(NOW),any(),anyInt())).thenReturn(new ExecutionRepository.QueryAttempt("query",NOW.plusSeconds(1800)));
        when(third.query("external")).thenReturn(new MusicProvider.Result("external",GenerationStatus.RUNNING,null));
        try (var worker = new GenerationWorker(execution,primary,null,null,CLOCK,Duration.ofSeconds(120),1)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.QUERY));
        }
        verify(third).query("external");
        verify(execution).running("task","lease",0,null,NOW,NOW.plusSeconds(10));
        verify(ace,never()).query(anyString());
    }

    @Test void pauseSkipsUnassignedDispatchWhileQueryAndArchiveStillScan() {
        try (var worker = new GenerationWorker(execution,primary(true),null,null,CLOCK,Duration.ofMinutes(2),1)
                .withConcurrencyLimit(0)) {
            assertFalse(worker.runOnce(ExecutionRepository.Phase.SUBMIT));
            assertFalse(worker.runOnce(ExecutionRepository.Phase.QUERY));
            assertFalse(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
        }
        verify(execution,never()).claimUnassigned(anySet(),anyString(),any(),any());
        verify(execution).claim(eq(MusicAccounts.ACE),anyString(),any(),any(),eq(ExecutionRepository.Phase.QUERY),eq(0));
        verify(execution).claim(eq("kie-suno"),anyString(),any(),any(),eq(ExecutionRepository.Phase.ARCHIVE),eq(0));
    }

    private GenerationService service(boolean intake) {
        when(works.get("owner","work"))
                .thenReturn(new WorkApi.Work("work","recipient","occasion","","","folk","title",1,NOW,NOW));
        when(lyrics.get("owner","work","revision"))
                .thenReturn(new LyricsApi.Revision("revision","work",1,"title","原歌词\n第二行","manual",true,NOW));
        return new GenerationService(works,lyrics,primary(intake),tasks,execution,true,budget);
    }

    private MusicProvider primary(boolean intake) {
        return primary(intake,Set.of());
    }

    private MusicProvider primary(boolean intake, Set<String> draining) {
        var wrapper = new ResilientMusicProvider(ace,CLOCK);
        var configured = new LinkedHashMap<String, MusicProvider>();
        configured.put(second.name(),second);
        configured.put(third.name(),third);
        configured.put(kie.name(),kie);
        return wrapper.withAccounts(new MusicAccounts(wrapper,configured,draining).withFirstDispatch(2,1,intake));
    }

    private static MusicProvider provider(String name) {
        var provider = mock(MusicProvider.class);
        when(provider.name()).thenReturn(name);
        when(provider.isConfigured()).thenReturn(true);
        return provider;
    }
}
