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
    @Test void requestsSharingATraceHaveSeparateRootsAndEnvironmentScopedSteps() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var json=new ObjectMapper();
        var bodies=new java.util.concurrent.CopyOnWriteArrayList<String>();var closed=new java.util.concurrent.CountDownLatch(2);
        String trace="11111111111111111111111111111111",first="aaaa111111111111",second="bbbb222222222222",subject="a1111111-1111-1111-1111-111111111111";
        String marker="span.attributes.qf@request@span_id",time=java.time.Instant.now().toString();
        server.createContext("/",exchange->{
            String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);bodies.add(body);
            Map<String,Object> result;
            if("DELETE".equals(exchange.getRequestMethod())){closed.countDown();result=Map.of("successful",true);}
            else if(exchange.getRequestURI().getPath().endsWith("point_in_time"))result=Map.of("pit_id","fixture-pit");
            else if(body.contains("SPAN_KIND_SERVER")){
                String root=body.contains(second)?second:first;
                result=Map.of("hits",Map.of("hits",List.of(Map.of("_source",Map.of("traceId",trace,"spanId",root,"startTime",time,ObservationSearch.SUBJECT,subject,marker,root)))));
            }else{
                var hits=new ArrayList<Object>();
                for(String root:List.of(first,second)){
                    if(body.contains(marker)&&!body.contains(root))continue;
                    String id=root.equals(first)?"3333333333333333":"4444444444444444";
                    hits.add(Map.of("sort",List.of(time,id),"_source",Map.of("traceId",trace,"spanId",id,"parentSpanId",root,"startTime",time,ObservationSearch.SUBJECT,subject,marker,root,"span.attributes.db@system","mysql")));
                }
                result=Map.of("hits",Map.of("total",Map.of("value",hits.size()),"hits",hits));
            }
            byte[] bytes=json.writeValueAsBytes(result);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{
            var search=new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true,"music","staging");
            for(String root:List.of(first,second)){
                var record=(Map<?,?>)search.detail(trace,List.of(subject),"",root).get("trace");
                assertEquals(root,record.get("requestSpanId"));assertEquals(true,record.get("requestScopeConfirmed"));
                var spans=(List<?>)record.get("spans");assertEquals(1,spans.size());assertEquals(root,((Map<?,?>)spans.get(0)).get("parentId"));
            }
            assertTrue(closed.await(2,java.util.concurrent.TimeUnit.SECONDS),"Exhausted span snapshots must be closed");
            assertTrue(bodies.stream().filter(b->b.contains("query")).allMatch(b->b.contains("resource.attributes.service@name")&&b.contains("music")&&b.contains("resource.attributes.deployment@environment@name")&&b.contains("staging")));
            assertThrows(IllegalArgumentException.class,()->search.list(List.of(subject),"",null,0,"not-a-date",null,20,""));
        }finally{server.stop(0);}
    }
    @Test void proxyOrExpiredSnapshot404CannotMasqueradeAsAnEmptyIndex()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{String type=exchange.getRequestURI().getPath().equals("/missing-index")?"index_not_found_exception":"resource_not_found_exception";byte[] bytes=("{\"error\":{\"type\":\""+type+"\"}}").getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(404,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});server.start();
        try{var search=new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true);assertTrue(search.call("/missing-index",Map.of()).path("hits").path("hits").isEmpty());assertThrows(IllegalStateException.class,()->search.call("/wrong-endpoint",Map.of()));}
        finally{server.stop(0);}
    }
    @Test void partialShardResultsCannotBeReportedAsAnEmptySuccessfulQuery()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{byte[] bytes="{\"_shards\":{\"failed\":1},\"hits\":{\"hits\":[]}}".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});server.start();
        try{var search=new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true);assertThrows(IllegalStateException.class,()->search.call("/_search",Map.of()));}
        finally{server.stop(0);}
    }
    @Test void largeTraceContinuesPastTheFirstTwoHundredSpans()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var json=new ObjectMapper();var pages=new AtomicInteger();var bodies=new java.util.concurrent.CopyOnWriteArrayList<String>();
        String trace="11111111111111111111111111111111",rootId="1111111111111111",subject="a1111111-1111-1111-1111-111111111111",start=java.time.Instant.now().toString();
        server.createContext("/",exchange->{
            String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);bodies.add(body);Map<String,Object> response;
            if(exchange.getRequestURI().getPath().endsWith("point_in_time"))response=Map.of("pit_id","spans-pit");
            else if(body.contains("SPAN_KIND_SERVER"))response=Map.of("hits",Map.of("hits",List.of(Map.of("_source",Map.of("traceId",trace,"spanId",rootId,"startTime",start,ObservationSearch.SUBJECT,subject)))));
            else{
                int page=pages.incrementAndGet();var hits=new ArrayList<Object>();
                for(int n=page==1?0:200;n<(page==1?200:201);n++){String id=String.format("%016x",n+100);hits.add(Map.of("sort",List.of(start,id),"_source",Map.of("traceId",trace,"spanId",id,"parentSpanId",rootId,"startTime",start,"durationInNanos",123456,"span.attributes.db@system","mysql",ObservationSearch.SUBJECT,subject)));}
                response=Map.of("hits",Map.of("total",Map.of("value",201),"hits",hits));
            }
            byte[] bytes=json.writeValueAsBytes(response);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{
            var search=new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true);
            var first=search.detail(trace,List.of(subject));String cursor=(String)first.get("nextSpanCursor");assertFalse(cursor.isBlank());
            assertEquals(200,((List<?>)((Map<?,?>)first.get("trace")).get("spans")).size());
            var last=search.detail(trace,List.of(subject),cursor);assertEquals("",last.get("nextSpanCursor"));assertEquals(1,((List<?>)((Map<?,?>)last.get("trace")).get("spans")).size());
            assertTrue(bodies.stream().anyMatch(q->q.contains("search_after")&&q.contains("spans-pit")&&q.contains(subject)));
            assertThrows(IllegalArgumentException.class,()->search.detail("22222222222222222222222222222222",List.of(subject),cursor));
        }finally{server.stop(0);}
    }
    @Test void usesFixedIndexAndSnapshotCursorAndRejectsIncompletePurge()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var json=new ObjectMapper();var queries=new java.util.concurrent.CopyOnWriteArrayList<String>();var pages=new AtomicInteger();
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
