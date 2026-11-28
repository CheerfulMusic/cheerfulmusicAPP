package com.qingfeng.music.server.observability;

import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.ObjectMapper;

/** Only fixed, low-cardinality PromQL is exposed to dashboard viewers. */
public final class ObservationMetrics {
    private final URI endpoint;private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();private final ObjectMapper json=new ObjectMapper();
    public ObservationMetrics(String address,boolean isolation){endpoint=URI.create(address);if(endpoint.getUserInfo()!=null||endpoint.getHost()==null||(!"https".equals(endpoint.getScheme())&&!(isolation&&Set.of("127.0.0.1","localhost").contains(endpoint.getHost()))))throw new IllegalArgumentException("Secure metrics endpoint required");}
    public Map<String,Object> snapshot(int seconds){
        if(!Set.of(900,3600,86400,604800,2592000).contains(seconds))throw new IllegalArgumentException("Invalid metrics window");
        String window=seconds+"s";var queries=new LinkedHashMap<String,String>();
        queries.put("requests","sum(increase(qingfeng_api_completed_total["+window+"]))");
        queries.put("errors","sum(increase(qingfeng_api_completed_total{status=~\"5..\"}["+window+"]))");
        for(var quantile:Map.of("p50Ms","0.50","p95Ms","0.95","p99Ms","0.99").entrySet())queries.put(quantile.getKey(),"1000*histogram_quantile("+quantile.getValue()+",sum by (le)(rate(qingfeng_api_duration_seconds_bucket["+window+"])))");
        var futures=new LinkedHashMap<String,CompletableFuture<Double>>();
        queries.forEach((name,query)->{String encoded=URLEncoder.encode(query,java.nio.charset.StandardCharsets.UTF_8);var request=HttpRequest.newBuilder(endpoint.resolve("/api/v1/query?query="+encoded)).timeout(Duration.ofSeconds(3)).GET().build();futures.put(name,client.sendAsync(request,HttpResponse.BodyHandlers.ofString()).thenApply(response->{try{if(response.statusCode()!=200||response.body().length()>65536)throw new IllegalStateException();var data=json.readTree(response.body());if(!"success".equals(data.path("status").asText()))throw new IllegalStateException();var rows=data.path("data").path("result");if(rows.isEmpty())return null;double value=Double.parseDouble(rows.get(0).path("value").get(1).asText());return Double.isFinite(value)?value:null;}catch(Exception e){throw new CompletionException(e);}}));});
        var result=new LinkedHashMap<String,Object>();result.put("scope","service");result.put("windowSeconds",seconds);result.put("startedAt",Instant.now().minusSeconds(seconds).toString());
        futures.forEach((name,future)->result.put(name,future.join()));result.put("overflowRequests",null);return result;
    }
}
