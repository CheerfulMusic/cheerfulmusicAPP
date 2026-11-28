package com.qingfeng.music.observability.agent;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.*;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.autoconfigure.spi.*;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.*;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import java.util.*;

/** Producer-side privacy boundary. No raw URL, SQL, exceptions or client identity leaves the JVM. */
public final class DiagnosticExtension implements AutoConfigurationCustomizerProvider {
    public static final String SUBJECT="qf.diagnostic.subject";
    private static final Set<String> ALLOWED=Set.of(SUBJECT,"qf.operation","qf.sql.id","qf.task.id","qf.task.attempt","qf.task.queue_us","qf.task.result",
        "http.route","http.request.method","http.response.status_code","http.method","http.status_code","db.system","db.system.name","db.operation","db.operation.name","error.type");
    @Override public void customize(AutoConfigurationCustomizer builder) {
        System.setProperty("qingfeng.otel.extension","2.23.0");
        builder.addResourceCustomizer((resource,config)->{
            var safe=Attributes.builder();resource.getAttributes().forEach((key,value)->{if(Set.of("service.name","service.version","service.instance.id","deployment.environment.name","telemetry.sdk.name","telemetry.sdk.version","telemetry.sdk.language").contains(key.getKey()))copyResource(safe,key,value);});return Resource.create(safe.build());
        });
        builder.addMeterProviderCustomizer((provider,config)->provider.registerView(
            io.opentelemetry.sdk.metrics.InstrumentSelector.builder().setName("qingfeng.api.duration").build(),
            io.opentelemetry.sdk.metrics.View.builder().setAggregation(io.opentelemetry.sdk.metrics.Aggregation.explicitBucketHistogram(List.of(.001,.0025,.005,.01,.025,.05,.1,.25,.5,1.0,2.5,5.0,10.0,30.0,60.0,120.0,300.0,600.0))).build()));
        builder.addTracerProviderCustomizer((provider,config)->provider.addSpanProcessor(new SpanProcessor(){
            public boolean isStartRequired(){return true;}
            public boolean isEndRequired(){return false;}
            public void onStart(Context parent,ReadWriteSpan span){
                String subject=Baggage.fromContext(parent).getEntryValue(SUBJECT);
                if(subject!=null && subject.matches("[a-f0-9-]{36}"))span.setAttribute(SUBJECT,subject);
                String sql=Baggage.fromContext(parent).getEntryValue("qf.sql.id");
                if(sql!=null && sql.matches("[A-Za-z0-9_.$-]{1,240}"))span.setAttribute("qf.sql.id",sql);
            }
            public void onEnd(ReadableSpan span){}
        }));
        builder.addSpanExporterCustomizer((exporter,config)->new SafeExporter(exporter));
    }
    @SuppressWarnings({"unchecked","rawtypes"}) private static void copyResource(AttributesBuilder out,AttributeKey key,Object value){out.put(key,value);}
    static final class SafeExporter implements SpanExporter {
        private final SpanExporter delegate;
        SafeExporter(SpanExporter delegate){this.delegate=delegate;}
        public CompletableResultCode export(Collection<SpanData> spans){
            var safe=new ArrayList<SpanData>();
            for(var span:spans){
                String subject=span.getAttributes().get(AttributeKey.stringKey(SUBJECT));
                if(subject==null || !subject.matches("[a-f0-9-]{36}"))continue;
                var attributes=Attributes.builder();
                span.getAttributes().forEach((key,value)->{if(ALLOWED.contains(key.getKey()))copy(attributes,key,value);});
                // Trust neither raw statement configuration nor provider content: only a short
                // parameterized, already sanitized template without literal/comment syntax may leave.
                for(String key:List.of("db.statement","db.query.text")){
                    String template=span.getAttributes().get(AttributeKey.stringKey(key));
                    if(template!=null && template.length()<=2048 && !template.matches("(?s).*['\"$;].*") && !template.contains("--") && !template.contains("/*") && !template.matches("(?s).*\\b(?:[0-9]+|0[xX][a-fA-F0-9]+)\\b.*"))attributes.put(key,template);
                }
                Attributes clean=attributes.build();
                var resourceAttributes=Attributes.builder();
                span.getResource().getAttributes().forEach((key,value)->{if(Set.of("service.name","service.version","service.instance.id","deployment.environment.name","telemetry.sdk.name","telemetry.sdk.version","telemetry.sdk.language").contains(key.getKey()))copy(resourceAttributes,key,value);});
                Resource resource=Resource.create(resourceAttributes.build());
                String name=name(span,clean);
                safe.add(new DelegatingSpanData(span){
                    @Override public Resource getResource(){return resource;}
                    @Override public String getName(){return name;}
                    @Override public Attributes getAttributes(){return clean;}
                    @Override public int getTotalAttributeCount(){return clean.size();}
                    @Override public List<EventData> getEvents(){return List.of();}
                    @Override public List<LinkData> getLinks(){return List.of();}
                    @Override public int getTotalRecordedEvents(){return 0;}
                    @Override public int getTotalRecordedLinks(){return 0;}
                    @Override public StatusData getStatus(){return StatusData.create(span.getStatus().getStatusCode(),"");}
                });
            }
            return safe.isEmpty()?CompletableResultCode.ofSuccess():delegate.export(safe);
        }
        private static String name(SpanData span,Attributes attrs){
            String operation=attrs.get(AttributeKey.stringKey("qf.operation"));
            if(operation!=null && operation.matches("[A-Za-z0-9_.:/{}-]{1,160}"))return operation;
            String route=attrs.get(AttributeKey.stringKey("http.route"));
            if(span.getKind()==SpanKind.SERVER)return route!=null?route:"HTTP server";
            String sql=attrs.get(AttributeKey.stringKey("qf.sql.id"));
            if(sql!=null)return sql;
            if(attrs.get(AttributeKey.stringKey("db.system"))!=null || attrs.get(AttributeKey.stringKey("db.system.name"))!=null)return "Database call";
            return span.getKind()==SpanKind.CLIENT?"External call":"Business operation";
        }
        @SuppressWarnings({"unchecked","rawtypes"}) private static void copy(AttributesBuilder out,AttributeKey key,Object value){out.put(key,value);}
        public CompletableResultCode flush(){return delegate.flush();}
        public CompletableResultCode shutdown(){return delegate.shutdown();}
    }
}
