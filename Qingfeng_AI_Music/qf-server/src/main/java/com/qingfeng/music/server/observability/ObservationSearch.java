package com.qingfeng.music.server.observability;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import tools.jackson.databind.*;

/** Fixed-index, bounded queries. The browser never supplies an index or an arbitrary query. */
public final class ObservationSearch {
    public static final String SUBJECT="span.attributes.qf@diagnostic@subject";
    private final URI endpoint;
    private final String authorization;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json=new ObjectMapper();
    public ObservationSearch(String endpoint,String username,String password,boolean isolation){
        this.endpoint=URI.create(endpoint);
        if(this.endpoint.getHost()==null || this.endpoint.getUserInfo()!=null || this.endpoint.getQuery()!=null || this.endpoint.getFragment()!=null || (!"https".equals(this.endpoint.getScheme()) && !(isolation && "http".equals(this.endpoint.getScheme()) && Set.of("127.0.0.1","localhost").contains(this.endpoint.getHost()))))throw new IllegalArgumentException("Secure independent observation endpoint required");
        if(!isolation && (username.isBlank()||password.isBlank()))throw new IllegalArgumentException("Observation credentials required");
        authorization=username.isBlank()?null:"Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8));
    }
    public JsonNode call(String path,Map<String,Object> body){
        try{
            var request=HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(4)).header("Content-Type","application/json");
            if(authorization!=null)request.header("Authorization",authorization);
            var response=client.send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var input=response.body()){
                byte[] bytes=input.readNBytes(4*1024*1024+1);if(bytes.length>4*1024*1024)throw new IllegalStateException("Observation response exceeds limit");
                if(response.statusCode()==404)return json.readTree("{\"hits\":{\"total\":{\"value\":0},\"hits\":[]}}");
                if(response.statusCode()/100!=2)throw new IllegalStateException("Observation backend unavailable");
                return json.readTree(bytes);
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("Observation interrupted");}
        catch(Exception e){throw new IllegalStateException("Observation backend unavailable",e);}
    }
    public Map<String,Object> list(List<String> subjects,String route,Integer status,long minMs,String from,String to,int size,String cursor){
        if(size<1||size>100||minMs<0||minMs>86400000||route.length()>200||cursor.length()>16384||(status!=null&&(status<100||status>599)))throw new IllegalArgumentException("Invalid trace filter");
        Instant now=Instant.now(),until=to==null||to.isBlank()?now:Instant.parse(to),since=from==null||from.isBlank()?now.minusSeconds(86400):Instant.parse(from);
        JsonNode position=null;String pit="";
        if(!cursor.isBlank())try{position=json.readTree(Base64.getUrlDecoder().decode(cursor));pit=position.path("pit").asText();until=Instant.parse(position.path("until").asText());since=Instant.parse(position.path("since").asText());if(pit.isBlank()||!position.path("after").isArray()||position.path("after").size()!=2)throw new IllegalArgumentException();if(since.isBefore(now.minusSeconds(86400)))since=now.minusSeconds(86400);}catch(Exception e){throw new IllegalArgumentException("Invalid trace cursor");}
        if(!since.isBefore(until)||since.isBefore(now.minusSeconds(86400))||until.isAfter(now.plusSeconds(60)))throw new IllegalArgumentException("Trace range must be within 24 hours");
        var filters=new ArrayList<Object>();filters.add(Map.of("terms",Map.of(SUBJECT,subjects)));filters.add(Map.of("term",Map.of("kind","SPAN_KIND_SERVER")));
        filters.add(Map.of("range",Map.of("startTime",Map.of("gte",since.toString(),"lt",until.toString()))));
        if(!route.isBlank())filters.add(Map.of("term",Map.of("span.attributes.http@route",route)));
        if(status!=null)filters.add(Map.of("term",Map.of("span.attributes.http@response@status_code",status)));
        filters.add(Map.of("range",Map.of("durationInNanos",Map.of("gte",Math.multiplyExact(minMs,1_000_000L)))));
        var query=new LinkedHashMap<String,Object>();query.put("query",Map.of("bool",Map.of("filter",filters)));query.put("size",size);query.put("track_total_hits",true);
        query.put("sort",List.of(Map.of("startTime","desc"),Map.of("spanId","asc")));
        if(position!=null)query.put("search_after",json.convertValue(position.path("after"),List.class));
        if(pit.isEmpty())pit=call("/otel-v1-apm-span*/_search/point_in_time?keep_alive=2m",Map.of()).path("pit_id").asText();
        if(!pit.isEmpty())query.put("pit",Map.of("id",pit,"keep_alive","2m"));
        var result=call(pit.isEmpty()?"/otel-v1-apm-span*/_search":"/_search",query);var items=new ArrayList<Map<String,Object>>();JsonNode last=null;
        for(var hit:result.path("hits").path("hits")){items.add(summary(hit.path("_source")));last=hit.path("sort");}
        long offset=position==null?0:position.path("offset").asLong();
        String next="";if(items.size()==size&&last!=null&&offset+items.size()<result.path("hits").path("total").path("value").asLong())try{next=Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(Map.of("pit",pit,"after",last,"since",since.toString(),"until",until.toString(),"offset",offset+items.size())));}catch(Exception e){throw new IllegalStateException(e);}
        var output=new LinkedHashMap<String,Object>();output.put("enabled",true);output.put("allowed",true);output.put("backend","opensearch");output.put("traces",items);output.put("total",result.path("hits").path("total").path("value").asLong());output.put("size",size);output.put("cursor",next);output.put("dropped",null);output.put("coverage","UNKNOWN");return output;
    }
    private Map<String,Object> summary(JsonNode source){
        var out=new LinkedHashMap<String,Object>();out.put("traceId",source.path("traceId").asText());out.put("requestSpanId",source.path("spanId").asText());out.put("userId",null);
        out.put("diagnosticSubject",source.path(SUBJECT).asText());
        out.put("method",source.path("span.attributes.http@request@method").asText(source.path("span.attributes.http@method").asText("HTTP")));
        out.put("route",source.path("span.attributes.http@route").asText(source.path("name").asText()));out.put("status",source.path("span.attributes.http@response@status_code").asInt(source.path("span.attributes.http@status_code").asInt()));
        out.put("startedAt",source.path("startTime").asText());out.put("durationMs",source.path("durationInNanos").asDouble()/1e6);out.put("durationUs",source.path("durationInNanos").asLong()/1000);return out;
    }
    public Map<String,Object> detail(String trace,List<String> subjects){
        if(!trace.matches("[a-f0-9]{32}"))throw new IllegalArgumentException("Invalid trace ID");
        var result=call("/otel-v1-apm-span*/_search",Map.of("size",2001,"query",Map.of("bool",Map.of("filter",List.of(Map.of("term",Map.of("traceId",trace)),Map.of("terms",Map.of(SUBJECT,subjects)),Map.of("range",Map.of("startTime",Map.of("gte",Instant.now().minusSeconds(86400).toString())))))),"sort",List.of(Map.of("startTime","asc"))));
        var documents=new ArrayList<JsonNode>();for(var hit:result.path("hits").path("hits"))documents.add(hit.path("_source"));
        if(documents.isEmpty())return Map.of("allowed",true,"error","NOT_FOUND");
        if(documents.size()>2000)throw new IllegalStateException("Trace exceeds safe response limit");
        var root=documents.stream().filter(v->"SPAN_KIND_SERVER".equals(v.path("kind").asText())).findFirst().orElse(documents.get(0));var record=summary(root);
        var start=Instant.parse(root.path("startTime").asText());var spans=new ArrayList<Map<String,Object>>();
        for(var doc:documents){if(doc==root)continue;long offset=Duration.between(start,Instant.parse(doc.path("startTime").asText())).toNanos();
            String id=doc.path("spanId").asText(),parent=doc.path("parentSpanId").asText();String kind=doc.path("span.attributes.qf@sql@id").isMissingNode()?doc.path("kind").asText():"SQL";
            if(doc.path("instrumentationScope.name").asText().contains("hikaricp"))kind="CONNECTION";
            else if(!doc.path("span.attributes.db@system").isMissingNode()||!doc.path("span.attributes.db@system@name").isMissingNode())kind="SQL";
            if(!doc.path("span.attributes.qf@task@id").isMissingNode())kind="ASYNC";
            var span=new LinkedHashMap<String,Object>();span.put("id",id);span.put("parentId",parent);span.put("name",doc.path("name").asText());span.put("kind",kind);span.put("startOffsetMs",offset/1e6);span.put("durationMs",doc.path("durationInNanos").asDouble()/1e6);span.put("status",doc.path("status.code").asInt()==2?"ERROR":"OK");span.put("instanceId",doc.path("resource.attributes.service@instance@id").asText());span.put("sql",doc.path("span.attributes.db@query@text").asText(doc.path("span.attributes.db@statement").asText("")));spans.add(span);
        }
        record.put("spans",spans);return Map.of("allowed",true,"trace",record,"children",List.of());
    }
    public void deleteSubject(String subject){var result=call("/otel-v1-apm-span*/_delete_by_query?conflicts=proceed&refresh=true",Map.of("query",Map.of("term",Map.of(SUBJECT,subject))));if(result.path("timed_out").asBoolean()||result.path("version_conflicts").asInt()>0||result.path("failures").size()>0)throw new IllegalStateException("Diagnostic purge incomplete");}
    public void expire(){var result=call("/otel-v1-apm-span*/_delete_by_query?conflicts=proceed",Map.of("query",Map.of("range",Map.of("startTime",Map.of("lt","now-24h")))));if(result.path("timed_out").asBoolean()||result.path("failures").size()>0)throw new IllegalStateException("Retention incomplete");}
}
