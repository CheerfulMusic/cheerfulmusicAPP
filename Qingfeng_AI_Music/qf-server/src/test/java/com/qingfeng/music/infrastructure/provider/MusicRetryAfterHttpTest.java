package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.generation.application.ResilientMusicProvider;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MusicRetryAfterHttpTest {
    @Test void allHttpDateFormatsHonorTheSameUtcDeadline() {
        Instant now=Instant.parse("2026-12-06T12:00:00Z");
        for (String date:List.of("Sun, 06 Dec 2026 12:00:31 GMT","Sunday, 06-Dec-26 12:00:31 GMT",
                "Sun Dec  6 12:00:31 2026")) {
            assertEquals(Duration.ofSeconds(31), RetryAfter.parse(date, now), date);
        }
        assertEquals(Duration.ZERO, RetryAfter.parse("Saturday, 25-Dec-76 00:00:00 GMT", now));
        assertNull(RetryAfter.parse("Saturday, 06-Dec-26 12:00:31 GMT", now));
    }

    @Test void bothAdaptersPreserveNumericAndDatedInstructionsAndKieBusinessRateLimits() throws Exception {
        var contentBody=new AtomicReference<String>("{\"code\":429}");
        var status=new AtomicInteger(429); var header=new AtomicReference<String>("181"); var calls=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",x->{calls.incrementAndGet();if(header.get()!=null)x.getResponseHeaders().set("Retry-After",header.get());
            byte[] content=contentBody.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);x.sendResponseHeaders(status.get(),content.length);x.getResponseBody().write(content);x.close();});server.start();
        try {
            var base=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var kie=new KieSunoMusicProvider("synthetic","V6",base,HttpClient.newHttpClient());
            var ace=new AceMusicProvider("synthetic",null,base.resolve("/v1/tasks"));
            var input=new MusicProvider.Request("song","test lyrics","pop","AUTO");
            for(var vendor:List.<MusicProvider>of(kie,ace)) {
                header.set("181");assertEquals(Duration.ofSeconds(181),assertThrows(MusicProvider.Rejected.class,()->vendor.submit(input,"test")).retryAfter());
                header.set(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(301)));
                var wait=assertThrows(MusicProvider.QueryRateLimited.class,()->vendor.query("t_"+"a".repeat(32))).retryAfter();
                assertTrue(wait.compareTo(Duration.ofSeconds(298))>=0&&wait.compareTo(Duration.ofSeconds(301))<=0);
                for(String bad:new String[]{null,"invalid","-4"}) { header.set(bad); var rejection=assertThrows(MusicProvider.Rejected.class,()->vendor.submit(input,"bad"));assertNull(rejection.retryAfter());assertEquals(60,ResilientMusicProvider.rateLimitSeconds(rejection.retryAfter())); }
            }
            status.set(200);header.set("241");assertEquals(Duration.ofSeconds(241),assertThrows(MusicProvider.Rejected.class,()->kie.submit(input,"body")).retryAfter());
            assertEquals(Duration.ofSeconds(241),assertThrows(MusicProvider.QueryRateLimited.class,()->kie.query("body-task")).retryAfter());assertEquals(12,calls.get());
            status.set(429);header.set("70");contentBody.set("{\"error\":{\"retry_after_sec\":241.2}}");
            assertEquals(Duration.ofSeconds(242),assertThrows(MusicProvider.Rejected.class,()->ace.submit(input,"longer-body")).retryAfter());
            header.set("301");assertEquals(Duration.ofSeconds(301),assertThrows(MusicProvider.QueryRateLimited.class,()->ace.query("t_"+"c".repeat(32))).retryAfter());
            header.set("123456789012345678901");
            assertEquals(ResilientMusicProvider.MANUAL_COOLDOWN,ResilientMusicProvider.rateLimitSeconds(
                    assertThrows(MusicProvider.Rejected.class,()->ace.submit(input,"beyond-clock")).retryAfter()));
            assertEquals(15,calls.get());
            assertEquals(61,ResilientMusicProvider.rateLimitSeconds(Duration.ofSeconds(60).plusMillis(1)));
            assertEquals(ResilientMusicProvider.MANUAL_COOLDOWN,ResilientMusicProvider.rateLimitSeconds(Duration.ofDays(31)));
        } finally {server.stop(0);}
    }
}
