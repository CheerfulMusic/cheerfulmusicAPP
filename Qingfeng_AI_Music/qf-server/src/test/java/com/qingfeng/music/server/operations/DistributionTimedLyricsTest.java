package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.lyrics.playback.PlaybackLyrics;
import com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DistributionTimedLyricsTest {
    private final PlaybackLyricsRepository timelines = mock(PlaybackLyricsRepository.class);
    private final LyricsPreparation queue = mock(LyricsPreparation.class);
    private final DistributionOrder.Recording recording = new DistributionOrder.Recording("work", "asset-v2", "歌曲", 2, null);
    private final DistributionTimedLyrics lyrics = new DistributionTimedLyrics(timelines, queue, true);

    @Test void exportsRealTimingWithChineseRepeatedLinesAndMinuteRounding() {
        when(timelines.find("asset-v2")).thenReturn(stored("READY", List.of(
                new PlaybackLyrics.Word("[Verse]\n第一句歌词\n", 12.350, 15),
                new PlaybackLyrics.Word("第一句歌词\n", 18.720, 21),
                new PlaybackLyrics.Word("English lyrics\n", 59.9996, 65),
                new PlaybackLyrics.Word("无效时间", Double.NaN, 80))));
        assertEquals("[00:12.350] 第一句歌词\r\n[00:18.720] 第一句歌词\r\n[01:00.000] English lyrics\r\n",
                new String(lyrics.text(recording), StandardCharsets.UTF_8));
        assertFalse(lyrics.get(recording).canPrepare());
        verifyNoInteractions(queue);
        verify(timelines, never()).claim(anyString(), any(), anyString());
    }

    @Test void neverSubstitutesAnotherRecordingOrCreatesTimingOnReadOrDownload() {
        when(timelines.find("asset-v1")).thenReturn(stored("READY", List.of(new PlaybackLyrics.Word("旧录音\n", 1, 2))));
        when(timelines.find("asset-v2")).thenReturn(Optional.empty());
        when(queue.canEnqueueRecording("work", "asset-v2")).thenReturn(true);
        assertEquals("NOT_REQUESTED", lyrics.get(recording).status());
        assertTrue(lyrics.get(recording).canPrepare());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> lyrics.text(recording)).getStatusCode().value());
        verify(timelines, never()).find("asset-v1");
        verify(queue, never()).enqueueRecording(anyString(), anyString());
    }

    @Test void explicitPreparationOnlyQueuesAndPendingRequestsAreIdempotent() {
        when(timelines.find("asset-v2")).thenReturn(Optional.empty());
        when(queue.canEnqueueRecording("work", "asset-v2")).thenReturn(true);
        when(queue.enqueueRecording("work", "asset-v2")).thenAnswer(invocation -> {
            when(timelines.find("asset-v2")).thenReturn(stored("PREPARING", List.of()));
            return true;
        });
        assertEquals("PREPARING", lyrics.prepare(recording).status());
        assertEquals("PREPARING", lyrics.prepare(recording).status());
        verify(queue, times(1)).enqueueRecording("work", "asset-v2");
    }

    @Test void missingEmptyAndUncertainTimingCannotBeDownloadedOrAutomaticallyRetried() {
        for (String status : List.of("READY", "EMPTY", "FAILED", "UNKNOWN", "PREPARING", "FETCHING")) {
            when(timelines.find("asset-v2")).thenReturn(stored(status, List.of()));
            assertFalse(lyrics.get(recording).canPrepare());
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> lyrics.text(recording)).getStatusCode().value());
        }
        verifyNoInteractions(queue);
        var disabled = new DistributionTimedLyrics(timelines, queue, false);
        when(timelines.find("asset-v2")).thenReturn(Optional.empty());
        assertFalse(disabled.get(recording).canPrepare());
        assertThrows(ResponseStatusException.class, () -> disabled.prepare(recording));
        verifyNoInteractions(queue);
    }

    @Test void downloadNameUsesSubmittedTitleAndRecordingVersionAndRemovesUnsafeCharacters() {
        var submission = mock(DistributionOrder.class);
        when(submission.recording()).thenReturn(recording);
        when(submission.draft()).thenReturn(DistributionOrder.Draft.initial("歌曲:测试/😀\r\n"));
        assertEquals("歌曲_测试_😀__-v2-时间轴歌词.txt", DistributionTimedLyrics.filename(submission));
    }

    private static Optional<PlaybackLyricsRepository.Stored> stored(String status, List<PlaybackLyrics.Word> words) {
        return Optional.of(new PlaybackLyricsRepository.Stored(status, words, "request", Instant.now()));
    }
}
