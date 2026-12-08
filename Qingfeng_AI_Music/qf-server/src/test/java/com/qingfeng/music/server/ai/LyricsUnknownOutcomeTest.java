package com.qingfeng.music.server.ai;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.*;
import com.qingfeng.music.lyrics.application.LyricsDispatchSignal;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LyricsUnknownOutcomeTest {
    @Test void workerPersistsTheDiagnosticInsteadOfReplacingItWithSubmissionUnknown() {
        var requests=mock(com.qingfeng.music.lyrics.application.CompositionRequests.class);
        var staged=mock(SummitLyrics.class);
        var current=new java.util.concurrent.atomic.AtomicReference<>(
            new com.qingfeng.music.lyrics.application.CompositionRequests.Entry("QUEUED",null));
        when(requests.find("work","request")).thenAnswer(call->java.util.Optional.of(current.get()));
        when(staged.handles(any(),isNull())).thenReturn(true);
        when(staged.open(any())).thenThrow(new LyricsDispatchSignal(LyricsDispatchSignal.Reason.UNKNOWN,
            java.time.Duration.ZERO,"LYRICS_PROVIDER_TIMEOUT"));
        doAnswer(call->{ call.getArgument(1,Runnable.class).run(); return null; }).when(staged).guarded(any(),any());
        doAnswer(call->{
            current.set(new com.qingfeng.music.lyrics.application.CompositionRequests.Entry("UNKNOWN",null,null,call.getArgument(2)));
            return null;
        }).when(requests).unknown(anyString(),anyString(),anyString());
        var handler=new LyricsCapacityHandler(mock(com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.class),
            mock(AiCapacity.class),mock(com.qingfeng.music.lyrics.application.LyricsCompositionService.class),
            requests,mock(AiPhotoInputs.class),mock(AiTextQuota.class),java.util.Optional.of(staged));
        var job=new Job("job",Lane.LYRICS,"work","request","owner","hash","{\"command\":null,\"photos\":[]}",
            State.RUNNING,Stage.POLL,null,"lease",Instant.now().plusSeconds(120));
        var result=handler.run(job);
        assertEquals(State.UNKNOWN,result.state());
        assertEquals("LYRICS_PROVIDER_TIMEOUT",result.error());
        verify(requests).unknown("work","request","LYRICS_PROVIDER_TIMEOUT");
    }

    @Test void uncertainTransportFailuresRetainTheirClassificationWithoutResending() throws Exception {
        Exception[] failures={new HttpTimeoutException("private token"),new IOException("private story"),
            new InterruptedException("private material"),new DomainException("AGENT_DEADLINE_EXCEEDED","private prompt")};
        String[] codes={"LYRICS_PROVIDER_TIMEOUT","LYRICS_PROVIDER_NETWORK_ERROR",
            "LYRICS_REQUEST_INTERRUPTED","LYRICS_PROVIDER_EXECUTION_UNKNOWN"};
        for(int i=0;i<failures.length;i++) {
            var job=new Job("job",Lane.LYRICS,"work","request","owner","hash",null,
                State.RUNNING,Stage.POLL,null,"lease",Instant.now().plusSeconds(120));
            var endpoint=URI.create("https://api.openai.com/v1/responses");
            var route=new SummitLyrics.Route("openai","gpt-6.1-sol",endpoint,mock(LyricsWriter.class),48000,20000);
            var jdbc=mock(org.springframework.jdbc.core.JdbcTemplate.class);
            var manager=mock(org.springframework.transaction.PlatformTransactionManager.class);
            var quota=new AiTextQuota(jdbc,new org.springframework.transaction.support.TransactionTemplate(manager),new org.springframework.mock.env.MockEnvironment());
            var outer=new SummitLyrics(jdbc,manager,quota,route,null,0,3,true);
            var session=spy(outer.new Session(job,route,null));
            var dispatch=new SummitLyrics.Dispatch("attempt",null,null,null,null,100,"scope");
            var cached=new SummitLyrics.Dispatch(null,new SummitLyrics.ReplyCache("saved draft","draft-receipt"),
                null,null,null,0,"scope");
            doReturn(cached,dispatch).when(session).reserveCall(anyInt(),anyString(),anyLong(),anyLong());
            var replay=session.exchange(endpoint,"{\"model\":\"gpt-6.1-sol\",\"max_output_tokens\":8000}",
                ()->{ throw new AssertionError("Saved draft must never be sent again"); });
            assertEquals("saved draft",replay.body());
            var sends=new AtomicInteger();
            Exception failure=failures[i];
            try {
                var result=assertThrows(LyricsDispatchSignal.class,()->session.exchange(endpoint,
                    "{\"model\":\"gpt-6.1-sol\",\"max_output_tokens\":8000}",()->{
                        sends.incrementAndGet();
                        if(failure instanceof IOException io) throw io;
                        if(failure instanceof InterruptedException interrupted) throw interrupted;
                        throw (DomainException)failure;
                    }));
                assertEquals(LyricsDispatchSignal.Reason.UNKNOWN,result.reason());
                assertEquals(codes[i],result.errorCode());
                assertFalse(result.getMessage().contains("private"));
                assertEquals(1,sends.get());
                assertEquals(failure instanceof InterruptedException,Thread.currentThread().isInterrupted());
                verify(session,times(2)).reserveCall(anyInt(),anyString(),anyLong(),anyLong());
                verify(session,never()).saveReceipt(anyInt(),any(),anyString(),anyString());
            } finally { Thread.interrupted(); }
        }
    }
}
