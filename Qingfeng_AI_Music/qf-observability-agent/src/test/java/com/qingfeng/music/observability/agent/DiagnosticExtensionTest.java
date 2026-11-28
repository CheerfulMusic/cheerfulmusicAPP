package com.qingfeng.music.observability.agent;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticExtensionTest {
    @Test void exportsOnlyAuthorizedAndWhitelistedData(){
        var captured=new ArrayList<SpanData>();
        SpanExporter sink=new SpanExporter(){
            public CompletableResultCode export(Collection<SpanData> spans){captured.addAll(spans);return CompletableResultCode.ofSuccess();}
            public CompletableResultCode flush(){return CompletableResultCode.ofSuccess();}
            public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
        };
        try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(new DiagnosticExtension.SafeExporter(sink))).build()){
            var tracer=provider.get("test");
            tracer.spanBuilder("anonymous").startSpan().end();
            var span=tracer.spanBuilder("/token?secret=hidden").startSpan();
            span.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");
            span.setAttribute("qf.operation","work.list");span.setAttribute("url.full","https://example.test/private");span.setAttribute("db.statement","SELECT 'private'");
            span.setAttribute("http.request.method","PRIVATE_CLIENT_CONTENT");
            span.addEvent("private payload");span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR,"private failure");span.recordException(new IllegalStateException("private exception"));span.end();
            assertEquals(1,captured.size());
            var result=captured.get(0);assertEquals("work.list",result.getName());assertTrue(result.getEvents().isEmpty());
            assertNull(result.getAttributes().get(AttributeKey.stringKey("url.full")));assertNull(result.getAttributes().get(AttributeKey.stringKey("db.statement")));
            assertEquals("",result.getStatus().getDescription());
            assertEquals("OTHER",result.getAttributes().get(AttributeKey.stringKey("http.request.method")));
            var sql=tracer.spanBuilder("private query name").startSpan();sql.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");sql.setAttribute("db.statement","SELECT id FROM music_work WHERE owner_id = ?");sql.end();
            assertEquals("SELECT id FROM music_work WHERE owner_id = ?",captured.get(1).getAttributes().get(AttributeKey.stringKey("db.statement")));
            String fingerprint=captured.get(1).getAttributes().get(AttributeKey.stringKey("qf.sql.fingerprint"));assertEquals(64,fingerprint.length());
            var same=tracer.spanBuilder("query").startSpan();same.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");same.setAttribute("db.statement"," select  id FROM music_work where owner_id = ? ");same.end();
            assertEquals(fingerprint,captured.get(2).getAttributes().get(AttributeKey.stringKey("qf.sql.fingerprint")));
        }
    }
}
