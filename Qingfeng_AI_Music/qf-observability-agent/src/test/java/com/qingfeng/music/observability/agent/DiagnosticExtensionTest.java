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
    @Test void samplingSuppressesUnauthorizedChildrenAndKeepsEveryAuthorizedChild() {
        var policy=new DiagnosticExtension.DiagnosticSampler();
        var incoming=io.opentelemetry.api.trace.SpanContext.createFromRemoteParent("11111111111111111111111111111111","2222222222222222",
            io.opentelemetry.api.trace.TraceFlags.getDefault(),io.opentelemetry.api.trace.TraceState.builder().put("private","client-content").build());
        var parent=io.opentelemetry.api.trace.Span.wrap(incoming).storeInContext(io.opentelemetry.context.Context.root());
        try(var provider=SdkTracerProvider.builder().setSampler(policy).addSpanProcessor(discard()).build()) {
            var tracer=provider.get("test");
            var anonymous=tracer.spanBuilder("anonymous").setParent(parent).setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER).startSpan();
            assertFalse(anonymous.isRecording());anonymous.end();
            var malformed=tracer.spanBuilder("malformed").setAttribute(DiagnosticExtension.CONSENT_HINT,List.of("invalid"))
                .setParent(parent).setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER).startSpan();
            assertFalse(malformed.isRecording());malformed.end();
            var server=tracer.spanBuilder("server").setAttribute(DiagnosticExtension.CONSENT_HINT,List.of("1".repeat(72)))
                .setParent(parent).setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER).startSpan();
            assertTrue(server.isRecording());assertTrue(server.getSpanContext().isSampled());
            assertTrue(server.getSpanContext().getTraceState().isEmpty());
            var unauthorized=tracer.spanBuilder("authentication SQL").setParent(server.storeInContext(parent)).startSpan();
            assertFalse(unauthorized.isRecording());unauthorized.end();
            var authorized=io.opentelemetry.api.baggage.Baggage.builder().put(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111")
                .put("qf.sql.id","test.Mapper.select").build().storeInContext(server.storeInContext(parent));
            for(int n=0;n<100;n++){
                var child=tracer.spanBuilder("sql").setParent(authorized).setSpanKind(io.opentelemetry.api.trace.SpanKind.CLIENT).startSpan();
                assertTrue(child.isRecording());assertTrue(child.getSpanContext().isSampled());
                assertEquals(server.getSpanContext().getTraceId(),child.getSpanContext().getTraceId());child.end();
            }
            server.end();
        }
    }
    @Test void recordingHintValueIsDiscardedBeforeTheSpanStarts() {
        var captured=new ArrayList<SpanData>();
        SpanExporter sink=new SpanExporter(){
            public CompletableResultCode export(Collection<SpanData> spans){captured.addAll(spans);return CompletableResultCode.ofSuccess();}
            public CompletableResultCode flush(){return CompletableResultCode.ofSuccess();}
            public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
        };
        try(var provider=SdkTracerProvider.builder().setSampler(new DiagnosticExtension.DiagnosticSampler())
            .addSpanProcessor(DiagnosticExtension.boundaries()).addSpanProcessor(SimpleSpanProcessor.create(sink)).build()) {
            var root=provider.get("test").spanBuilder("server").setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER)
                .setAttribute(DiagnosticExtension.CONSENT_HINT,List.of("1".repeat(72))).startSpan();
            assertTrue(root.isRecording());assertEquals(List.of(),((io.opentelemetry.sdk.trace.ReadableSpan)root).getAttribute(DiagnosticExtension.CONSENT_HINT));
            root.end();assertEquals(1,captured.size());assertEquals(List.of(),captured.get(0).getAttributes().get(DiagnosticExtension.CONSENT_HINT));
        }
    }
    @Test void aggregateMetricsNeverContainPerRequestExemplars() {
        var plainReader=new Reader();var privateReader=new Reader();
        try(var plain=io.opentelemetry.sdk.metrics.SdkMeterProvider.builder().registerMetricReader(plainReader).build();
            var safe=DiagnosticExtension.configureMetrics(io.opentelemetry.sdk.metrics.SdkMeterProvider.builder()).registerMetricReader(privateReader).build();
            var traces=SdkTracerProvider.builder().addSpanProcessor(discard()).build()) {
            var span=traces.get("test").spanBuilder("request").startSpan();
            try(var scope=span.makeCurrent()) {
                plain.get("qingfeng.api").histogramBuilder("qingfeng.api.duration").setUnit("s").build().record(.01);
                safe.get("qingfeng.api").histogramBuilder("qingfeng.api.duration").setUnit("s").build().record(.01);
            } finally {span.end();}
            assertTrue(plainReader.registration.collectAllMetrics().stream().flatMap(m->m.getHistogramData().getPoints().stream()).anyMatch(p->!p.getExemplars().isEmpty()));
            var points=privateReader.registration.collectAllMetrics().stream().flatMap(m->m.getHistogramData().getPoints().stream()).toList();
            assertEquals(1,points.size());assertEquals(1,points.get(0).getCount());assertTrue(points.get(0).getExemplars().isEmpty());
        }
    }
    /** SDK 1.67 returns a no-op tracer when no span processor is registered; keep the pipeline real. */
    private static io.opentelemetry.sdk.trace.SpanProcessor discard(){
        return SimpleSpanProcessor.create(new SpanExporter(){
            public CompletableResultCode export(Collection<SpanData> spans){return CompletableResultCode.ofSuccess();}
            public CompletableResultCode flush(){return CompletableResultCode.ofSuccess();}
            public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
        });
    }
    private static final class Reader implements io.opentelemetry.sdk.metrics.export.MetricReader {
        io.opentelemetry.sdk.metrics.export.CollectionRegistration registration;
        public void register(io.opentelemetry.sdk.metrics.export.CollectionRegistration value){registration=value;}
        public io.opentelemetry.sdk.metrics.data.AggregationTemporality getAggregationTemporality(io.opentelemetry.sdk.metrics.InstrumentType ignored){return io.opentelemetry.sdk.metrics.data.AggregationTemporality.CUMULATIVE;}
        public CompletableResultCode forceFlush(){return CompletableResultCode.ofSuccess();}
        public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
    }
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
            var incoming=io.opentelemetry.api.trace.SpanContext.createFromRemoteParent("11111111111111111111111111111111","2222222222222222",
                io.opentelemetry.api.trace.TraceFlags.getSampled(),io.opentelemetry.api.trace.TraceState.builder().put("private","PRIVATE_CLIENT_CONTENT").build());
            var span=tracer.spanBuilder("/token?secret=hidden").setParent(io.opentelemetry.api.trace.Span.wrap(incoming).storeInContext(io.opentelemetry.context.Context.root())).startSpan();
            span.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");
            span.setAttribute("qf.operation","work.list");span.setAttribute("url.full","https://example.test/private");span.setAttribute("db.statement","SELECT 'private'");
            span.setAttribute("http.request.method","PRIVATE_CLIENT_CONTENT");
            span.addEvent("private payload");span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR,"private failure");span.recordException(new IllegalStateException("private exception"));span.end();
            assertEquals(1,captured.size());
            var result=captured.get(0);assertEquals("work.list",result.getName());assertTrue(result.getEvents().isEmpty());
            assertNull(result.getAttributes().get(AttributeKey.stringKey("url.full")));assertNull(result.getAttributes().get(AttributeKey.stringKey("db.statement")));
            assertEquals("",result.getStatus().getDescription());
            assertEquals("OTHER",result.getAttributes().get(AttributeKey.stringKey("http.request.method")));
            assertTrue(result.getSpanContext().getTraceState().isEmpty());assertTrue(result.getParentSpanContext().getTraceState().isEmpty());
            var sql=tracer.spanBuilder("private query name").startSpan();sql.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");sql.setAttribute("db.statement","SELECT id FROM music_work WHERE owner_id = ?");sql.end();
            assertEquals("SELECT id FROM music_work WHERE owner_id = ?",captured.get(1).getAttributes().get(AttributeKey.stringKey("db.statement")));
            String fingerprint=captured.get(1).getAttributes().get(AttributeKey.stringKey("qf.sql.fingerprint"));assertEquals(64,fingerprint.length());
            var same=tracer.spanBuilder("query").startSpan();same.setAttribute(DiagnosticExtension.SUBJECT,"a1111111-1111-1111-1111-111111111111");same.setAttribute("db.statement"," select  id FROM music_work where owner_id = ? ");same.end();
            assertEquals(fingerprint,captured.get(2).getAttributes().get(AttributeKey.stringKey("qf.sql.fingerprint")));
        }
    }
}
