package com.qingfeng.music.server.sharing;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.qingfeng.music.cover.api.SharedCoverAccess;
import com.qingfeng.music.media.api.MediaApi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SongShareVideosTest {
    @TempDir Path cache;

    @Test
    void acceptsOnlyTheFirstPartyHttpsMediaRedirect() throws Exception {
        String signedUrl = "https://media.cheerfulmusic.com/qingfeng/preview.mp3?auth_key=test";
        assertEquals(URI.create(signedUrl), PublicSongRenderMedia.mediaRedirect(signedUrl));
        for (String rejected : new String[] {
                "http://media.cheerfulmusic.com/preview.mp3",
                "https://media.cheerfulmusic.com.example/preview.mp3",
                "https://media.cheerfulmusic.com:8443/preview.mp3",
                "https://user@media.cheerfulmusic.com/preview.mp3",
                "//media.cheerfulmusic.com/preview.mp3",
                "https://media.cheerfulmusic.com/preview.mp3#fragment"
        }) {
            assertThrows(IOException.class, () -> PublicSongRenderMedia.mediaRedirect(rejected));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @EnabledIfEnvironmentVariable(named = "QF_TEST_SHARE_FFMPEG", matches = ".+")
    void rendersAndReusesPrivateMusicVideoAndStandaloneAudio(boolean loopback) throws Exception {
        String ffmpeg = System.getenv("QF_TEST_SHARE_FFMPEG");
        var source = testAudio();
        var media = mock(MediaApi.class);
        var audio = new MediaApi.Content(source.length, "audio/wav", "song.wav", () -> new ByteArrayInputStream(source));
        var publicId = "a".repeat(43);
        var publicMedia = loopback ? mock(PublicSongRenderMedia.class) : null;
        if (loopback) {
            when(publicMedia.audio(eq(publicId), any(Path.class))).thenReturn(audio);
            when(publicMedia.cover(eq(publicId), any(Path.class))).thenThrow(new IOException("Cover not available"));
        } else when(media.open("alice", "work", "asset")).thenReturn(audio);
        var asset = new MediaApi.Asset("asset", "work", "IMPORTED", "audio/wav", source.length, "sha", Instant.now());
        var shortCode = loopback ? publicId.substring(0, 22) : null;
        var song = new SongShareVideos.Song("一首歌 A Song", "原创艺人", loopback ? "cover" : null, publicId, shortCode);
        var origin = "https://cheerfulmusic.com";
        var store = new SongShareVideoStore(cache, null, "", "");
        var videos = new SongShareVideos(store, media, mock(SharedCoverAccess.class), ffmpeg, publicMedia, origin);
        try {
            var job = videos.submit("alice", "work", asset, song, 3_000);
            assertEquals(job.id(), videos.submit("alice", "work", asset, song, 3_000).id());
            awaitReady(videos, job.id());
            assertEquals("MISSING", videos.status("bob", "work", "asset", job.id()).state());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> videos.open("bob", "work", "asset", job.id(), false));

            Path exported = cache.resolve("sample.mp4");
            var content = videos.open("alice", "work", "asset", job.id(), false);
            assertEquals("video/mp4", content.contentType());
            try (var input = content.source().open()) { Files.copy(input, exported); }
            assertEquals("audio/mp4", videos.open("alice", "work", "asset", job.id(), true).contentType());
            var info = new ProcessBuilder(ffmpeg, "-hide_banner", "-i", exported.toString(), "-t", "0.01", "-f", "null", "-")
                    .redirectErrorStream(true).start();
            assertTrue(info.waitFor(20, TimeUnit.SECONDS));
            String streams = new String(info.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, info.exitValue(), streams);
            assertTrue(streams.contains("1080x1920"), streams);
            assertTrue(streams.contains("Duration: 00:00:15.00"), streams);
            assertTrue(streams.contains("Audio: aac"), streams);
            assertTrue(streams.contains("A Song"), streams);

            Path frame = cache.resolve("sample-frame.png");
            var extract = new ProcessBuilder(ffmpeg, "-v", "error", "-i", exported.toString(), "-frames:v", "1", frame.toString())
                    .redirectErrorStream(true).start();
            assertTrue(extract.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, extract.exitValue(), new String(extract.getInputStream().readAllBytes()));
            var image = ImageIO.read(frame.toFile());
            var qr = image.getSubimage(770, 1512, 204, 204);
            var pixels = qr.getRGB(0, 0, qr.getWidth(), qr.getHeight(), null, 0, qr.getWidth());
            var qrImage = new RGBLuminanceSource(qr.getWidth(), qr.getHeight(), pixels);
            var decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(qrImage)));
            assertEquals(origin + (shortCode == null ? "/song/" + publicId : "/s/" + shortCode), decoded.getText());
            var logo = image.getSubimage(98, 236, 82, 82);
            long logoRed = java.util.Arrays.stream(logo.getRGB(0, 0, 82, 82, null, 0, 82))
                    .filter(rgb -> (rgb >>> 16 & 255) > 204 && (rgb >>> 8 & 255) < 100 && (rgb & 255) < 105).count();
            assertTrue(logoRed > 1000, "Expected the red company symbol in the exported video");

            var restarted = new SongShareVideos(store, media, mock(SharedCoverAccess.class), ffmpeg, publicMedia, origin);
            try {
                assertEquals("READY", restarted.status("alice", "work", "asset", job.id()).state());
                assertEquals(job.id(), restarted.submit("alice", "work", asset, song, 3_000).id());
                awaitReady(restarted, job.id());
                if (loopback) {
                    verifyNoInteractions(media);
                    verify(publicMedia).audio(eq(publicId), any(Path.class));
                    verify(publicMedia).cover(eq(publicId), any(Path.class));
                } else verify(media).open(anyString(), anyString(), anyString());
            } finally {
                restarted.stop();
            }
        } finally {
            videos.stop();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QF_TEST_SHARE_FFMPEG", matches = ".+")
    void rendersTheEntireSongAsALandscapeMp4ForYoutube() throws Exception {
        String ffmpeg = System.getenv("QF_TEST_SHARE_FFMPEG");
        byte[] source = testAudio();
        var audio = new MediaApi.Content(source.length, "audio/wav", "song.wav", () -> new ByteArrayInputStream(source));
        var renderer = new SongShareVideoRenderer(ffmpeg);
        renderer.render(cache, audio, null, "完整歌曲", "Artist", null, 3_000, true);
        var info = new ProcessBuilder(ffmpeg, "-hide_banner", "-i", cache.resolve("video.mp4").toString(),
                "-t", "0.01", "-f", "null", "-").redirectErrorStream(true).start();
        assertTrue(info.waitFor(20, TimeUnit.SECONDS));
        String streams = new String(info.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, info.exitValue(), streams);
        assertTrue(streams.contains("1280x720"), streams);
        assertTrue(streams.contains("Audio: aac"), streams);
        assertTrue(streams.contains("Duration: 00:00:20."), streams);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QF_TEST_SHARE_FFMPEG", matches = ".+")
    void reusesUploadedShareCardAsTheEntireVideoFrame() throws Exception {
        String ffmpeg = System.getenv("QF_TEST_SHARE_FFMPEG");
        byte[] source = testAudio();
        var audio = new MediaApi.Content(source.length, "audio/wav", "song.wav", () -> new ByteArrayInputStream(source));
        var original = new BufferedImage(1080, 1920, BufferedImage.TYPE_INT_RGB);
        var graphics = original.createGraphics();
        try {
            graphics.setColor(new Color(250, 244, 233));
            graphics.fillRect(0, 0, 1080, 1920);
            graphics.setColor(new Color(151, 94, 68));
            graphics.fillRect(150, 344, 780, 780);
        } finally {
            graphics.dispose();
        }
        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(original, "png", png));
        new SongShareVideoRenderer(ffmpeg).renderCard(cache, audio, png.toByteArray(), "Song", "Artist", 0);
        Path frame = cache.resolve("first-frame.png");
        var extract = new ProcessBuilder(ffmpeg, "-v", "error", "-i", cache.resolve("video.mp4").toString(),
                "-frames:v", "1", frame.toString()).redirectErrorStream(true).start();
        assertTrue(extract.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, extract.exitValue(), new String(extract.getInputStream().readAllBytes()));
        var result = ImageIO.read(frame.toFile());
        assertEquals(original.getWidth(), result.getWidth());
        assertEquals(original.getHeight(), result.getHeight());
        assertPixelColor(original, result, 120, 500);
        assertPixelColor(original, result, 540, 720);
        assertPixelColor(original, result, 820, 1600);
    }

    private static void assertPixelColor(BufferedImage expected, BufferedImage actual, int x, int y) {
        var a = new Color(expected.getRGB(x, y));
        var b = new Color(actual.getRGB(x, y));
        assertTrue(Math.abs(a.getRed() - b.getRed()) <= 5 && Math.abs(a.getGreen() - b.getGreen()) <= 5
                && Math.abs(a.getBlue() - b.getBlue()) <= 5, "The encoded frame should preserve the card");
    }

    private static void awaitReady(SongShareVideos videos, String id) throws InterruptedException {
        for (int attempts = 0; attempts < 160; attempts++) {
            String state = videos.status("alice", "work", "asset", id).state();
            if (state.equals("READY")) return;
            assertEquals("PENDING", state);
            Thread.sleep(125);
        }
        fail("Video was not ready after 20 seconds");
    }

    private static byte[] testAudio() throws Exception {
        int sampleRate = 16_000;
        byte[] samples = new byte[sampleRate * 20 * 2];
        for (int index = 0; index < samples.length / 2; index++) {
            short value = (short) (Math.sin(index * 440 * 2 * Math.PI / sampleRate) * 2000);
            samples[index * 2] = (byte) value;
            samples[index * 2 + 1] = (byte) (value >>> 8);
        }
        try (var wav = new AudioInputStream(new ByteArrayInputStream(samples),
                new AudioFormat(sampleRate, 16, 1, true, false), samples.length / 2)) {
            var output = new ByteArrayOutputStream();
            AudioSystem.write(wav, AudioFileFormat.Type.WAVE, output);
            return output.toByteArray();
        }
    }
}
