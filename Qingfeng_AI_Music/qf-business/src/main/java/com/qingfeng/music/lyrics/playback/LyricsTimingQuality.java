package com.qingfeng.music.lyrics.playback;

import java.util.*;
import java.util.regex.Pattern;

/** Reject incomplete/misordered results before PlaybackLyrics can sort or silently discard them. */
public final class LyricsTimingQuality {
    private LyricsTimingQuality() {}
    private static final Pattern HEADING=Pattern.compile("(?i)(?:\\[.{0,160}\\]|(?:verse|chorus|pre[- ]?chorus|bridge|intro|outro|hook|interlude|instrumental)(?:\\s*\\d+)?|(?:主歌|副歌|桥段|前奏|尾奏|间奏)\\s*\\d*)");
    public static List<String> originalLines(String text) {
        if(text==null)return List.of();
        return text.lines().map(String::strip).filter(s->!normalized(s).isEmpty()&&!HEADING.matcher(s).matches()).toList();
    }
    public static String normalized(String text) { return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]",""); }
    public static boolean validTimes(List<PlaybackLyrics.Word> words,double duration) {
        if(words==null||words.isEmpty()||words.size()>2000||!Double.isFinite(duration)||duration<=0||duration>1200)return false;
        double lastEnd=0;
        for(var w:words) {
            if(w==null||w.text()==null||w.text().isBlank()||w.text().length()>1000||!Double.isFinite(w.start())||!Double.isFinite(w.end())
                    ||w.start()<lastEnd-.05||w.end()<=w.start()||w.end()>duration+.1||w.end()-w.start()>40)return false;
            lastEnd=w.end();
        }
        return true;
    }
    /** Text coverage includes every occurrence, so a missing repeat is not hidden by set membership. */
    public static boolean coversOriginal(List<PlaybackLyrics.Word> words,String original) {
        return !mapToOriginal(words,original).isEmpty();
    }
    /** Only group observed word boundaries. Never split an utterance by inventing intermediate times. */
    public static List<PlaybackLyrics.Word> mapToOriginal(List<PlaybackLyrics.Word> words,String original) {
        var lines=originalLines(original);if(lines.isEmpty()||lines.size()>500||words.isEmpty())return List.of();
        var meaningful=words.stream().filter(w->!normalized(w.text()).isEmpty()).toList();
        var result=new ArrayList<PlaybackLyrics.Word>();int index=0;
        for(String line:lines) {
            String expected=normalized(line),found="";int first=index;
            while(index<meaningful.size()&&found.length()<expected.length()) {
                found+=normalized(meaningful.get(index++).text());if(!expected.startsWith(found))return List.of();
            }
            if(!found.equals(expected)||index==first)return List.of();
            result.add(new PlaybackLyrics.Word(line+"\n",meaningful.get(first).start(),meaningful.get(index-1).end()));
        }
        return index==meaningful.size()?List.copyOf(result):List.of();
    }
    /** Keep the author's exact spelling; recognition is only evidence of performed order. */
    public static Optional<String> recognizedOrder(List<PlaybackLyrics.Word> words,String original) {
        var lines=originalLines(original);if(lines.isEmpty()||words.isEmpty()||words.size()>2000)return Optional.empty();
        String recognized=words.stream().map(w->normalized(w.text())).collect(java.util.stream.Collectors.joining());
        var ordered=new ArrayList<String>();int offset=0;
        while(offset<recognized.length()) {
            String match=null;
            for(String line:lines)if(!normalized(line).isEmpty()&&recognized.startsWith(normalized(line),offset)
                    &&(match==null||normalized(line).length()>normalized(match).length()))match=line;
            if(match==null||ordered.size()>=500)return Optional.empty();
            ordered.add(match);offset+=normalized(match).length();
        }
        return Optional.of(String.join("\n",ordered));
    }
}
