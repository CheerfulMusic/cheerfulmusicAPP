package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionOrder.Attachment;
import com.qingfeng.music.distribution.DistributionRepository.Binary;
import com.qingfeng.music.media.api.MediaApi.Content;
import com.qingfeng.music.common.exception.DomainException;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class DistributionAudioDownloadsTest {
    @TempDir Path staging;

    @Test void preservesOriginalBytesWhenTheRequestedFormatAlreadyMatches() throws Exception {
        var downloads = new DistributionAudioDownloads(staging, "missing-encoder");
        byte[] original = wav();
        assertArrayEquals(original, bytes(downloads.convert(binary(original, "audio/wav"), "wav")));
        byte[] mp3 = { 'I', 'D', '3', 0 };
        assertArrayEquals(mp3, bytes(downloads.convert(binary(mp3, "audio/mpeg"), "mp3")));
        assertEmptyStaging();
    }

    @Test void producesPlayableMp3AndPcmWavAndRemovesTemporaryFiles() throws Exception {
        var downloads = new DistributionAudioDownloads(staging,
                System.getenv().getOrDefault("QF_EDITORIAL_TEST_FFMPEG", "ffmpeg"));
        var mp3 = downloads.convert(binary(wav(), "audio/wav"), "mp3");
        assertEquals("audio/mpeg", mp3.contentType());
        assertEquals("release-audio.mp3", mp3.filename());
        byte[] encoded = bytes(mp3);
        assertEquals("ID3", new String(encoded, 0, 3, java.nio.charset.StandardCharsets.US_ASCII));
        var decoded = downloads.convert(binary(encoded, "audio/mpeg"), "wav");
        assertEquals("audio/wav", decoded.contentType());
        assertEquals("release-audio.wav", decoded.filename());
        // Decode the MP3 back to WAV to verify real audio, not merely a changed suffix or MIME type.
        try (var audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(bytes(decoded)))) {
            assertEquals(44100, audio.getFormat().getSampleRate());
            assertEquals(2, audio.getFormat().getChannels());
            assertEquals(16, audio.getFormat().getSampleSizeInBits());
            assertTrue(audio.getFrameLength() >= 44000 && audio.getFrameLength() < 45000);
            assertTrue(audio.readAllBytes().length > 170000);
        }
        assertEmptyStaging();
    }

    @Test void rejectsInvalidAudioAndMissingEncoderWithoutLeavingFiles() throws Exception {
        var downloads = new DistributionAudioDownloads(staging,
                System.getenv().getOrDefault("QF_EDITORIAL_TEST_FFMPEG", "ffmpeg"));
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> downloads.convert(binary(new byte[128], "audio/mpeg"), "wav")).getStatusCode().value());
        var missing = new DistributionAudioDownloads(staging, staging.resolve("no-ffmpeg").toString());
        assertEquals("AUDIO_ENCODER_UNAVAILABLE", assertThrows(DomainException.class,
                () -> missing.convert(binary(wav(), "audio/wav"), "mp3")).code());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> downloads.convert(binary(wav(), "audio/wav"), "flac")).getStatusCode().value());
        assertEmptyStaging();
    }

    private void assertEmptyStaging() throws Exception {
        try (var files = Files.list(staging)) { assertEquals(0, files.count()); }
    }

    private static Binary binary(byte[] bytes, String type) { return new Binary(new Attachment("song", type), bytes); }
    private static byte[] bytes(Content content) throws Exception {
        try (var input = content.source().open()) { return input.readAllBytes(); }
    }

    private static byte[] wav() {
        int samples = 8000, dataSize = samples * 2;
        var buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes()).putInt(36 + dataSize).put("WAVEfmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000)
                .putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(dataSize);
        for (int i = 0; i < samples; i++) buffer.putShort((short) (10000 * Math.sin(2 * Math.PI * 440 * i / 8000)));
        return buffer.array();
    }
}
