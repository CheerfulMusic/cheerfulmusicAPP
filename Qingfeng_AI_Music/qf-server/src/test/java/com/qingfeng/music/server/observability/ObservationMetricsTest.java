package com.qingfeng.music.server.observability;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ObservationMetricsTest {
    @Test void stalledResponseBodiesCannotHoldTheDashboardThreadIndefinitely() throws Exception {
        var release=new java.util.concurrent.CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{exchange.sendResponseHeaders(200,0);exchange.getResponseBody().flush();try{release.await(10,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{exchange.close();}});server.start();
        try{
            var metrics=new ObservationMetrics("http://127.0.0.1:"+server.getAddress().getPort(),"","","music","staging",true);
            assertTimeout(java.time.Duration.ofSeconds(5),()->assertThrows(IllegalStateException.class,()->metrics.snapshot(900)));
        }finally{release.countDown();server.stop(0);}
    }
    @Test void fixedQueriesAreScopedAndNoClientPromQlCanBeInjected()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var queries=Collections.synchronizedList(new ArrayList<String>());var headers=Collections.synchronizedList(new ArrayList<String>());
        server.createContext("/api/v1/query",exchange->{
            queries.add(URLDecoder.decode(exchange.getRequestURI().getRawQuery(),StandardCharsets.UTF_8));headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes="{\"status\":\"success\",\"data\":{\"result\":[{\"value\":[1,\"4\"]}]}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{
            var metrics=new ObservationMetrics("http://127.0.0.1:"+server.getAddress().getPort(),"reader","fixture","music","staging",true);
            var result=metrics.snapshot(3600,"v1","b");assertEquals(4.0,result.get("requests"));assertEquals("staging",result.get("environment"));
            assertEquals(11,queries.size());assertTrue(queries.stream().filter(q->q.contains("qingfeng_api_")).allMatch(q->q.contains("service_name=\"music\"")&&q.contains("deployment_environment_name=\"staging\"")&&q.contains("service_version=\"v1\"")&&q.contains("service_instance_id=\"b\"")));
            assertTrue(queries.stream().filter(q->q.contains("otelcol_")||q.contains("up{")).allMatch(q->q.contains("observation_service=\"music\"")&&q.contains("observation_environment=\"staging\"")));
            assertTrue(queries.stream().anyMatch(q->q.contains("outcome=~\"error|timeout\"")&&q.contains("status!~\"5..\"")));
            assertTrue(headers.stream().allMatch(h->h!=null&&h.startsWith("Basic ")));
            assertThrows(IllegalArgumentException.class,()->metrics.snapshot(900,"v1\"} or vector(1)",""));
            assertThrows(IllegalArgumentException.class,()->metrics.snapshot(1));
            assertThrows(IllegalArgumentException.class,()->new ObservationMetrics("http://example.com","u","p","music","prod",false));
            assertThrows(IllegalArgumentException.class,()->new ObservationMetrics("https://example.com","","","music","prod",false));
        }finally{server.stop(0);}
    }
}
