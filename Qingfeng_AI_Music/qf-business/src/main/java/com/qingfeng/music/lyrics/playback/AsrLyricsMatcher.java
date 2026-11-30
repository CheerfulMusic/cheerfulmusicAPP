package com.qingfeng.music.lyrics.playback;

import java.util.*;

/** Match recognized characters to authored lines; all emitted times are existing ASR word boundaries. */
public final class AsrLyricsMatcher {
    private AsrLyricsMatcher() {}
    public record Match(List<PlaybackLyrics.Word> lines,double textCoverage,String reason,int omittedBoundaryCharacters){
        public Match(List<PlaybackLyrics.Word> lines,double textCoverage,String reason){this(lines,textCoverage,reason,0);}
        public boolean ready(){return reason==null&&!lines.isEmpty();}
    }
    private static Match review(String reason,double coverage){return new Match(List.of(),coverage,reason);}
    public static Match match(String original,List<PlaybackLyrics.Word> words,double duration){
        if(!LyricsTimingQuality.validTimes(words,duration))return review("INVALID_WORD_TIMING",0);
        var lines=LyricsTimingQuality.originalLines(original);if(lines.isEmpty()||lines.size()>500)return review("ORIGINAL_LYRICS_REQUIRED",0);
        var authored=new ArrayList<Integer>();var starts=new ArrayList<Integer>();var ends=new ArrayList<Integer>();
        for(String line:lines){
            int[] chars=LyricsTimingQuality.normalized(line).codePoints().toArray();if(chars.length==0||chars.length>400)return review("INVALID_AUTHORED_LINE",0);
            starts.add(authored.size());for(int c:chars)authored.add(c);ends.add(authored.size()-1);
        }
        var observed=new ArrayList<Integer>();var owners=new ArrayList<Integer>();var first=new HashMap<Integer,Integer>();var last=new HashMap<Integer,Integer>();
        for(int w=0;w<words.size();w++){
            int[] chars=LyricsTimingQuality.normalized(words.get(w).text()).codePoints().toArray();
            if(chars.length>0)first.put(w,observed.size());
            for(int c:chars){observed.add(c);owners.add(w);}
            if(chars.length>0)last.put(w,observed.size()-1);
        }
        int n=authored.size(),m=observed.size();
        if(n==0||m==0||n>6000||m>6000||(long)(n+1)*(m+1)>12_000_000)return review("MATCH_SIZE_LIMIT",0);
        if(Math.min(n,m)/(double)Math.max(n,m)<.85)return review("TRANSCRIPT_LENGTH_MISMATCH",0);
        int[] expected=authored.stream().mapToInt(Integer::intValue).toArray(),actual=observed.stream().mapToInt(Integer::intValue).toArray();
        int stride=m+1;byte[] trace=new byte[(n+1)*stride];int[] previous=new int[stride],current=new int[stride];
        for(int j=0;j<=m;j++){previous[j]=j;trace[j]=2;}
        for(int i=1;i<=n;i++){
            current[0]=i;trace[i*stride]=1;
            for(int j=1;j<=m;j++){
                int diagonal=previous[j-1]+(expected[i-1]==actual[j-1]?0:1),deletion=previous[j]+1,insertion=current[j-1]+1;
                if(diagonal<=deletion&&diagonal<=insertion){current[j]=diagonal;trace[i*stride+j]=0;}
                else if(deletion<=insertion){current[j]=deletion;trace[i*stride+j]=1;}
                else {current[j]=insertion;trace[i*stride+j]=2;}
            }
            int[] swap=previous;previous=current;current=swap;
        }
        int[] mapping=new int[n];Arrays.fill(mapping,-1);boolean[] exact=new boolean[n];int i=n,j=m,matches=0;
        while(i>0||j>0){
            byte move=trace[i*stride+j];
            if(i>0&&j>0&&move==0){mapping[i-1]=j-1;exact[i-1]=expected[i-1]==actual[j-1];if(exact[i-1])matches++;i--;j--;}
            else if(i>0&&(j==0||move==1))i--;else j--;
        }
        double coverage=matches/(double)Math.max(n,m);if(coverage<.90)return review("TRANSCRIPT_COVERAGE_LOW",coverage);
        var result=new ArrayList<PlaybackLyrics.Word>();int previousWord=-1,omitted=0;
        for(int line=0;line<lines.size();line++){
            int begin=starts.get(line),end=ends.get(line),correct=0;
            for(int p=begin;p<=end;p++)if(exact[p])correct++;
            int observedBegin=begin,observedEnd=end;
            while(observedBegin<=end&&mapping[observedBegin]<0)observedBegin++;
            while(observedEnd>=begin&&mapping[observedEnd]<0)observedEnd--;
            int missing=observedBegin-begin+end-observedEnd;
            // Sentence display can start at the first OBSERVED word after a tiny ASR omission.
            // Missing syllables receive no invented time; this is not a character-level karaoke alignment.
            boolean chineseLine=true;
            for(int p=begin;p<=end;p++)if(Character.UnicodeScript.of(expected[p])!=Character.UnicodeScript.HAN)chineseLine=false;
            boolean omittedVocalTail=missing==1&&observedBegin==begin&&observedEnd==end-1&&correct>=3
                    &&"咦吁啊哦呜嗯呀".indexOf(expected[end])>=0;
            boolean smallBoundaryOmission=chineseLine&&missing>0&&missing<=2&&coverage>=.95
                    &&(correct>=5&&correct>=(end-begin+1)*.70||omittedVocalTail);
            if(correct<Math.ceil((end-begin+1)*.80)&&!smallBoundaryOmission)return review("LINE_COVERAGE_LOW",coverage);
            if((mapping[begin]<0||mapping[end]<0)&&!smallBoundaryOmission)return review("LINE_BOUNDARY_MISSING",coverage);
            int from=owners.get(mapping[observedBegin]),to=owners.get(mapping[observedEnd]);
            if(from<=previousWord||mapping[observedBegin]!=first.get(from)||mapping[observedEnd]!=last.get(to))return review("WORD_STRADDLES_LINE_BOUNDARY",coverage);
            for(int p=from+1;p<=to;p++)if(words.get(p).start()-words.get(p-1).end()>10)return review("UNRESOLVED_GAP_INSIDE_LINE",coverage);
            result.add(new PlaybackLyrics.Word(lines.get(line)+"\n",words.get(from).start(),words.get(to).end()));previousWord=to;omitted+=missing;
        }
        if(!LyricsTimingQuality.validTimes(result,duration))return review("INVALID_LINE_TIMING",coverage);
        return new Match(List.copyOf(result),coverage,null,omitted);
    }
}
