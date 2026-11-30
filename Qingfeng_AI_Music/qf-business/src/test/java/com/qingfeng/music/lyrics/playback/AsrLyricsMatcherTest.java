package com.qingfeng.music.lyrics.playback;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AsrLyricsMatcherTest {
    private List<PlaybackLyrics.Word> chars(String text){var words=new ArrayList<PlaybackLyrics.Word>();int i=0;for(int c:text.codePoints().toArray())words.add(new PlaybackLyrics.Word(new String(Character.toChars(c)),1+i,1.5+i++));return words;}
    @Test void preservesOriginalPunctuationAndObservedWordTimes(){var r=AsrLyricsMatcher.match("[Verse]\n城市慢慢安静下来，\n我们走在回家的路上。",chars("城市慢慢安静下来我们走在回家的路上"),60);assertTrue(r.ready());assertEquals("城市慢慢安静下来，\n",r.lines().get(0).text());assertEquals(1,r.lines().get(0).start());assertEquals(8.5,r.lines().get(0).end());}
    @Test void aSmallInternalRecognitionTypoDoesNotRewriteTheAuthorsLyrics(){var r=AsrLyricsMatcher.match("一付笑谈尽往矣\n回首往事皆成雨\n红尘的故事都忘了",chars("一副笑谈尽往矣回首往事皆成雨红尘的故事都忘了"),60);assertTrue(r.ready());assertTrue(r.lines().get(0).text().contains("一付"));assertTrue(r.textCoverage()>.9);}
    @Test void repeatedChorusesHaveIndependentObservedTimes(){var r=AsrLyricsMatcher.match("星光照亮回家的路\n晚风带来你的声音\n星光照亮回家的路",chars("星光照亮回家的路晚风带来你的声音星光照亮回家的路"),60);assertTrue(r.ready());assertEquals(3,r.lines().size());assertTrue(r.lines().get(2).start()>r.lines().get(0).end());}
    @Test void missingAnEntireRepeatNeverUsesTheOtherRepeatsTime(){var r=AsrLyricsMatcher.match("星光照亮回家的路\n晚风带来你的声音\n星光照亮回家的路",chars("星光照亮回家的路晚风带来你的声音"),60);assertFalse(r.ready());assertTrue(r.lines().isEmpty());}
    @Test void anEnglishWordCannotBeSplitToInventALineBoundary(){var r=AsrLyricsMatcher.match("Hello\nworld",List.of(new PlaybackLyrics.Word("Helloworld",2,5)),30);assertFalse(r.ready());assertEquals("WORD_STRADDLES_LINE_BOUNDARY",r.reason());}
    @Test void englishWordsRetainTheirActualBoundaries(){var r=AsrLyricsMatcher.match("After midnight\nI keep falling for your lies",List.of(new PlaybackLyrics.Word("After",2,3),new PlaybackLyrics.Word("midnight",3.1,4),new PlaybackLyrics.Word("I",6,6.2),new PlaybackLyrics.Word("keep",6.3,6.6),new PlaybackLyrics.Word("falling",6.7,7.2),new PlaybackLyrics.Word("for",7.3,7.5),new PlaybackLyrics.Word("your",7.6,7.8),new PlaybackLyrics.Word("lies",7.9,9)),30);assertTrue(r.ready());assertEquals(6,r.lines().get(1).start());assertEquals(9,r.lines().get(1).end());}
    @Test void unrelatedOrReorderedRecognitionAndInvalidTimesNeedReview(){assertFalse(AsrLyricsMatcher.match("星光照亮回家的路",chars("完全无关的错误文本"),60).ready());assertFalse(AsrLyricsMatcher.match("Hello",List.of(new PlaybackLyrics.Word("Hello",5,4)),60).ready());}
    @Test void aTinyBoundaryOmissionUsesOnlyTheFirstActuallyObservedWordForSentenceDisplay(){
        String original="我是流浪的诗人\n把孤独当做旅程\n不知去路不求掌声\n随风带我走过一生\n若命运于我失衡\n我便和苦难共生";
        var result=AsrLyricsMatcher.match(original,chars(original.replace("我是","").replace("\n","")),90);
        assertTrue(result.ready());assertEquals(2,result.omittedBoundaryCharacters());assertEquals(1,result.lines().get(0).start());assertEquals("我是流浪的诗人\n",result.lines().get(0).text());
    }
    @Test void aMissingChineseVocalTailDoesNotInventItsEndTime(){
        var result=AsrLyricsMatcher.match("再提笔咦\n红尘的故事都忘了\n说书人已不再年少\n那残碑谁还在寻找\n斩不断恩怨和纷扰",chars("再提笔红尘的故事都忘了说书人已不再年少那残碑谁还在寻找斩不断恩怨和纷扰"),90);
        assertTrue(result.ready());assertEquals(1,result.omittedBoundaryCharacters());assertEquals(3.5,result.lines().get(0).end());
    }
    @Test void anEntireMissingShortLineNeedsReviewRatherThanIndexingAnUnmappedCharacter(){
        var result=AsrLyricsMatcher.match("星光照亮回家的路\n啊\n晚风带来你的声音\n我们一直走在路上\n把孤独当做旅程",chars("星光照亮回家的路晚风带来你的声音我们一直走在路上把孤独当做旅程"),90);
        assertFalse(result.ready());
    }
    @Test void editorialSeparatorLinesAreNotSungLyrics(){
        var result=AsrLyricsMatcher.match("[Chorus]\nAfter midnight\n-------------------",List.of(new PlaybackLyrics.Word("After",1,2),new PlaybackLyrics.Word("midnight",2,3)),30);
        assertTrue(result.ready());assertEquals(1,result.lines().size());
    }
}
