package com.qingfeng.music.server.observability;

import io.opentelemetry.api.common.*;
import io.opentelemetry.api.metrics.*;
import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.*;
import org.springframework.web.servlet.HandlerMapping;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApiMetricsFilterTest {
    @Test void asyncTimeoutRecordsTheFinalResponseOnceInsteadOfAnEarlySyntheticStatus() throws Exception {
        var starts=mock(LongCounter.class);var completed=mock(LongCounter.class);var duration=mock(DoubleHistogram.class);
        var filter=new ApiMetricsFilter(starts,completed,duration);
        var request=new MockHttpServletRequest("GET","/api/app/events");request.setAsyncSupported(true);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,"/api/app/events");
        var response=new MockHttpServletResponse();
        filter.doFilterInternal(request,response,(req,res)->request.startAsync(request,response));
        var async=(MockAsyncContext)request.getAsyncContext();
        for(var listener:async.getListeners())listener.onTimeout(new AsyncEvent(async,request,response));
        verifyNoInteractions(completed,duration);
        response.setStatus(200);async.complete();
        var attributes=ArgumentCaptor.forClass(Attributes.class);
        verify(starts).add(1);verify(completed).add(eq(1L),attributes.capture());
        assertEquals("200",attributes.getValue().get(AttributeKey.stringKey("status")));
        assertEquals("timeout",attributes.getValue().get(AttributeKey.stringKey("outcome")));
        verify(duration).record(anyDouble(),eq(attributes.getValue()));
        verifyNoMoreInteractions(completed,duration);
    }
    @Test void asyncErrorKeepsTheActualFinalStatusAndDoesNotExposeClientMethodContent() throws Exception {
        var starts=mock(LongCounter.class);var completed=mock(LongCounter.class);var duration=mock(DoubleHistogram.class);
        var filter=new ApiMetricsFilter(starts,completed,duration);
        var request=new MockHttpServletRequest("PRIVATE_CLIENT_CONTENT","/api/app/events");request.setAsyncSupported(true);
        var response=new MockHttpServletResponse();
        filter.doFilterInternal(request,response,(req,res)->request.startAsync(request,response));
        var async=(MockAsyncContext)request.getAsyncContext();
        for(var listener:async.getListeners())listener.onError(new AsyncEvent(async,request,response,new IllegalStateException("private")));
        verifyNoInteractions(completed,duration);
        response.setStatus(503);async.complete();
        var attributes=ArgumentCaptor.forClass(Attributes.class);verify(completed).add(eq(1L),attributes.capture());
        assertEquals("503",attributes.getValue().get(AttributeKey.stringKey("status")));
        assertEquals("error",attributes.getValue().get(AttributeKey.stringKey("outcome")));
        assertEquals("OTHER",attributes.getValue().get(AttributeKey.stringKey("method")));
        assertEquals(4,attributes.getValue().size());
    }
}
