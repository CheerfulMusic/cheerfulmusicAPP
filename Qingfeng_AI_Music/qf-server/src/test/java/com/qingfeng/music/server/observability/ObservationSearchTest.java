package com.qingfeng.music.server.observability;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ObservationSearchTest {
    @Test void usesFixedIndexAndSnapshotCursorAndRejectsIncompletePurge()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var json=new ObjectMapper();var queries=new ArrayList<String>();var pages=new AtomicInteger();
        server.createContext("/",exchange->{
            String path=exchange.getRequestURI().getPath();String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);queries.add(body);
            Map<String,Object> response;
            if(path.endsWith("point_in_time"))response=Map.of("pit_id","fixed-pit");
            else if(path.endsWith("_delete_by_query"))response=Map.of("failures",List.of(Map.of("reason","fixture")));
            else {int page=pages.incrementAndGet();String span=page==1?"1111111111111111":"2222222222222222";var source=Map.of("traceId","11111111111111111111111111111111","spanId",span,"kind","SPAN_KIND_SERVER","startTime",java.time.Instant.now().toString(),"durationInNanos",123456,"span.attributes.http@route","/api/works","span.attributes.qf@diagnostic@subject","subject");response=Map.of("hits",Map.of("total",Map.of("value",2),"hits",List.of(Map.of("_source",source,"sort",List.of(123,span)))));}
            byte[] bytes=json.writeValueAsBytes(response);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{
            var search=new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true);
            var first=search.list(List.of("subject"),"/api/works",null,0,null,null,1,"");String cursor=(String)first.get("cursor");assertFalse(cursor.isBlank());
            var second=search.list(List.of("subject"),"/api/works",null,0,null,null,1,cursor);assertEquals("",second.get("cursor"));
            assertTrue(queries.get(1).contains("fixed-pit"));assertTrue(queries.get(2).contains("search_after"));assertTrue(queries.get(2).contains("subject"));
            assertThrows(IllegalStateException.class,()->search.deleteSubject("subject"));
            assertThrows(IllegalArgumentException.class,()->search.list(List.of(),"",null,Long.MAX_VALUE,null,null,1,""));
            assertThrows(IllegalArgumentException.class,()->new ObservationSearch("http://example.com","","",true));
        }finally{server.stop(0);}
    }
}
