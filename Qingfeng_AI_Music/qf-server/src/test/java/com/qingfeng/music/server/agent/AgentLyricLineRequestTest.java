package com.qingfeng.music.server.agent;

import com.qingfeng.music.agent.api.SongCard;
import com.qingfeng.music.agent.model.AgentJson;
import com.qingfeng.music.conversation.api.AgentMessage;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentLyricLineRequestTest {
    final SongCard song=new SongCard("work","泡水的碗","民谣","[Verse 1]\n\n厨房的灯 把影子拉得很长\n温水没过碗沿 泛起微凉\n[Chorus]\n平凡的日子 原来这么动听","","LYRICS_READY",null,1,"revision",null,null);
    @Test void screenshotPhrasesResolveTheFirstSungLineWithoutRewritingTheWholeSong() {
        for(String text:List.of("想让第一句更顺口/更有画面感","对该作品第一句进行押韵改写","请把当前作品第一句改得更顺口")){
            var request=AgentLyricLineRequest.resolve(text,song,List.of());
            assertNotNull(request,text);assertEquals("rewrite_lyric_line",request.plan().action());
            assertEquals(2,request.plan().args().get("lineIndex"));
            assertEquals("厨房的灯 把影子拉得很长",request.plan().args().get("original"));
            assertEquals("revision",request.plan().args().get("revisionId"));
        }
    }
    @Test void refusesToInferAnotherWorkOrOverrideDenialsAndDeferredActions() {
        for(String text:List.of("不要改写第一句","第一句不改","等我确认后改第一句","改《另外一首》的第一句","先聊聊第一句怎么改","改第一句然后生成音乐"))
            assertNull(AgentLyricLineRequest.resolve(text,song,List.of()),text);
    }
    @Test void preservesAudioSectionEditingAndDoesNotTreatASectionLineAsTheFirstSongLine() {
        for(String text:List.of("请修改当前歌曲的音频片段，替换副歌的第一句","重唱第一句","把副歌第一句改得顺口些","rewrite the first chorus line",
                "修改第一句音高","改第一句的伴奏","改第一句的旋律","把第一句的分镜改一下","polish the first line melody"))
            assertNull(AgentLyricLineRequest.resolve(text,song,List.of()),text);
    }
    @Test void informalFollowupUsesTheLastPreviewAndKeepsItsOriginalLineBinding() {
        var data=Map.of("workId","work","revisionId","revision","lineIndex",2,"original","厨房的灯 把影子拉得很长","replacement","厨房灯亮着 影子落在墙");
        var previous=new AgentMessage("preview","conversation",1,"assistant","TEXT","DONE",
            new tools.jackson.databind.ObjectMapper().writeValueAsString(Map.of("kind","lyric_edit","items",List.of(Map.of("data",data)))),null,Instant.EPOCH);
        var next=AgentLyricLineRequest.resolve("再口语一点",song,List.of(previous));
        assertEquals("厨房灯亮着 影子落在墙",next.plan().args().get("line"));
        assertEquals(data.get("original"),next.plan().args().get("original"));
        assertEquals("COLLOQUIAL",next.plan().args().get("mode"));
        assertNull(AgentLyricLineRequest.resolve("再口语一点",song,List.of()));
    }
}
