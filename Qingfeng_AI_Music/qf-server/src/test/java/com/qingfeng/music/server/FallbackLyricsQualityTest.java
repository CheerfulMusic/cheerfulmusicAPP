package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.lyrics.application.FallbackLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.work.api.WorkApi;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A quality rejection must not silently bypass the editor through a second provider. */
class FallbackLyricsQualityTest {
    private static final WorkApi.Work WORK = new WorkApi.Work("offline-work", "妈妈", "生日", "门口的小碗",
        "想让她少操心", "民谣", "小碗", 0, Instant.now(), Instant.now());

    @ParameterizedTest @ValueSource(strings = {"LYRICS_QUALITY_NOT_MET", "LYRICS_QUALITY_UNVERIFIED",
        "LYRICS_PROVIDER_TIMEOUT", "LYRICS_PROVIDER_NETWORK_ERROR", "LYRICS_REQUEST_INTERRUPTED"})
    void qualityAndUncertainEditorialFailuresNeverStartTheQwenBackup(String code) {
        var primary = mock(LyricsWriter.class);
        var backup = mock(LyricsWriter.class);
        when(primary.isConfigured()).thenReturn(true); when(backup.isConfigured()).thenReturn(true);
        when(primary.write(WORK, "zh-CN")).thenThrow(new DomainException(code, "本次未交付歌词"));
        var writer = new FallbackLyricsWriter(primary, backup);
        var error = assertThrows(DomainException.class, () -> writer.write(WORK, "zh-CN"));
        assertEquals(code, error.code());
        verify(primary, times(1)).write(WORK, "zh-CN");
        verify(backup, never()).write(any(), anyString());
    }

    @Test void explicitPreGenerationRejectionStillAllowsOneConfiguredBackup() {
        var primary = mock(LyricsWriter.class);
        var backup = mock(LyricsWriter.class);
        when(primary.isConfigured()).thenReturn(true); when(backup.isConfigured()).thenReturn(true);
        when(primary.source()).thenReturn("OPENAI"); when(backup.source()).thenReturn("QWEN");
        when(primary.write(WORK, "zh-CN")).thenThrow(new DomainException("LYRICS_PROVIDER_REJECTED", "上游明确拒绝"));
        when(backup.write(WORK, "zh-CN")).thenReturn(new LyricsWriter.Draft("小碗", "[Chorus]\n妈，也留一瓣给自己"));
        var result = new FallbackLyricsWriter(primary, backup).write(WORK, "zh-CN");
        assertEquals("QWEN", result.source());
        verify(primary, times(1)).write(WORK, "zh-CN");
        verify(backup, times(1)).write(WORK, "zh-CN");
    }

    @Test void switchesFromGeminiThroughGptToQwenOnConfirmedRejections() {
        var gemini = mock(LyricsWriter.class);
        var gpt = mock(LyricsWriter.class);
        var qwen = mock(LyricsWriter.class);
        for (var provider : new LyricsWriter[]{gemini, gpt, qwen}) when(provider.isConfigured()).thenReturn(true);
        when(gemini.source()).thenReturn("GEMINI");
        when(gpt.source()).thenReturn("OPENAI");
        when(qwen.source()).thenReturn("QWEN");
        when(gemini.write(WORK, "zh-CN")).thenThrow(new DomainException("AI_PROVIDER_RATE_LIMITED", "额度已满"));
        when(gpt.write(WORK, "zh-CN")).thenThrow(new DomainException("LYRICS_PROVIDER_REJECTED", "上游明确拒绝"));
        when(qwen.write(WORK, "zh-CN")).thenReturn(new LyricsWriter.Draft("小碗", "[Chorus]\n妈，也留一瓣给自己"));

        var route = FallbackLyricsWriter.beforeAcceptance(gemini, FallbackLyricsWriter.beforeAcceptance(gpt, qwen));
        assertEquals("QWEN", route.write(WORK, "zh-CN").source());
        var calls = inOrder(gemini, gpt, qwen);
        calls.verify(gemini).write(WORK, "zh-CN");
        calls.verify(gpt).write(WORK, "zh-CN");
        calls.verify(qwen).write(WORK, "zh-CN");
    }

    @Test void aDraftWrittenByTheBackupIsRepairedByTheSameProviderOnly() {
        var primary = mock(LyricsWriter.class);
        var backup = mock(LyricsWriter.class);
        when(backup.source()).thenReturn("QWEN");
        var request = new LyricsWriter.SectionRepair(WORK, "zh-CN", "", "",
            new LyricsWriter.Draft("小碗", "[Verse]\n门口的小碗", null, "QWEN"), Map.of(1, "Chorus"));
        when(backup.repairSections(request)).thenReturn(Map.of(1, "妈，也留一瓣给自己"));
        assertEquals(Map.of(1, "妈，也留一瓣给自己"), new FallbackLyricsWriter(primary, backup).repairSections(request));
        verifyNoInteractions(primary);
        verify(backup).repairSections(request);
    }
}
