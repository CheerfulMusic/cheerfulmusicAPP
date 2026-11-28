package com.qingfeng.music.server.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.*;

/** Diagnostic context stays within the process; only tracecontext is propagated to third parties. */
public final class DiagnosticScope implements AutoCloseable {
    public static final String SUBJECT="qf.diagnostic.subject";
    private final Scope scope;
    private final Span span;
    private DiagnosticScope(Scope scope,Span span){this.scope=scope;this.span=span;}
    public static DiagnosticScope authorized(String subject){
        Span.current().setAttribute(SUBJECT,subject);
        return new DiagnosticScope(Baggage.current().toBuilder().put(SUBJECT,subject).build().makeCurrent(),null);
    }
    public static DiagnosticScope stage(String operation){
        var span=GlobalOpenTelemetry.getTracer("qingfeng.business").spanBuilder(operation).startSpan().setAttribute("qf.operation",operation);
        return new DiagnosticScope(span.makeCurrent(),span);
    }
    public static String subject(){return Baggage.current().getEntryValue(SUBJECT);}
    public void failed(){if(span!=null)span.setStatus(StatusCode.ERROR);}
    @Override public void close(){scope.close();if(span!=null)span.end();}
}
