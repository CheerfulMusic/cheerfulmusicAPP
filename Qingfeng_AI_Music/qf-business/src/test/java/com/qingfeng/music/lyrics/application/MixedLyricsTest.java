package com.qingfeng.music.lyrics.application;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MixedLyricsTest {
    static final String BOTH="晚风吹过窗前\n我把灯留到天亮\nI leave a light for you\nThe rain will bring you home";
    @Test void requiresActualSungPhrasesInBothLanguages() {
        assertTrue(MixedLyrics.matches(BOTH));
        assertTrue(MixedLyrics.matches("晚风吹过窗前 I leave a light for you\n我把灯留到天亮 The rain will bring you home"));
        assertFalse(MixedLyrics.matches("[Verse]\n晚风吹过窗前\n我把灯留到天亮\n[Chorus]\nLove"));
        assertFalse(MixedLyrics.matches("[主歌]\nI leave a light for you\nThe rain will bring you home"));
        assertFalse(MixedLyrics.matches("晚风吹过窗前\n我把灯留到天亮\nI love you\nI love you\nI love you"));
        assertFalse(MixedLyrics.matches("晚风吹过窗前\n我把灯留到天亮\nI LOVE YOU!\ni love you."));
        assertFalse(MixedLyrics.matches(BOTH+"\n"+String.join("\n",java.util.stream.IntStream.range(0,20).mapToObj(i->"今天的风仍然吹过"+i).toList())));
    }
}
