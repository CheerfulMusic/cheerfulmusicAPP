package com.qingfeng.music.server;
import com.qingfeng.music.infrastructure.provider.ArkAudioLyricsProvider;
import com.qingfeng.music.lyrics.playback.AudioTranscriptionProvider;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class ArkAudioLyricsProviderTest {
    HttpServer server;ArkAudioLyricsProvider provider;String response,requestBody;int status;AtomicReference<String> accepted=new AtomicReference<>();
    final ObjectMapper json=new ObjectMapper();
    String completed(){return json.writeValueAsString(Map.of("id","resp_test","status","completed","output",List.of(Map.of("type","message","content",List.of(Map.of("type","output_text","text","{\"complete\":true,\"lines\":[{\"text\":\"你好\",\"start\":2.1,\"end\":4.3}]}"))))));}
    @BeforeEach void start()throws Exception {
        status=200;response="data: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_test\"}}\n\ndata: {\"type\":\"response.completed\",\"response\":"+completed()+"}\n\n";
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{requestBody=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);byte[] bytes=response.getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(status,bytes.length);try(var out=e.getResponseBody()){out.write(bytes);}});server.start();
        provider=new ArkAudioLyricsProvider("private-local-key","model-test",URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),HttpClient.newHttpClient());
    }
    @AfterEach void stop(){server.stop(0);}
    AudioTranscriptionProvider.Audio audio(){return new AudioTranscriptionProvider.Audio("https://expired.example/old.mp3","你好",20,"audio/mpeg",()->new ByteArrayInputStream(new byte[]{1,2,3}));}
    @Test void submitsArchivedBytesAndSavesIdentityBeforeUsingTheResult(){
        var result=provider.start(audio(),accepted::set);assertEquals("resp_test",accepted.get());assertEquals("READY",result.state());assertEquals(2.1,result.words().get(0).start());
        assertTrue(requestBody.contains("data:audio/mpeg;base64,AQID"));assertFalse(requestBody.contains("expired.example"));assertFalse(result.candidate().contains("private-local-key"));
    }
    @Test void interruptedStreamPreservesTheAcceptedIdForGetOnlyRecovery(){response="data: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_test\"}}\n\n";assertThrows(IllegalStateException.class,()->provider.start(audio(),accepted::set));assertEquals("resp_test",accepted.get());response=completed();assertEquals("READY",provider.poll(accepted.get()).state());assertEquals("",requestBody);}
    @Test void truncatedOrMalformedOutputIsPrivateReviewMaterial(){
        assertEquals("REVIEW",provider.decode(json.readTree("{\"status\":\"incomplete\"}")).state());
        assertEquals("REVIEW",provider.decode(json.readTree("{\"status\":\"completed\",\"output\":[]}")).state());
    }
    @Test void knownRejectionAndUnknownTransportHaveDifferentSemantics(){status=403;response="{}";assertEquals("PROVIDER_403",assertThrows(AudioTranscriptionProvider.Rejected.class,()->provider.start(audio(),accepted::set)).code);assertNull(accepted.get());status=503;assertThrows(IllegalStateException.class,()->provider.start(audio(),accepted::set));}
    @Test void doesNotPayForAnUnverifiedDuration(){var a=audio();assertThrows(AudioTranscriptionProvider.Rejected.class,()->provider.start(new AudioTranscriptionProvider.Audio(a.url(),a.lyrics(),0,a.contentType(),a.source()),accepted::set));assertNull(requestBody);}
}
