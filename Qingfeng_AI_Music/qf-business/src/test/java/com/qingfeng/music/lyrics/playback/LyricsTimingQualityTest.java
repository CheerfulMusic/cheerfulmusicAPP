package com.qingfeng.music.lyrics.playback;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class LyricsTimingQualityTest {
    private PlaybackLyrics.Word w(String text,double start,double end){return new PlaybackLyrics.Word(text,start,end);}
    @Test void sectionsAreDataAndRepeatedLinesRemainSeparate(){assertEquals(List.of("第一句","重复句","重复句"),LyricsTimingQuality.originalLines("[Verse 1 - soft]\n第一句\nchorus\n重复句\n重复句"));}
    @Test void doesNotRepairInvalidTimesBySortingOrDroppingWords(){
        assertFalse(LyricsTimingQuality.validTimes(List.of(w("晚",5,6),w("早",2,3)),20));
        assertFalse(LyricsTimingQuality.validTimes(List.of(w("越界",2,30)),20));
        assertFalse(LyricsTimingQuality.validTimes(List.of(w("非法",Double.NaN,6)),20));
        assertFalse(LyricsTimingQuality.validTimes(List.of(w("文本",2,3)),0));
    }
    @Test void groupsOnlyObservedWordTimesUsingTheExactAuthoredText(){
        var result=LyricsTimingQuality.mapToOriginal(List.of(w("你",2,3),w("好",3.5,4),w("世界",8,10)),"[Verse]\n你好，\n世界！");
        assertEquals(2,result.size());assertEquals("你好，\n",result.get(0).text());assertEquals(2,result.get(0).start());assertEquals(4,result.get(0).end());assertEquals(8,result.get(1).start());
    }
    @Test void missingRepeatAndMergedUntimedBoundaryAreRejected(){
        assertFalse(LyricsTimingQuality.coversOriginal(List.of(w("重复句",2,3)),"重复句\n重复句"));
        assertTrue(LyricsTimingQuality.mapToOriginal(List.of(w("你好世界",2,10)),"你好\n世界").isEmpty());
    }
    @Test void recognitionCanRepeatOriginalLinesButNeverReplaceTheirSpelling(){
        assertEquals("你好\n世界\n你好",LyricsTimingQuality.recognizedOrder(List.of(w("你",2,3),w("好世界你好",4,8)),"你好\n世界").orElseThrow());
        assertTrue(LyricsTimingQuality.recognizedOrder(List.of(w("写错字",2,3)),"正确字").isEmpty());
    }
}
