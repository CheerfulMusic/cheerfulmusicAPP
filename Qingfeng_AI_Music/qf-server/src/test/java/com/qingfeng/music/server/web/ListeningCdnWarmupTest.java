package com.qingfeng.music.server.web;

import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListeningCdnWarmupTest {
    private final MediaCdnSigner cdn = new MediaCdnSigner(true, "https://cdn.example.test", "fixture", "", 600, "0", "qingfeng/audio/", "");
    @Test void backgroundWarmupDoesNotBlockRegistrationAndDeduplicatesTheClip() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var done = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var warmup = new ListeningCdnWarmup(cdn, true, uri -> {
            assertEquals("cdn.example.test", uri.getHost());
            assertTrue(uri.getPath().startsWith("/" + GuestAudioPreviews.PREFIX));
            calls.incrementAndGet(); entered.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            done.countDown(); return true;
        })) {
            assertTimeoutPreemptively(Duration.ofMillis(300), () -> warmup.warm("a".repeat(64)));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            warmup.warm("a".repeat(64)); assertEquals(1, calls.get());
            release.countDown(); assertTrue(done.await(2, TimeUnit.SECONDS));
            warmup.warm("a".repeat(64)); assertEquals(1, calls.get());
        } finally { release.countDown(); }
    }
    @Test void disabledInvalidAndOriginalKeysNeverReachTheNetwork() {
        var calls = new AtomicInteger();
        try (var off = new ListeningCdnWarmup(cdn, false, uri -> { calls.incrementAndGet(); return true; });
             var on = new ListeningCdnWarmup(cdn, true, uri -> { calls.incrementAndGet(); return true; })) {
            off.warm("a".repeat(64)); on.warm("../original.mp3"); on.warm(null); on.warm("oss:original.mp3");
            assertEquals(0, calls.get());
        }
    }
    @Test void failedWarmupCannotEscapeToTheSaveCallerOrRetryInATightLoop() throws Exception {
        var calls = new AtomicInteger(); var attempted = new CountDownLatch(1);
        try (var warmup = new ListeningCdnWarmup(cdn, true, uri -> {
            calls.incrementAndGet(); attempted.countDown(); throw new IllegalStateException("fixture failure");
        })) {
            assertDoesNotThrow(() -> warmup.warm("a".repeat(64)));
            assertTrue(attempted.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 20; i++) warmup.warm("a".repeat(64));
            assertEquals(1, calls.get());
        }
    }
    @Test void slowCdnCannotCreateAnUnboundedQueue() throws Exception {
        var release = new CountDownLatch(1); var entered = new CountDownLatch(1); var completed = new CountDownLatch(17);
        var calls = new AtomicInteger();
        try (var warmup = new ListeningCdnWarmup(cdn, true, uri -> {
            calls.incrementAndGet(); entered.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            completed.countDown(); return true;
        })) {
            warmup.warm("0".repeat(64)); assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 1; i <= 100; i++) warmup.warm(String.format("%064x", i));
            release.countDown(); assertTrue(completed.await(3, TimeUnit.SECONDS));
            assertEquals(17, calls.get());
        } finally { release.countDown(); }
    }
    private HttpURLConnection response(int status, long length, String type, byte[] bytes) throws Exception {
        var response = mock(HttpURLConnection.class);
        when(response.getResponseCode()).thenReturn(status); when(response.getContentLengthLong()).thenReturn(length);
        when(response.getContentType()).thenReturn(type); when(response.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        return response;
    }
    @Test void readsTheWholeBoundedAudioBodyInsteadOfOnlyHead() throws Exception {
        var response = response(206, 4, "audio/mpeg", new byte[4]);
        assertTrue(ListeningCdnWarmup.read(response)); verify(response).getInputStream();
    }
    @Test void rejectsRedirectsHtmlOversizedAndTruncatedBodies() throws Exception {
        for (var response : new HttpURLConnection[] {
            response(302, 4, "audio/mpeg", new byte[4]), response(403, 4, "audio/mpeg", new byte[4]),
            response(200, 4, "text/html", new byte[4]), response(206, 2L * 1024 * 1024, "audio/mpeg", new byte[0]),
            response(206, 4, "audio/mpeg", new byte[2]) }) assertFalse(ListeningCdnWarmup.read(response));
    }
}
