package com.qingfeng.music.server.web;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.media.api.MediaApi.Content;
import java.nio.file.*;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GuestListeningTest {
    @TempDir Path root;
    private final MediaCdnSigner cdn = new MediaCdnSigner(false, "", "", "", 60, "0", "qingfeng/audio/", "qingfeng/covers/");
    private String ffmpeg() { return System.getenv().getOrDefault("QF_EDITORIAL_TEST_FFMPEG", "ffmpeg"); }
    private Path sine(int seconds) throws Exception {
        Path file = root.resolve("original-" + seconds + ".wav");
        var process = new ProcessBuilder(ffmpeg(), "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "" + seconds, "-y", file.toString()).start();
        assertEquals(0, process.waitFor()); return file;
    }
    private Content content(Path file, AtomicInteger reads) throws Exception {
        return new Content(Files.size(file), "audio/wav", "song.wav", () -> { reads.incrementAndGet(); return Files.newInputStream(file); });
    }
    private double duration(Path file) throws Exception {
        String probe = Path.of(ffmpeg()).resolveSibling("ffprobe.exe").toString();
        if (!Files.isRegularFile(Path.of(probe))) probe = "ffprobe";
        var process = new ProcessBuilder(probe, "-v", "error", "-show_entries", "format=duration", "-of", "default=nw=1:nk=1", file.toString()).start();
        String result = new String(process.getInputStream().readAllBytes()).trim();
        assertEquals(0, process.waitFor()); return Double.parseDouble(result);
    }
    @AfterEach void clearRequest() { RequestContextHolder.resetRequestAttributes(); }
    @Test void firstPreviewStopsReadingTheOriginalAfterTheDecoderHasEnoughAudio() throws Exception {
        Path original=sine(180);var bytes=new java.util.concurrent.atomic.AtomicLong();
        var source=new com.qingfeng.music.media.api.MediaApi.Source(){
            public java.io.InputStream open(){throw new AssertionError("Use the non-draining preview stream");}
            public java.io.InputStream openForPreview()throws java.io.IOException{
                return new java.io.FilterInputStream(Files.newInputStream(original)){
                    public int read(byte[] b,int off,int length)throws java.io.IOException{int n=super.read(b,off,length);if(n>0)bytes.addAndGet(n);return n;}
                };
            }
        };
        try(var previews=new GuestAudioPreviews(root.resolve("streamed"),ffmpeg(),null,"",cdn)){
            long start=System.nanoTime();
            var response=previews.response("large",new Content(Files.size(original),"audio/wav","large.wav",source),null);
            assertEquals(200,response.getStatusCode().value());
            assertTrue(bytes.get()<Files.size(original)/3,"Preview must not download the complete recording");
            Path clip=root.resolve("streamed.mp3");try(var input=response.getBody().getInputStream()){Files.copy(input,clip);}
            assertTrue(duration(clip)>29&&duration(clip)<=30);
            System.out.println("LISTENING_STREAM_COLD_MS="+(System.nanoTime()-start)/1_000_000+" INPUT_BYTES="+bytes.get()+" ORIGINAL_BYTES="+Files.size(original));
        }
    }
    @Test void alreadyPreparedCloudClipsSkipRepeatedMetadataReadsAndNeverOpenTheOriginal() {
        var client=mock(com.aliyun.oss.OSS.class);when(client.doesObjectExist(anyString(),anyString())).thenReturn(true);
        var signer=new MediaCdnSigner(true,"https://cdn.example.test","key","",600,"0","qingfeng/audio/","");
        var content=new Content(100,"audio/mpeg","11111111-1111-4111-8111-111111111111.mp3",()->{throw new AssertionError("Do not download ready clips");});
        try(var previews=new GuestAudioPreviews(root,ffmpeg(),client,"bucket",signer)){
            assertEquals(302,previews.response("discover",content,null).getStatusCode().value());
            assertEquals(302,previews.response("share",content,"bytes=0-16").getStatusCode().value());
            verify(client,times(1)).doesObjectExist(eq("bucket"),anyString());
            verifyNoMoreInteractions(client);
        }
    }

    @Test void archivePreparationAlsoSchedulesCdnBodyWarmupWithoutOpeningAnExistingOriginal() {
        var client=mock(com.aliyun.oss.OSS.class);when(client.doesObjectExist(anyString(),anyString())).thenReturn(true);
        var signer=new MediaCdnSigner(true,"https://cdn.example.test","key","",600,"0","qingfeng/audio/","");
        var warmup=mock(ListeningCdnWarmup.class);
        var content=new Content(100,"audio/mpeg","11111111-1111-4111-8111-111111111111.mp3",()->{throw new AssertionError("No source download");});
        try(var previews=new GuestAudioPreviews(root,ffmpeg(),client,"bucket",signer,warmup)){
            previews.warm(content);
            verify(warmup,timeout(2000)).warm(matches("[a-f0-9]{64}"));
        }
    }

    @Test void derivativeIsActuallyUnderThirtySecondsAndRangesCannotReadTheOriginal() throws Exception {
        Path original = sine(45); var reads = new AtomicInteger();
        try (var previews = new GuestAudioPreviews(root.resolve("clips"), ffmpeg(), null, "", cdn)) {
            var response = previews.response("song-v1", content(original, reads), null);
            assertEquals(200, response.getStatusCode().value());
            Path clip = root.resolve("result.mp3");
            try (var input = response.getBody().getInputStream()) { Files.copy(input, clip); }
            assertTrue(duration(clip) <= 30); assertTrue(duration(clip) > 29);
            var partial = previews.response("song-v1", content(original, reads), "bytes=0-15");
            assertEquals(206, partial.getStatusCode().value());
            try (var input = partial.getBody().getInputStream()) { assertEquals(16, input.readAllBytes().length); }
            var beyond = previews.response("song-v1", content(original, reads), "bytes=" + (Files.size(clip) + 1) + "-");
            assertEquals(416, beyond.getStatusCode().value());
            assertEquals(1, reads.get());
        }
    }
    @Test void shortSongsStayShortAndEncodingFailureNeverReturnsOriginalBytes() throws Exception {
        Path original = sine(4);
        try (var previews = new GuestAudioPreviews(root.resolve("short"), ffmpeg(), null, "", cdn)) {
            var response = previews.response("short", content(original, new AtomicInteger()), null);
            Path clip = root.resolve("short.mp3");
            try (var input = response.getBody().getInputStream()) { Files.copy(input, clip); }
            assertTrue(duration(clip) < 5);
        }
        try (var broken = new GuestAudioPreviews(root.resolve("broken"), root.resolve("no-encoder").toString(), null, "", cdn)) {
            var error = assertThrows(ResponseStatusException.class, () -> broken.response("failed", content(original, new AtomicInteger()), null));
            assertEquals(503, error.getStatusCode().value());
        }
    }
    @Test void archivePrewarmDoesNotWaitForStorageAndReusesTheSameAssetAcrossPublicRoutes() throws Exception {
        Path original = sine(40); var reads = new AtomicInteger();
        var opened = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
        var content = new Content(Files.size(original), "audio/wav", "11111111-1111-4111-8111-111111111111.wav", () -> {
            reads.incrementAndGet(); opened.countDown();
            try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new java.io.IOException(interrupted); }
            return Files.newInputStream(original);
        });
        try (var previews = new GuestAudioPreviews(root.resolve("warm"), ffmpeg(), null, "", cdn)) {
            long started = System.nanoTime(); previews.warm(content);
            assertTrue((System.nanoTime() - started) / 1_000_000 < 500);
            assertTrue(opened.await(2, java.util.concurrent.TimeUnit.SECONDS)); release.countDown();
            assertEquals(200, previews.response("discover-route", content, null).getStatusCode().value());
            assertEquals(200, previews.response("share-route", content, null).getStatusCode().value());
            assertEquals(1, reads.get());
        } finally { release.countDown(); }
    }
    @Test void guestCookieIsNotLoginButVerifiedIdentityReceivesFullAudio() throws Exception {
        IdentityApi identity = mock(IdentityApi.class); JdbcTemplate db = mock(JdbcTemplate.class);
        try (var previews = new GuestAudioPreviews(root, ffmpeg(), null, "", cdn)) {
            var filter = new GuestListeningFilter(identity, db, previews);
            for (boolean verified : new boolean[] {false, true}) {
                when(identity.resolve("session")).thenReturn(Optional.of("creator"));
                when(db.queryForObject(anyString(), eq(Boolean.class), eq("creator"), eq("creator"), eq("creator"))).thenReturn(verified);
                var request = new MockHttpServletRequest("GET", "/api/public/discover/songs/song/1/audio");
                request.setServletPath(request.getRequestURI()); request.setCookies(new jakarta.servlet.http.Cookie("QF_SESSION", "session"));
                var response = new MockHttpServletResponse();
                filter.doFilter(request, response, (req, res) -> assertEquals(!verified, GuestListeningFilter.current(request) != null));
                assertTrue(response.getHeader("Vary").contains("Cookie"));
            }
        }
    }
    @Test void coversPrivateAudioAndDownloadsAreOutsidePreviewTransform() {
        assertFalse(GuestListeningFilter.publicAudio("/api/app/works/work/audio/asset"));
        assertFalse(GuestListeningFilter.publicAudio("/api/public/artists/id/songs/song/1/cover"));
        assertTrue(GuestListeningFilter.publicAudio("/api/public/artists/id/songs/song/1/profile-audio"));
        assertTrue(GuestListeningFilter.publicAudio("/api/public/gifts/" + "a".repeat(43) + "/audio"));
        assertTrue(GuestListeningFilter.publicAudio("/api/songs/" + "a".repeat(43) + "/audio"));
    }
    @Test void cdnDerivativeUsesSeparateNamespaceAndCannotSignArbitraryKeys() {
        var signer = new MediaCdnSigner(true, "https://media.example.com", "test-key", "", 60, "0", "qingfeng/audio/", "qingfeng/covers/");
        assertTrue(signer.listeningPreview("a".repeat(64)).orElseThrow().getPath().startsWith("/" + GuestAudioPreviews.PREFIX));
        assertTrue(signer.listeningPreview("../original").isEmpty());
    }

    @Test void realMvcAudioResponseAppliesPreviewBeforeRangeAndLeavesLoggedInAudioIntact() throws Exception {
        Path original = sine(40); var reads = new AtomicInteger();
        IdentityApi identity = mock(IdentityApi.class); JdbcTemplate db = mock(JdbcTemplate.class);
        when(identity.resolve(null)).thenReturn(Optional.empty());
        when(identity.resolve("account")).thenReturn(Optional.of("owner"));
        when(db.queryForObject(anyString(), eq(Boolean.class), eq("owner"), eq("owner"), eq("owner"))).thenReturn(true);
        try (var previews = new GuestAudioPreviews(root.resolve("http"), ffmpeg(), null, "", cdn)) {
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new TestAudio(content(original, reads)))
                    .addFilters(new GuestListeningFilter(identity, db, previews)).build();
            String path = "/api/public/discover/songs/song/1/audio";
            var guest = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).servletPath(path)).andReturn().getResponse();
            assertEquals(200, guest.getStatus()); assertTrue(guest.getContentAsByteArray().length < Files.size(original));
            var beyond = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).servletPath(path)
                    .header("Range", "bytes=" + (guest.getContentAsByteArray().length + 1) + "-")).andReturn().getResponse();
            assertEquals(416, beyond.getStatus());
            var full = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).servletPath(path)
                    .cookie(new jakarta.servlet.http.Cookie("QF_SESSION", "account"))).andReturn().getResponse();
            assertEquals(200, full.getStatus()); assertEquals(Files.size(original), full.getContentAsByteArray().length);
        }
    }
    @org.springframework.web.bind.annotation.RestController
    static class TestAudio {
        private final Content content;
        TestAudio(Content content) { this.content = content; }
        @org.springframework.web.bind.annotation.GetMapping("/api/public/discover/songs/song/1/audio")
        org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> audio(
                @org.springframework.web.bind.annotation.RequestHeader(value="Range", required=false) String range) {
            return AudioResponse.from(content, false, range);
        }
    }
}
