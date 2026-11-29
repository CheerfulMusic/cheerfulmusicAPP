package com.qingfeng.music.server.observability;

import com.qingfeng.music.creation.*;
import io.opentelemetry.api.*;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.*;
import io.opentelemetry.api.common.Attributes;
import java.time.Instant;

/** Durable parent context is read after claiming a task, including on another instance after restart. */
public final class StandardQuickObservation {
    private final DiagnosticAuthorizations grants;
    public StandardQuickObservation(DiagnosticAuthorizations grants){this.grants=grants;}
    public AutoCloseable begin(QuickCreationRepository.Entry entry){
        var task=grants.task(entry.id());if(task.isEmpty())return ()->{};
        var t=task.get();String[] parts=t.traceparent().split("-");if(parts.length!=4)return ()->{};
        var parent=SpanContext.createFromRemoteParent(parts[1],parts[2],TraceFlags.getSampled(),TraceState.getDefault());if(!parent.isValid())return ()->{};
        var context=Baggage.builder().put(DiagnosticScope.SUBJECT,t.subject()).put(DiagnosticScope.REQUEST,parts[2]).build().storeInContext(Span.wrap(parent).storeInContext(Context.root()));
        long queueMicros=grants.queueMicros(entry.id()),attempt=grants.nextAttempt(entry.id());
        var span=GlobalOpenTelemetry.getTracer("qingfeng.tasks").spanBuilder("quick.advance").setParent(context).startSpan();
        span.setAttribute(DiagnosticScope.SUBJECT,t.subject()).setAttribute("qf.operation","quick.advance").setAttribute("qf.task.id",entry.id());
        span.setAttribute("qf.task.queue_us",queueMicros);
        span.setAttribute("qf.task.attempt",attempt);
        var scope=span.storeInContext(context).makeCurrent();long start=System.nanoTime();
        return ()->{
            try {
                var states=grants.jdbc().queryForList("SELECT status FROM quick_creation WHERE id=?",String.class,entry.id());
                String result=states.isEmpty()?"UNKNOWN":states.get(0);span.setAttribute("qf.task.result",result);
                if("FAILED".equals(result)||"SUBMISSION_UNKNOWN".equals(result))span.setStatus(StatusCode.ERROR);
                GlobalOpenTelemetry.getMeter("qingfeng.tasks").counterBuilder("qingfeng.task.advances").build().add(1,Attributes.builder().put("operation","quick.advance").put("result",result).build());
                GlobalOpenTelemetry.getMeter("qingfeng.tasks").histogramBuilder("qingfeng.task.advance.duration").setUnit("s").build().record((System.nanoTime()-start)/1e9);
            } finally {scope.close();span.end();}
        };
    }
}
