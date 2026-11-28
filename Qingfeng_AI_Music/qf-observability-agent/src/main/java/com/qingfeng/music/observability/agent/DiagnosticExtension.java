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
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Producer-side privacy boundary. No raw URL, SQL, exceptions or client identity leaves the JVM. */
public final class DiagnosticExtension implements AutoConfigurationCustomizerProvider {
    public static final String SUBJECT="qf.diagnostic.subject";
    private static final Pattern SUBJECT_ID=Pattern.compile("[a-f0-9-]{36}"),SQL_ID=Pattern.compile("[A-Za-z0-9_.$-]{1,240}"),OPERATION=Pattern.compile("[A-Za-z0-9_.:/{}-]{1,160}"),NUMERIC=Pattern.compile("\\b(?:[0-9]+|0[xX][a-fA-F0-9]+)\\b"),WHITESPACE=Pattern.compile("\\s+");
    private static final Set<String> RESOURCE_KEYS=Set.of("service.name","service.version","service.instance.id","deployment.environment.name","telemetry.sdk.name","telemetry.sdk.version","telemetry.sdk.language");
    private static final Map<String,String> FINGERPRINTS=new ConcurrentHashMap<>();
    private static final Set<String> HTTP_METHODS=Set.of("GET","HEAD","POST","PUT","PATCH","DELETE","OPTIONS","TRACE","CONNECT");
    private static final Set<String> ALLOWED=Set.of(SUBJECT,"qf.operation","qf.kind","qf.sql.id","qf.task.id","qf.task.attempt","qf.task.queue_us","qf.task.result",
        "http.route","http.request.method","http.response.status_code","http.method","http.status_code","db.system","db.system.name","db.operation","db.operation.name","error.type");
    @Override public void customize(AutoConfigurationCustomizer builder) {
        System.setProperty("qingfeng.otel.extension","2.23.0");
        builder.addPropertiesCustomizer(config->Map.of("otel.propagators","tracecontext","otel.logs.exporter","none","otel.traces.sampler","always_on","otel.instrumentation.jdbc.query-sanitization.enabled","true","otel.instrumentation.jdbc.experimental.capture-query-parameters","false","otel.instrumentation.jdbc-datasource.enabled","true"));
        builder.addResourceCustomizer((resource,config)->{
            var safe=Attributes.builder();resource.getAttributes().forEach((key,value)->{if(RESOURCE_KEYS.contains(key.getKey()))copyResource(safe,key,value);});return Resource.create(safe.build());
        });
        builder.addSpanProcessorCustomizer((delegate,config)->new SpanProcessor(){
            public boolean isStartRequired(){return delegate.isStartRequired();}
            public boolean isEndRequired(){return true;}
            public void onStart(Context parent,ReadWriteSpan span){delegate.onStart(parent,span);}
            public void onEnd(ReadableSpan span){String subject=span.getAttribute(AttributeKey.stringKey(SUBJECT));if(subject!=null&&SUBJECT_ID.matcher(subject).matches())delegate.onEnd(span);}
            public CompletableResultCode forceFlush(){return delegate.forceFlush();}
            public CompletableResultCode shutdown(){return delegate.shutdown();}
        });
        builder.addMeterProviderCustomizer((provider,config)->provider.registerView(
            io.opentelemetry.sdk.metrics.InstrumentSelector.builder().setName("qingfeng.api.duration").build(),
            io.opentelemetry.sdk.metrics.View.builder().setAggregation(io.opentelemetry.sdk.metrics.Aggregation.explicitBucketHistogram(List.of(.001,.0025,.005,.01,.025,.05,.1,.25,.5,1.0,2.5,5.0,10.0,30.0,60.0,120.0,300.0,600.0))).build()));
        builder.addTracerProviderCustomizer((provider,config)->provider.addSpanProcessor(new SpanProcessor(){
            public boolean isStartRequired(){return true;}
            public boolean isEndRequired(){return false;}
            public void onStart(Context parent,ReadWriteSpan span){
                String subject=Baggage.fromContext(parent).getEntryValue(SUBJECT);
                if(subject!=null && SUBJECT_ID.matcher(subject).matches())span.setAttribute(SUBJECT,subject);
                String sql=Baggage.fromContext(parent).getEntryValue("qf.sql.id");
                if(sql!=null && SQL_ID.matcher(sql).matches())span.setAttribute("qf.sql.id",sql);
                if(span.getInstrumentationScopeInfo().getName().equals("io.opentelemetry.methods")&&OPERATION.matcher(span.getName()).matches())span.setAttribute("qf.operation",span.getName());
                if(span.getInstrumentationScopeInfo().getName().startsWith("io.opentelemetry.jdbc")&&span.getName().endsWith(".getConnection"))span.setAttribute("qf.operation","database.acquire").setAttribute("qf.kind","CONNECTION");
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
                if(subject==null || !SUBJECT_ID.matcher(subject).matches())continue;
                var attributes=Attributes.builder();
                span.getAttributes().forEach((key,value)->{if("http.method".equals(key.getKey())||"http.request.method".equals(key.getKey()))attributes.put(key.getKey(),HTTP_METHODS.contains(value)?value.toString():"OTHER");else if(ALLOWED.contains(key.getKey()))copy(attributes,key,value);});
                // Trust neither raw statement configuration nor provider content: only a short
                // parameterized, already sanitized template without literal/comment syntax may leave.
                for(String key:List.of("db.statement","db.query.text")){
                    String template=span.getAttributes().get(AttributeKey.stringKey(key));
                    if(template!=null && template.length()<=2048 && template.indexOf('\'')<0 && template.indexOf('"')<0 && template.indexOf('$')<0 && template.indexOf(';')<0 && !template.contains("--") && !template.contains("/*") && !NUMERIC.matcher(template).find()){
                        attributes.put(key,template);
                        if(FINGERPRINTS.size()>=1024)FINGERPRINTS.clear();
                        attributes.put("qf.sql.fingerprint",FINGERPRINTS.computeIfAbsent(template,value->{try{String normalized=WHITESPACE.matcher(value.trim()).replaceAll(" ").toUpperCase(Locale.ROOT);return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}));
                    }
                }
                Attributes clean=attributes.build();
                var resourceAttributes=Attributes.builder();
                span.getResource().getAttributes().forEach((key,value)->{if(RESOURCE_KEYS.contains(key.getKey()))copy(resourceAttributes,key,value);});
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
            if(operation!=null && OPERATION.matcher(operation).matches())return operation;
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
