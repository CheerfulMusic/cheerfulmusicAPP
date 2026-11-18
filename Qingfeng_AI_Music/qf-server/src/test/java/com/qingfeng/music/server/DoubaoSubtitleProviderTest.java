package com.qingfeng.music.server;
import com.qingfeng.music.infrastructure.provider.DoubaoSubtitleProvider;
import com.qingfeng.music.lyrics.playback.AudioTranscriptionProvider;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
class DoubaoSubtitleProviderTest {
    HttpServer server;DoubaoSubtitleProvider provider;String response,body,path,authorization,type;
    @BeforeEach void start()throws Exception {
        response="{\"code\":0,\"id\":\"test-task\"}";server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{path=e.getRequestURI().toString();authorization=e.getRequestHeaders().getFirst("Authorization");type=e.getRequestHeaders().getFirst("Content-Type");body=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);byte[] bytes=response.getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,bytes.length);try(var out=e.getResponseBody()){out.write(bytes);}});server.start();
        provider=new DoubaoSubtitleProvider("local-app","local-token",URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),HttpClient.newHttpClient());
    }
    @AfterEach void stop(){server.stop(0);}
    AudioTranscriptionProvider.Audio audio(String lyrics){return new AudioTranscriptionProvider.Audio("ignored",lyrics,90,"audio/mpeg",()->new ByteArrayInputStream(new byte[]{1,2,3}));}
    @Test void alignmentUsesDedicatedAuthenticationAndMultipartAuthoredText(){var id=new AtomicReference<String>();provider.start(audio("[Verse]\n原始歌词"),id::set);assertEquals("align:test-task",id.get());assertTrue(path.startsWith("/api/v1/vc/ata/submit?"));assertTrue(path.contains("caption_type=singing"));assertTrue(path.contains("sta_punc_mode=3"));assertEquals("Bearer; local-token",authorization);assertTrue(type.startsWith("multipart/form-data;"));assertTrue(body.contains("name=\"audio-text\""));assertTrue(body.contains("原始歌词"));assertFalse(body.contains("[Verse]"));}
    @Test void recognitionUploadsArchivedBytesAndPollsTheSameDedicatedTask(){var id=new AtomicReference<String>();provider.start(audio(""),id::set);assertEquals("recognize:test-task",id.get());assertTrue(path.startsWith("/api/v1/vc/submit?"));assertEquals("audio/mpeg",type);response="{\"code\":2000,\"id\":\"test-task\"}";assertEquals("PENDING",provider.poll(id.get()).state());assertTrue(path.contains("blocking=0"));assertFalse(path.contains("/ata/"));}
    @Test void convertsObservedMillisecondsWithoutEstimatingMissingBoundaries(){response="{\"code\":0,\"id\":\"test-task\",\"utterances\":[{\"text\":\"你好\",\"start_time\":2000,\"end_time\":5000,\"words\":[{\"text\":\"你\",\"start_time\":2100,\"end_time\":2900},{\"text\":\"好\",\"start_time\":4100,\"end_time\":4800}]}]}";var result=provider.poll("align:test-task");assertEquals(2.1,result.words().get(0).start());assertEquals(4.8,result.words().get(1).end());assertTrue(result.words().get(1).text().endsWith("\n"));assertTrue(result.candidate().contains("utterances"));}
    @Test void permissionFailureIsDefiniteAndTaskMismatchIsNeverAttached(){response="{\"code\":1002}";assertEquals("SUBTITLE_1002",assertThrows(AudioTranscriptionProvider.Rejected.class,()->provider.start(audio("歌词"),id->{})).code);response="{\"code\":0,\"id\":\"other-task\"}";assertThrows(IllegalStateException.class,()->provider.poll("align:test-task"));}
    @Test void englishRecognitionKeepsTheFrozenLyricsLanguageEvenWhenNoTranscriptIsSent(){var a=audio("");provider.start(new AudioTranscriptionProvider.Audio(a.url(),"",a.duration(),a.contentType(),a.source(),"en-US"),id->{});assertTrue(path.contains("language=en-US"));assertFalse(body.contains("Hello"));}
}
