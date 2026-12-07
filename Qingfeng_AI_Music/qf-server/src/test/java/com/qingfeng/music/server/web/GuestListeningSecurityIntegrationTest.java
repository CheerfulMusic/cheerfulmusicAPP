package com.qingfeng.music.server.web;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:guest_listening;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=", "qingfeng.listening.guest-preview.enabled=true",
    "qingfeng.media.storage=local", "qingfeng.cdn.enabled=false", "qingfeng.oss.bucket="})
@ActiveProfiles("test")
@Import(GuestListeningSecurityIntegrationTest.Controllers.class)
class GuestListeningSecurityIntegrationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void previewEncoder(org.springframework.test.context.DynamicPropertyRegistry properties) {
        String executable = System.getenv("QF_VIDEO_TEST_FFMPEG");
        if (executable != null && !executable.isBlank())
            properties.add("qingfeng.video.ffmpeg", () -> executable);
    }
    @Value("${local.server.port}") int port;
    @Autowired FilterChainProxy security;
    @Test void securityChainGatesAudioBeforeAnySampleRedirect() {
        var filters = security.getFilterChains().stream().map(chain -> chain.getFilters())
            .filter(chain -> chain.stream().anyMatch(filter -> filter instanceof GuestListeningFilter)).findFirst().orElseThrow();
        List<String> types = filters.stream().map(filter -> filter.getClass().getSimpleName()).toList();
        assertTrue(types.indexOf("GuestListeningFilter") > types.indexOf("AuthorizationFilter"));
        assertTrue(types.indexOf("GuestListeningFilter") < types.indexOf("RecommendationOssFilter"));
    }
    @Test void unauthenticatedRealHttpCanOnlyReceiveDerivativeBytes() throws Exception {
        String url = "http://127.0.0.1:" + port + "/api/public/discover/songs/11111111-1111-4111-8111-111111111111/1/audio";
        var client = HttpClient.newHttpClient();
        var preview = client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, preview.statusCode(), new String(preview.body()).substring(0, Math.min(100, preview.body().length)));
        assertEquals("30", preview.headers().firstValue("X-QF-Audio-Preview").orElseThrow());
        assertTrue(preview.body().length < 33 * 8000 * 2);
        var range = client.send(HttpRequest.newBuilder(URI.create(url)).header("Range", "bytes=" + (preview.body().length + 1) + "-").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(416, range.statusCode());
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class Controllers { @Bean TestAudio listeningAudio() { return new TestAudio(); } }
    @RestController
    static class TestAudio {
        @GetMapping("/api/public/discover/songs/11111111-1111-4111-8111-111111111111/1/audio")
        ResponseEntity<Resource> audio(@RequestHeader(value="Range", required=false) String range) {
            int length = 33 * 8000 * 2;
            var bytes = ByteBuffer.allocate(44 + length).order(ByteOrder.LITTLE_ENDIAN);
            bytes.put("RIFF".getBytes()).putInt(36 + length).put("WAVEfmt ".getBytes()).putInt(16)
                .putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16)
                .put("data".getBytes()).putInt(length);
            byte[] content = bytes.array();
            return AudioResponse.from(new com.qingfeng.music.media.api.MediaApi.Content(content.length, "audio/wav",
                "11111111-1111-4111-8111-111111111111.wav", () -> new ByteArrayInputStream(content)), false, range);
        }
    }
}
