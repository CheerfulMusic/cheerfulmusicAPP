package com.qingfeng.music.server.payment;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class WeChatExchangeRatesHttpTest {
    static final class MutableClock extends Clock {
        volatile Instant now=Instant.now();
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return now;}
    }
    static byte[] quote(Instant now) {
        return ("{\"result\":\"success\",\"base_code\":\"USD\",\"rates\":{\"CNY\":7.2},\"time_last_update_unix\":"+now.getEpochSecond()+"}").getBytes(StandardCharsets.UTF_8);
    }
    static WeChatExchangeRates rates(HttpServer server,Clock clock) {
        return new WeChatExchangeRates(new ObjectMapper(),HttpClient.newHttpClient(),clock,
            URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),Duration.ofMillis(750));
    }
    @Test void failedFirstRequestRetriesAfterThirtySecondsRatherThanAnHour() throws Exception {
        var clock=new MutableClock();var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{int n=calls.incrementAndGet();byte[] bytes=quote(clock.instant());
            e.sendResponseHeaders(n==1?503:200,bytes.length);e.getResponseBody().write(bytes);e.close();});server.start();
        try {
            var rates=rates(server,clock);assertThrows(ResponseStatusException.class,rates::current);
            assertThrows(ResponseStatusException.class,rates::current);assertEquals(1,calls.get());
            clock.now=clock.now.plusSeconds(31);assertEquals(720,rates.current().convert(100));assertEquals(2,calls.get());
            assertEquals(720,rates.current().convert(100));assertEquals(2,calls.get());
        }finally{server.stop(0);}
    }
    @Test void stalledBodyHasATotalDeadlineAndParallelCustomersShareTheRequest() throws Exception {
        var release=new CountDownLatch(1);var ready=new CountDownLatch(1);var calls=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{calls.incrementAndGet();try {
            var bytes=quote(Instant.now());e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes,0,1);e.getResponseBody().flush();ready.countDown();
            release.await(5,TimeUnit.SECONDS);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{e.close();}});server.start();
        var workers=Executors.newFixedThreadPool(2);
        try {
            var rates=rates(server,Clock.systemUTC());var first=workers.submit(()->assertThrows(ResponseStatusException.class,rates::current));
            assertTrue(ready.await(2,TimeUnit.SECONDS));
            var second=workers.submit(()->assertThrows(ResponseStatusException.class,rates::current));
            first.get(3,TimeUnit.SECONDS);second.get(3,TimeUnit.SECONDS);assertEquals(1,calls.get());
        }finally{release.countDown();workers.shutdownNow();server.stop(0);}
    }
    @Test void warmCacheDoesNotWaitForRefreshAndAnExpiredRateIsNeverServed() throws Exception {
        var clock=new MutableClock();var original=clock.now;var calls=new AtomicInteger();
        var release=new CountDownLatch(1);var refreshing=new CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{try {
            if(calls.incrementAndGet()>1){refreshing.countDown();release.await(4,TimeUnit.SECONDS);}
            var bytes=quote(original);e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{e.close();}});server.start();
        try {
            var rates=rates(server,clock);rates.current();clock.now=original.plusSeconds(3601);
            assertTimeout(Duration.ofMillis(500),()->assertEquals(720,rates.current().convert(100)));
            assertTrue(refreshing.await(2,TimeUnit.SECONDS));
            assertTimeout(Duration.ofMillis(500),()->assertEquals(720,rates.current().convert(100)));
            clock.now=original.plus(Duration.ofHours(49));
            assertThrows(ResponseStatusException.class,rates::current);
        }finally{release.countDown();server.stop(0);}
    }
    @Test void oversizedBodyAndRedirectAreRejected() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var calls=new AtomicInteger();
        server.createContext("/",e->{calls.incrementAndGet();var bytes=new byte[65537];e.sendResponseHeaders(200,bytes.length);
            try{e.getResponseBody().write(bytes);}finally{e.close();}});server.start();
        try {assertThrows(ResponseStatusException.class,rates(server,Clock.systemUTC())::current);assertEquals(1,calls.get());}
        finally{server.stop(0);}
        var redirect=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        redirect.createContext("/",e->{e.getResponseHeaders().set("Location","/other");e.sendResponseHeaders(302,-1);e.close();});redirect.start();
        try{assertThrows(ResponseStatusException.class,rates(redirect,Clock.systemUTC())::current);}
        finally{redirect.stop(0);}
    }
}
