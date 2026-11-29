package com.qingfeng.music.server.observability;

import java.net.*;
import java.net.http.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.ObjectMapper;

/** Fixed PromQL, bounded responses and a configured service/environment boundary. */
public final class ObservationMetrics {
    private final URI endpoint;
    private final String authorization,service,environment;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final ObjectMapper json=new ObjectMapper();
    public ObservationMetrics(String address,String username,String password,String service,String environment,boolean isolation){
        endpoint=URI.create(address);
        if(endpoint.getUserInfo()!=null||endpoint.getHost()==null||endpoint.getQuery()!=null||endpoint.getFragment()!=null||
            (!"https".equals(endpoint.getScheme())&&!(isolation&&"http".equals(endpoint.getScheme())&&Set.of("127.0.0.1","localhost").contains(endpoint.getHost()))))
            throw new IllegalArgumentException("Secure metrics endpoint required");
        if(!isolation&&(username.isBlank()||password.isBlank()))throw new IllegalArgumentException("Metrics credentials required");
        this.service=label(service,false);this.environment=label(environment,false);
        authorization=username.isBlank()?null:"Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8));
    }
    private static String label(String value,boolean optional){
        if(value==null||(value.isBlank()&&!optional)||(!value.isBlank()&&!value.matches("[A-Za-z0-9._:/-]{1,160}")))throw new IllegalArgumentException("Invalid metrics scope");return value;
    }
    public Map<String,Object> snapshot(int seconds){return snapshot(seconds,"","");}
    public Map<String,Object> snapshot(int seconds,String version,String instance){
        if(!Set.of(900,3600,86400,604800,2592000).contains(seconds))throw new IllegalArgumentException("Invalid metrics window");
        label(version,true);label(instance,true);
        var scope=new ArrayList<String>();scope.add("service_name=\""+service+"\"");scope.add("deployment_environment_name=\""+environment+"\"");
        if(!version.isBlank())scope.add("service_version=\""+version+"\"");
        if(!instance.isBlank())scope.add("service_instance_id=\""+instance+"\"");
        String selector=String.join(",",scope),window=seconds+"s";var queries=new LinkedHashMap<String,String>();
        queries.put("requests","round(sum(increase(qingfeng_api_completed_total{"+selector+"}["+window+"])))");
        queries.put("errors","round((sum(increase(qingfeng_api_completed_total{"+selector+",status=~\"5..\"}["+window+"])) or vector(0)) + (sum(increase(qingfeng_api_completed_total{"+selector+",status!~\"5..\",outcome=~\"error|timeout\"}["+window+"])) or vector(0)))");
        String pipeline="observation_service=\""+service+"\",observation_environment=\""+environment+"\"";
        queries.put("pipelineUp","min(up{job=~\"qingfeng-otel|qingfeng-collector|qingfeng-prepper\","+pipeline+"})");
        queries.put("pipelineOutage","max(1-min_over_time(up{job=~\"qingfeng-otel|qingfeng-collector|qingfeng-prepper\","+pipeline+"}["+window+"]))");
        queries.put("exportFailures","round(sum(increase(otelcol_exporter_send_failed_spans_total{"+pipeline+"}["+window+"]))) or vector(0)");
        queries.put("refusedSpans","round(sum(increase(otelcol_receiver_refused_spans_total{"+pipeline+"}["+window+"]))) or vector(0)");
        queries.put("queuedBatches","sum(otelcol_exporter_queue_size{"+pipeline+"}) or vector(0)");
        queries.put("backendFailures","round(sum(increase(qingfeng_observation_backend_failures_total{"+selector+"}["+window+"]))) or vector(0)");
        for(var quantile:Map.of("p50Ms","0.50","p95Ms","0.95","p99Ms","0.99").entrySet())queries.put(quantile.getKey(),"1000*histogram_quantile("+quantile.getValue()+",sum by (le)(rate(qingfeng_api_duration_seconds_bucket{"+selector+"}["+window+"])))");
        var futures=new LinkedHashMap<String,CompletableFuture<Double>>();
        var exchanges=new ArrayList<CompletableFuture<?>>();
        queries.forEach((name,query)->{
            var request=HttpRequest.newBuilder(endpoint.resolve("/api/v1/query?query="+URLEncoder.encode(query,StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(3));
            if(authorization!=null)request.header("Authorization",authorization);
            var exchange=ObservationHttp.send(client,request.GET().build(),65536,Duration.ofSeconds(3));exchanges.add(exchange);
            futures.put(name,exchange.thenApply(response->{
                try{
                    byte[] body=response.body();if(response.statusCode()!=200)throw new IllegalStateException("Metrics backend unavailable");
                    var data=json.readTree(body);if(!"success".equals(data.path("status").asText()))throw new IllegalStateException("Metrics backend unavailable");
                    var rows=data.path("data").path("result");if(rows.isEmpty())return null;
                    double value=Double.parseDouble(rows.get(0).path("value").get(1).asText());return Double.isFinite(value)?value:null;
                }catch(Exception e){throw new CompletionException(e);}
            }));
        });
        var result=new LinkedHashMap<String,Object>();result.put("scope","service");result.put("service",service);result.put("environment",environment);result.put("version",version);result.put("instanceId",instance);result.put("windowSeconds",seconds);result.put("startedAt",Instant.now().minusSeconds(seconds).toString());
        try{ObservationHttp.await(CompletableFuture.allOf(futures.values().toArray(CompletableFuture[]::new)));futures.forEach((name,future)->result.put(name,future.join()));}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Metrics query interrupted",interrupted);}
        finally{exchanges.forEach(exchange->{if(!exchange.isDone())exchange.cancel(true);});}
        result.put("overflowRequests",null);return result;
    }
}
