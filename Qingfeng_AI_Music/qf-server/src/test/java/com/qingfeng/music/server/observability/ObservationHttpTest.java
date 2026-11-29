package com.qingfeng.music.server.observability;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ObservationHttpTest {
    @Test void aBodyThatStallsAfterHeadersHasADeadlineAndCancelsTheExchange() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var release=new CountDownLatch(1);var headers=new CountDownLatch(1);
        server.createContext("/",exchange->{
            exchange.sendResponseHeaders(200,0);exchange.getResponseBody().flush();headers.countDown();
            try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            finally{exchange.close();}
        });server.start();
        try {
            var client=HttpClient.newHttpClient();
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort())).build();
            var response=ObservationHttp.send(client,request,1024,Duration.ofMillis(400));
            assertTrue(headers.await(2,TimeUnit.SECONDS));
            assertTimeout(Duration.ofSeconds(2),()->assertThrows(IllegalStateException.class,()->ObservationHttp.await(response)));
            assertTrue(response.isCompletedExceptionally());
        } finally {release.countDown();server.stop(0);}
    }
    @Test void anOversizedChunkedBodyIsRejectedBeforeItCanAccumulate() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            exchange.sendResponseHeaders(200,0);
            try{exchange.getResponseBody().write(new byte[65536]);}catch(java.io.IOException cancelled){}
            finally{exchange.close();}
        });server.start();
        try {
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort())).build();
            assertThrows(IllegalStateException.class,()->ObservationHttp.await(ObservationHttp.send(HttpClient.newHttpClient(),request,1024,Duration.ofSeconds(2))));
        } finally {server.stop(0);}
    }
}
