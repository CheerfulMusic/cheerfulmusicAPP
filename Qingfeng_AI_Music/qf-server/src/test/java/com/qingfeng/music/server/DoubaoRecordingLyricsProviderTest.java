package com.qingfeng.music.server;
import com.qingfeng.music.infrastructure.provider.DoubaoRecordingLyricsProvider;
import com.qingfeng.music.lyrics.playback.AudioTranscriptionProvider;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
class DoubaoRecordingLyricsProviderTest {
    HttpServer server;DoubaoRecordingLyricsProvider provider;String body="",response="{}",code="20000000",path,requestId,resource,apiKey;int status=200;AtomicReference<String> saved=new AtomicReference<>();AtomicInteger posts=new AtomicInteger();
    @BeforeEach void start()throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{posts.incrementAndGet();path=e.getRequestURI().getPath();requestId=e.getRequestHeaders().getFirst("X-Api-Request-Id");resource=e.getRequestHeaders().getFirst("X-Api-Resource-Id");apiKey=e.getRequestHeaders().getFirst("X-Api-Key");body=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);e.getResponseHeaders().add("X-Api-Status-Code",code);byte[] bytes=response.getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(status,bytes.length);try(var out=e.getResponseBody()){out.write(bytes);}});server.start();
        provider=new DoubaoRecordingLyricsProvider("local-private-test",URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),HttpClient.newHttpClient());
    }
    @AfterEach void stop(){server.stop(0);}
    AudioTranscriptionProvider.Audio audio(){return new AudioTranscriptionProvider.Audio("https://private-bucket.oss-cn-shenzhen.aliyuncs.com/test.mp3?signature=temporary","[Verse]\n城市慢慢安静下来",90,"audio/mpeg",null);}
    @Test void usesTheStandardV2ProtocolAndPersistsTheClientIdBeforePosting(){var result=provider.start(audio(),id->{assertEquals(0,posts.get());saved.set(id);});assertEquals("PENDING",result.state());assertEquals(saved.get(),requestId);assertEquals("volc.seedasr.auc",resource);assertEquals("local-private-test",apiKey);assertTrue(path.endsWith("/submit"));assertTrue(body.contains("\"show_utterances\":true"));assertTrue(body.contains("\"enable_ddc\":false"));assertTrue(body.contains("\"enable_itn\":false"));assertTrue(body.contains("hotwords"));assertFalse(body.contains("[Verse]"));assertFalse(result.candidate().contains("signature=temporary"));assertFalse(result.candidate().contains("local-private-test"));}
    @Test void queuedAndProcessingTasksOnlyPollTheExistingId(){code="20000002";assertEquals("PENDING",provider.poll("saved-task").state());assertEquals("saved-task",requestId);assertEquals("{}",body);assertTrue(path.endsWith("/query"));code="20000001";assertEquals("PENDING",provider.poll("saved-task").state());}
    @Test void readsActualWordMillisecondsAndDecoderDuration(){response="{\"audio_info\":{\"duration\":90000},\"result\":{\"utterances\":[{\"words\":[{\"text\":\"你好\",\"start_time\":2100,\"end_time\":4800}]}]}}";var result=provider.poll("saved-task");assertEquals("READY",result.state());assertEquals(2.1,result.words().get(0).start());assertEquals(4.8,result.words().get(0).end());assertEquals(90,result.durationSeconds());}
    @Test void plainSentenceTimingCannotBeTurnedIntoAuthoredWordTiming(){response="{\"result\":{\"utterances\":[{\"text\":\"你好\",\"start_time\":2000,\"end_time\":5000}]}}";assertEquals("REVIEW",provider.poll("saved-task").state());}
    @Test void lostSubmissionStillHasAClientIdAndDoesNotAutomaticallyRepost(){status=503;assertThrows(IllegalStateException.class,()->provider.start(audio(),saved::set));assertNotNull(saved.get());assertEquals(1,posts.get());status=200;code="20000001";assertEquals("PENDING",provider.poll(saved.get()).state());assertEquals(2,posts.get());assertTrue(path.endsWith("/query"));}
    @Test void knownAuthenticationFailureIsTerminalButNotFoundPollIsUncertain(){status=401;assertEquals("PROVIDER_401",assertThrows(AudioTranscriptionProvider.Rejected.class,()->provider.start(audio(),saved::set)).code);status=200;code="45000092";assertThrows(IllegalStateException.class,()->provider.poll(saved.get()));}
    @Test void aChangedApiKeyHasADifferentFrozenProviderIdentity(){var other=new DoubaoRecordingLyricsProvider("other-private-key");assertNotEquals(provider.providerId(),other.providerId());assertTrue(provider.usesTranscriptMatching());assertFalse(provider.supportsAlignment());assertEquals(14400,provider.resultWaitSeconds());}
    @Test void ignoresEnglishSpaceSeparatorsButKeepsInvalidMeaningfulTokensForQualityRejection(){
        response="{\"result\":{\"utterances\":[{\"words\":[{\"text\":\"after\",\"start_time\":2000,\"end_time\":3000},{\"text\":\" \",\"start_time\":-1,\"end_time\":-1},{\"text\":\"midnight\",\"start_time\":-1,\"end_time\":-1}]}]}}";
        var result=provider.poll("saved-task");assertEquals(2,result.words().size());assertEquals(-.001,result.words().get(1).start());
    }
}
