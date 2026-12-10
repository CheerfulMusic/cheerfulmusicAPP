package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.settings.CreativePlan;
import com.qingfeng.music.work.api.WorkApi;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class LyricsLanguageRepairTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final String BOTH="晚风吹过窗前\n我把灯留到天亮\nI leave a light for you\nThe rain will bring you home";
    static LyricsWriter.SectionRepair input(){
        var work=new WorkApi.Work("offline","","","为朋友留灯","","folk","晚风",0,Instant.EPOCH,Instant.EPOCH);
        return new LyricsWriter.SectionRepair(work,"mixed","保留原句\n[Verse] → [Chorus]","旧歌词",
            new LyricsWriter.Draft("晚风","[Verse]\n纯中文的旧歌词",new CreativePlan("","Folk","","","","AUTO","窗前的灯"),"OFFLINE"),Map.of());
    }

    @ParameterizedTest @ValueSource(strings={"RETRY","UNKNOWN","STALE"})
    void queuedCorrectionCannotTriggerAnotherGenerationAndStillHonorsLeaseLoss(String reason){
        var calls=new AtomicInteger();
        var journal=new LyricsWireJournal(){
            public java.util.function.LongConsumer reserve(String provider,URI endpoint,long tokens){return ignored->{};}
            public Reply exchange(URI endpoint,String body,Transmission network){
                calls.incrementAndGet();throw new LyricsDispatchSignal(LyricsDispatchSignal.Reason.valueOf(reason),Duration.ZERO);
            }
        };
        var writer=new ChatLyricsWriter("offline","model",URI.create("http://127.0.0.1:1/"),HttpClient.newHttpClient(),null,Duration.ofSeconds(90),"GEMINI");
        try(var scope=AiModelUsage.open(journal)){
            if(reason.equals("STALE"))assertEquals(LyricsDispatchSignal.Reason.STALE,
                assertThrows(LyricsDispatchSignal.class,()->writer.correctMixedLanguage(input())).reason());
            else assertEquals(MixedLyrics.ERROR,assertThrows(DomainException.class,()->writer.correctMixedLanguage(input())).code());
        }
        assertEquals(1,calls.get());
    }
    @ParameterizedTest @ValueSource(strings={"OPENAI","BYTEPLUS","GEMINI","QWEN","PHOTO_GEMINI","PHOTO_QWEN","PHOTO_DOUBAO","PHOTO_BYTEPLUS"})
    void correctsUsingOneWireCallWithTheOriginalContext(String provider) throws Exception {
        var calls=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{try(exchange){
            var request=JSON.readTree(exchange.getRequestBody().readAllBytes());calls.incrementAndGet();
            String system=provider.equals("OPENAI")?request.path("instructions").asText():request.at("/messages/0/content").asText();
            assertTrue(system.contains(MixedLyrics.INSTRUCTION));
            assertTrue(system.contains("只输出完整歌词正文"));
            String material=provider.equals("OPENAI")?request.at("/input/0/content").asText():request.at("/messages/1/content").asText();
            assertTrue(material.contains("窗前的灯"));assertTrue(material.contains("旧歌词"));assertTrue(material.contains("保留原句"));
            Object response=provider.equals("OPENAI")?Map.of("status","completed","output",List.of(Map.of(
                "type","message","role","assistant","status","completed","content",List.of(Map.of("type","output_text","text",BOTH)))))
                :Map.of("choices",List.of(Map.of("finish_reason","stop","message",Map.of("role","assistant","content",BOTH))));
            byte[] bytes=JSON.writeValueAsBytes(response);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
        }});
        server.start();
        try{
            URI endpoint=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/");var client=HttpClient.newHttpClient();
            Function<LyricsWriter.SectionRepair,String> correct;
            if(provider.equals("OPENAI"))correct=new OpenAiLyricsWriter("offline","model",endpoint,client)::correctMixedLanguage;
            else if(provider.equals("BYTEPLUS"))correct=new BytePlusLyricsWriter("offline","model",endpoint,client)::correctMixedLanguage;
            else if(provider.startsWith("PHOTO_"))correct=new ChatPhotoLyricsWriter(provider.substring(6),"offline","model",endpoint,client)::correctMixedLanguage;
            else correct=new ChatLyricsWriter("offline","model",endpoint,client,null,Duration.ofSeconds(90),provider)::correctMixedLanguage;
            var saved=new HashMap<String,LyricsWireJournal.Reply>();
            var journal=new LyricsWireJournal(){
                public java.util.function.LongConsumer reserve(String name,URI url,long tokens){return ignored->{};}
                public Reply exchange(URI url,String body,Transmission network) throws java.io.IOException,InterruptedException {
                    if(!saved.containsKey(body))saved.put(body,network.send());return saved.get(body);
                }
            };
            try(var scope=AiModelUsage.open(journal)){
                assertEquals(BOTH,correct.apply(input()));
                assertEquals(BOTH,correct.apply(input()),"Queue replay must reuse the saved correction response");
            }
            assertEquals(1,calls.get());
        }finally{server.stop(0);}
    }

    @ParameterizedTest @ValueSource(ints={401,429,500,504})
    void rejectedCorrectionIsTerminalAndNeverResubmits(int status) throws Exception {
        var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{try(exchange){exchange.getRequestBody().readAllBytes();calls.incrementAndGet();exchange.sendResponseHeaders(status,-1);}});server.start();
        try{
            var writer=new ChatLyricsWriter("offline","model",URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),HttpClient.newHttpClient(),null,Duration.ofSeconds(90),"GEMINI");
            assertEquals(MixedLyrics.ERROR,assertThrows(DomainException.class,()->writer.correctMixedLanguage(input())).code());
            assertEquals(1,calls.get());
        }finally{server.stop(0);}
    }
}
