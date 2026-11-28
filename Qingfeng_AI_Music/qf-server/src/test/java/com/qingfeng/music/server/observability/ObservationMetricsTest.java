package com.qingfeng.music.server.observability;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ObservationMetricsTest {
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
            assertTrue(headers.stream().allMatch(h->h!=null&&h.startsWith("Basic ")));
            assertThrows(IllegalArgumentException.class,()->metrics.snapshot(900,"v1\"} or vector(1)",""));
            assertThrows(IllegalArgumentException.class,()->metrics.snapshot(1));
            assertThrows(IllegalArgumentException.class,()->new ObservationMetrics("http://example.com","u","p","music","prod",false));
            assertThrows(IllegalArgumentException.class,()->new ObservationMetrics("https://example.com","","","music","prod",false));
        }finally{server.stop(0);}
    }
}
