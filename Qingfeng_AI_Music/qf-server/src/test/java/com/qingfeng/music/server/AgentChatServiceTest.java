package com.qingfeng.music.server;

import com.qingfeng.music.agent.api.*;
import com.qingfeng.music.agent.application.*;
import com.qingfeng.music.conversation.api.AgentMessage;
import com.qingfeng.music.conversation.application.ConversationService;
import com.qingfeng.music.server.agent.AgentChatService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentChatServiceTest {
    final ConversationService conversations=mock(ConversationService.class);
    final AgentToolDispatcher tools=mock(AgentToolDispatcher.class);
    final AgentChatModel model=mock(AgentChatModel.class);
    final AgentSocialActions social=mock(AgentSocialActions.class);
    final List<AgentMessage> messages=new ArrayList<>();
    final Map<String,String> results=new HashMap<>();
    final SongCard song=new SongCard("work","妈妈","温暖民谣","原来的副歌","/audio/current","SUCCEEDED",null,1,"lyrics","asset",null);
    AgentChatService service;
    @BeforeEach void setup(){
        when(conversations.listRecentMessages(eq("owner"),eq("conversation"),anyInt())).thenAnswer(call->List.copyOf(messages));
        when(conversations.listMessagesBefore(eq("owner"),eq("conversation"),anyLong(),anyInt())).thenAnswer(call->messages.stream().filter(m->m.seq()<call.<Long>getArgument(2)).toList());
        when(conversations.listRecentActionMessages(eq("owner"),eq("conversation"),anyInt())).thenAnswer(call->List.copyOf(messages));
        when(conversations.historyPage(eq("owner"),eq("conversation"),isNull(),anyInt())).thenAnswer(call->new ConversationService.MessagePage(List.copyOf(messages),false,messages.isEmpty()?0:1,messages.size(),0));
        when(conversations.appendMessage(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),nullable(String.class))).thenAnswer(call->{
            var message=new AgentMessage(UUID.randomUUID().toString(),"conversation",messages.size()+1,call.getArgument(2),call.getArgument(3),call.getArgument(4),call.getArgument(5),call.getArgument(6),Instant.now());
            messages.add(message);return message;
        });
        when(tools.dispatch(eq(AgentTool.GET_CURRENT_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("m",song));
        when(tools.dispatch(eq(AgentTool.GENERATE_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("g",song));
        when(tools.dispatch(eq(AgentTool.GENERATE_LYRICS),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("l",song));
        AgentTurnStore store=new AgentTurnStore(){
            public Claim claim(String owner,String conversation,String key,String text,Runnable beforeInsert){if(!results.containsKey(key))beforeInsert.run();return new Claim(!results.containsKey(key),results.get(key),messages.size()+1);}
            public void complete(String owner,String conversation,String key,String result){results.put(key,result);}
        };
        service=new AgentChatService(conversations,tools,model,store,social).withCreationPricing(mock(com.qingfeng.music.credits.CreditsPricing.class),mock(com.qingfeng.music.credits.LyricFreeAllowance.class));
    }
    String key(){return UUID.randomUUID().toString();}
    @Test void firstLineFollowupExecutesABoundPreviewWithoutAnotherPlannerRound() {
        var app=app("rewrite_lyric_line");
        service.send("owner","conversation","想让第一句更顺口/更有画面感",key(),"zh-CN");
        var args=ArgumentCaptor.forClass(Map.class);
        verify(app).execute(anyString(),anyString(),eq("rewrite_lyric_line"),args.capture(),anyString(),anyString(),any());
        assertEquals("原来的副歌",args.getValue().get("line"));
        assertEquals("lyrics",args.getValue().get("revisionId"));
        verifyNoInteractions(model);
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
    }
    @Test void audioQueriesAndLegacyButtonsAlwaysUseTheRealListTool() {
        var app=app("list_audio");
        for(String text:List.of("查看音频","查看当前作品的音频版本","查看作品 145d7b8b-2851-4efb-af3e-6039e1f9e89c 的音频列表"))
            service.send("owner","conversation",text,key(),"zh-CN");
        verify(app,times(3)).execute(anyString(),anyString(),eq("list_audio"),anyMap(),anyString(),anyString(),any());
        verifyNoInteractions(model);
    }
    @Test void resultButtonUsesPersistedArgumentsAndSameRequestCannotRunTwice() {
        var app=app("list_audio");
        var command=com.qingfeng.music.server.agent.AgentResultCommand.command("查看音频版本","list_audio",Map.of("workId","owned"));
        var row=conversations.appendMessage("owner","conversation","assistant","TEXT","DONE",
            new ObjectMapper().writeValueAsString(Map.of("kind","video","commands",List.of(command))),null);
        String request=key(),text="#command:"+row.id()+":"+row.seq()+":0 查看音频版本";
        service.send("owner","conversation",text,request,"zh-CN");
        service.send("owner","conversation",text,request,"zh-CN");
        verify(app).execute(anyString(),anyString(),eq("list_audio"),eq(Map.of("workId","owned")),anyString(),anyString(),any());
        verifyNoInteractions(model);
    }
    @Test void legacyOrderButtonUsesTheOriginalItemAndMerchant() {
        var app = app("get_order");
        String id = key(), label = "核对订单 " + id;
        var item = Map.of("id", id, "data", Map.of("orderId", id, "provider", "stripe"));
        var command = Map.of("label", label, "kind", "send", "text", "查询订单 " + id + "，渠道 stripe");
        var row = conversations.appendMessage("owner", "conversation", "assistant", "TEXT", "DONE",
            new ObjectMapper().writeValueAsString(Map.of("kind", "orders", "items", List.of(item), "commands", List.of(command))), null);
        service.send("owner", "conversation", "#command:" + row.id() + ":" + row.seq() + ":0 " + label, key(), "zh-CN");
        verify(app).execute(anyString(), anyString(), eq("get_order"), eq(Map.of("orderId", id, "provider", "stripe")), anyString(), anyString(), any());
        verifyNoInteractions(model);
    }
    @Test void forgedResultReferenceCannotBecomeAnAction() {
        var app=app("list_audio");
        service.send("owner","conversation","#command:"+key()+":1:0 查看音频版本",key(),"zh-CN");
        verify(app,never()).execute(any(),any(),any(),any(),any(),any(),any());
        assertTrue(messages.get(messages.size()-1).contentJson().contains("AGENT_RESULT_CHANGED"));
        verifyNoInteractions(model);
    }
    @Test void adoptingAPreviewKeepsNumericVersionAndLineBindingThroughThePersistedCommand() {
        var app=app("apply_lyric_line");
        var bound=Map.<String,Object>of("workId","work","revisionId","lyrics","expectedVersion",1,"lineIndex",0,"original","原来的副歌","replacement","新的这一句");
        var command=com.qingfeng.music.server.agent.AgentResultCommand.command("采用这句","apply_lyric_line",bound);
        var row=conversations.appendMessage("owner","conversation","assistant","TEXT","DONE",
            new ObjectMapper().writeValueAsString(Map.of("kind","lyric_edit","commands",List.of(command))),null);
        service.send("owner","conversation","#command:"+row.id()+":"+row.seq()+":0 采用这句",key(),"zh-CN");
        verify(app).execute(anyString(),anyString(),eq("apply_lyric_line"),eq(bound),anyString(),anyString(),any());
        verifyNoInteractions(model);
    }
    String approval(){
        String id=new ObjectMapper().readTree(messages.get(messages.size()-1).contentJson()).path("creationQuote").path("id").asText();
        UUID.fromString(id);
        return id;
    }
    void acceptQuote(){String id=approval();service.send("owner","conversation","#approve:"+id,id,"zh-CN");}
    AgentApplicationActions app(String... names){
        var app=mock(AgentApplicationActions.class);
        when(app.capabilities()).thenReturn(Arrays.stream(names).map(n->new AgentApplicationActions.Capability(n,n,"",n.startsWith("list_")||n.startsWith("preview_")||n.equals("video_capabilities")?"read":"write")).toList());
        when(app.supports(anyString())).thenAnswer(c->Arrays.asList(names).contains(c.getArgument(0)));
        when(app.prepare(anyString(),anyString(),anyString(),anyMap(),any())).thenAnswer(c->c.getArgument(3));
        when(app.execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any())).thenAnswer(c->new AgentApplicationActions.Result("真实工具结果","result",List.of(),List.of(),c.getArgument(2)));
        AgentTurnStore store=new AgentTurnStore(){public Claim claim(String o,String c,String k,String t,Runnable beforeInsert){if(!results.containsKey(k))beforeInsert.run();return new Claim(!results.containsKey(k),results.get(k),messages.size()+1);}public void complete(String o,String c,String k,String r){results.put(k,r);}};
        service=new AgentChatService(conversations,tools,model,store,social,List.of(app)).withCreationPricing(mock(com.qingfeng.music.credits.CreditsPricing.class),mock(com.qingfeng.music.credits.LyricFreeAllowance.class));return app;
    }
    @Test void numberedCreativeMenuKeepsBriefAndRunsSelectedToolOnce() {
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",
                Map.of("choices", List.of("discuss","generate_lyrics","create_work")), "梦想、星光、中文男声"));
        var menu=service.send("owner","conversation","下一步呢？",key(),"zh-CN");
        assertTrue(menu.messages().get(0).contentJson().contains("2. 直接开始生成歌词"));
        String request=key();
        service.send("owner","conversation","2",request,"zh-CN");
        service.send("owner","conversation","2",request,"zh-CN");
        var args=ArgumentCaptor.forClass(Object.class);
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),args.capture(),eq("owner"),anyString());
        assertEquals("梦想、星光、中文男声",((AgentTool.GenerateLyricsArgs)args.getValue()).text());
        verify(model,times(1)).respond(any());
    }

    @Test void legacyMarkdownMenuBindsFirstOptionAndRetainsCreativeDirection(){
        messages.add(new AgentMessage("menu","conversation",1,"assistant","TEXT","DONE",new ObjectMapper().writeValueAsString(Map.of(
                "text","主题：梦想，空灵男声\n1. **直接开始生成歌词** —— 按这个方向写一版。\n2. **先建一个作品草稿** —— 保存设置。\n3. **继续聊聊细节** —— 深入讨论。")),null,Instant.now()));
        service.send("owner","conversation","1",key(),"zh-CN");
        var args=ArgumentCaptor.forClass(Object.class);
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),args.capture(),eq("owner"),anyString());
        assertTrue(((AgentTool.GenerateLyricsArgs)args.getValue()).text().contains("空灵男声"));
        verifyNoInteractions(model);
    }

    @Test void ambiguousPolishAfterBrainstormKeepsTheTopicAndAsksForTheTarget() {
        String command = "你先打磨一版歌词";
        var json = new ObjectMapper();
        for (var turn : List.of(
                List.of("user", "帮我构思一首歌，先聊聊这个灵感。 平凡的一天"),
                List.of("assistant", "可以聊聊清晨或夜晚，再决定歌词的方向。"),
                List.of("user", command),
                List.of("assistant", "对话理解暂时不可用，这一步没有发起新的业务操作。请稍后再试。"))) {
            conversations.appendMessage("owner","conversation",turn.get(0),"TEXT","DONE",json.writeValueAsString(Map.of("text",turn.get(1))),null);
        }
        service.send("owner", "conversation", command, key(), "zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),eq("owner"),anyString());
        assertTrue(messages.get(messages.size()-1).contentJson().contains("平凡的一天"));
        verifyNoInteractions(model);
    }

    @Test void polishingDoesNotUseAnOlderTopicAfterAnUnrelatedTurn() {
        when(tools.dispatch(eq(AgentTool.GET_CURRENT_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("m",null));
        var json = new ObjectMapper();
        for (var text : List.of("Help me brainstorm song ideas around this. An ordinary day", "查看积分"))
            conversations.appendMessage("owner","conversation","user","TEXT","DONE",json.writeValueAsString(Map.of("text",text)),null);
        var result = service.send("owner","conversation","你先打磨一版歌词",key(),"zh-CN");
        assertTrue(result.messages().get(result.messages().size()-1).contentJson().contains("打开想润色的歌词版本"));
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
        verifyNoInteractions(model);
    }

    @Test void explicitlySelectedLyricsArePolishedEvenAfterBrainstormingAnotherIdea() {
        conversations.appendMessage("owner","conversation","user","TEXT","DONE",
                new ObjectMapper().writeValueAsString(Map.of("text","Help me brainstorm song ideas around this. A different song")),null);
        service.send("owner","conversation","Please polish the current lyrics.",key(),"en");
        acceptQuote();
        var args = ArgumentCaptor.forClass(Object.class);
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),args.capture(),eq("owner"),anyString());
        var submitted = (AgentTool.GenerateLyricsArgs)args.getValue();
        assertEquals("rewrite", submitted.mode());
        assertEquals(song.revisionId(), submitted.revisionId());
        verifyNoInteractions(model);
    }

    @Test void aPlannerOutageDoesNotTurnItsChatReplyIntoAnAudioSubmission() {
        when(model.respond(any())).thenReturn(AgentChatModel.Plan.unavailable("对话理解暂时不可用。"));
        var result = service.send("owner","conversation","帮我生成一首毕业歌曲",key(),"zh-CN");
        assertTrue(result.messages().get(result.messages().size()-1).contentJson().contains("AGENT_CHAT_UNAVAILABLE"));
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }

    @Test void explicitRetryRetainsTheMenuBriefAfterFailedNumericSelection(){
        var json=new ObjectMapper();
        for(var row:List.of(Map.of("text","方向：梦与星光\n1. 直接开始生成歌词\n2. 继续聊聊细节"),
                Map.of("text","1"), Map.of("kind","progress","text","正在理解"),
                Map.of("text","还没有执行「新建草稿」。","errorCode","AGENT_INTENT_UNRESOLVED"))) {
            String role="1".equals(row.get("text"))?"user":"assistant";
            messages.add(new AgentMessage(key(),"conversation",messages.size()+1,role,"TEXT","DONE",json.writeValueAsString(row),null,Instant.now()));
        }
        service.send("owner","conversation","直接开始生成歌词",key(),"zh-CN");
        var args=ArgumentCaptor.forClass(Object.class);
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),args.capture(),eq("owner"),anyString());
        assertTrue(((AgentTool.GenerateLyricsArgs)args.getValue()).text().contains("梦与星光"));
        verifyNoInteractions(model);
    }

    @Test void staleMenuButtonCannotSelectTheSamePositionFromANewerMenu(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of("choices",List.of("generate_lyrics","discuss")),"梦想"));
        service.send("owner","conversation","有哪些选项？",key(),"zh-CN");
        String old=new ObjectMapper().readTree(messages.get(0).contentJson()).path("commands").get(0).path("text").asText();
        service.send("owner","conversation","另一个方向呢？",key(),"zh-CN");
        service.send("owner","conversation",old,key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
        assertTrue(messages.get(messages.size()-1).contentJson().contains("无法把这个编号"));
    }

    @Test void explicitLyricRequestRecoversFromEchoedIntentError(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"还没有执行「新写或改写歌词」。这一步与本条指令未能对应。"));
        service.send("owner","conversation","直接开始生成歌词",key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
        acceptQuote();
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),eq("owner"),anyString());
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void explicitMusicRequestExecutesEvenWhenModelOnlyPromises(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"我来创作一首热血歌曲。"));
        service.send("owner","conversation","帮我生成音乐，我想要的曲风是热血",key(),"zh-CN");
        acceptQuote();
        var args=ArgumentCaptor.forClass(Object.class);verify(tools).dispatch(eq(AgentTool.GENERATE_SONG),args.capture(),eq("owner"),anyString());
        assertTrue(((AgentTool.GenerateSongArgs)args.getValue()).text().contains("热血"));
    }
    @Test void lyricsRequestExecutesAndDisplaysActualCompleteLyrics(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"我来写歌词。"));
        service.send("owner","conversation","帮我写一首歌词，主题是最后一舞",key(),"zh-CN");
        verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),eq("owner"),anyString());
        assertTrue(messages.get(messages.size()-1).contentJson().contains("原来的副歌"));
    }
    @Test void pastedLyricsAreConfirmedThenSavedVerbatimWithoutGenerating(){
        var app=app("create_work","save_lyrics");String lyric="[Verse 1]\n为何多年以后\n[Chorus]\n热爱不需要加冕";
        service.send("owner","conversation",lyric,key(),"zh-CN");
        verify(app,never()).execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any());
        assertTrue(messages.get(messages.size()-1).contentJson().contains("pendingSteps"));
        service.send("owner","conversation","确认执行",key(),"zh-CN");
        var args=ArgumentCaptor.forClass(Map.class);verify(app).execute(eq("owner"),eq("conversation"),eq("save_lyrics"),args.capture(),anyString(),anyString(),any());
        assertEquals(lyric,args.getValue().get("lyrics"));verifyNoInteractions(model);
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void musicFollowupUsesPreviousUserLyricsAndReplayDoesNotResubmit(){
        var app=app("create_work","save_lyrics");String lyric="[Verse 1]\n为何多年以后\n[Chorus]\n我还在";
        messages.add(new AgentMessage("u","conversation",1,"user","TEXT","DONE",new ObjectMapper().writeValueAsString(Map.of("text",lyric)),null,Instant.now()));
        String request=key();service.send("owner","conversation","帮我生成音乐，我想要的曲风是热血",request,"zh-CN");
        service.send("owner","conversation","帮我生成音乐，我想要的曲风是热血",request,"zh-CN");
        acceptQuote();
        var args=ArgumentCaptor.forClass(Map.class);verify(app,times(1)).execute(eq("owner"),eq("conversation"),eq("save_lyrics"),args.capture(),anyString(),anyString(),any());
        assertEquals(lyric,args.getValue().get("lyrics"));verify(tools,times(1)).dispatch(eq(AgentTool.GENERATE_SONG),any(),eq("owner"),anyString());
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
    }
    @Test void plannerReceivesOrderedWorkReferencesAndBoundedEvidenceWhileTheDisplayedCardStaysComplete(){
        var json=new ObjectMapper();
        String excerpt="原始歌词🎵".repeat(100);
        var first=Map.of("id","work-b","title","同名歌","data",Map.of("workId","work-b","revisionId","r1","excerpt",excerpt,"sourceHash","full-hash"));
        var second=Map.of("id","work-a","title","同名歌","data",Map.of("workId","work-a","revisionId","r2"));
        String card=json.writeValueAsString(Map.of("kind","memory","items",List.of(first,second)));
        messages.add(new AgentMessage("list","conversation",1,"assistant","TEXT","DONE",card,null,Instant.now()));
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"记得。"));
        var reply=service.send("owner","conversation","刚刚列出了什么？",key(),"zh-CN");
        var context=ArgumentCaptor.forClass(AgentChatModel.Context.class);
        verify(model).respond(context.capture());
        var items=json.readTree(context.getValue().results()).get(0).path("items");
        assertEquals("work-b",items.get(0).path("workId").asText());
        assertEquals("r2",items.get(1).path("revisionId").asText());
        assertEquals(2,items.get(1).path("index").asInt());
        String snippet=items.get(0).path("excerpt").asText();
        assertEquals(320,snippet.codePointCount(0,snippet.length()));
        assertTrue(excerpt.startsWith(snippet));
        assertFalse(context.getValue().results().contains("full-hash"));
        assertEquals(card,reply.messages().get(0).contentJson());
    }
    @Test void selectingExplicitWorkReallyExecutesInsteadOfTrustingChat(){
        var app=app("select_work");when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"已打开作品"));
        String id=UUID.randomUUID().toString();service.send("owner","conversation","打开作品 "+id,key(),"zh-CN");
        verify(app).execute(eq("owner"),eq("conversation"),eq("select_work"),eq(Map.of("workId",id)),anyString(),anyString(),any());
    }
    @Test void ownedAudioCoverAndLyricSyncButtonsUseTheirExactTargetWithoutAPlanner(){
        var library=app("select_audio","select_cover","sync_playback_lyrics");
        String work=key(),asset=key(),cover=key();
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"请告诉我你的要求。"));
        service.send("owner","conversation","选择作品 "+work+" 的音频 "+asset,key(),"zh-CN");
        service.send("owner","conversation","选择作品 "+work+" 的封面 "+cover,key(),"zh-CN");
        service.send("owner","conversation","同步作品 "+work+" 音频 "+asset+" 的歌词时间轴",key(),"zh-CN");
        verify(library).execute(eq("owner"),eq("conversation"),eq("select_audio"),eq(Map.of("workId",work,"assetId",asset)),anyString(),anyString(),any());
        verify(library).execute(eq("owner"),eq("conversation"),eq("select_cover"),eq(Map.of("workId",work,"coverId",cover)),anyString(),anyString(),any());
        verify(library).execute(eq("owner"),eq("conversation"),eq("sync_playback_lyrics"),eq(Map.of("workId",work,"assetId",asset)),anyString(),anyString(),any());
        verifyNoInteractions(model);
    }
    @Test void aPlannerCannotUseAnotherOwnedIdForAnExplicitCurrentWorkEdit(){
        var library=app("rename_work");
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("rename_work",Map.of("workId","other","title","星星"),""));
        var result=service.send("owner","conversation","把当前作品改名为星星",key(),"zh-CN");
        verify(library,never()).execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any());
        assertTrue(result.messages().get(result.messages().size()-1).contentJson().contains("AGENT_LYRIC_TARGET_CHANGED"));
    }

    @Test void quickCreationShowsThePreparedPriceBeforeAskingForConfirmation(){
        var feature=app("start_quick_creation");
        when(model.respond(any())).thenReturn(plan("start_quick_creation"));
        when(feature.prepare(anyString(),anyString(),eq("start_quick_creation"),anyMap(),any()))
            .thenReturn(Map.of("workId","work","expectedVersion",2,"confirmationSummary","《春日》：歌词 2 积分，音乐 9 积分。"));
        var offer=service.send("owner","conversation","一键创作当前作品",key(),"zh-CN");
        var body=new ObjectMapper().readTree(offer.messages().get(offer.messages().size()-1).contentJson());
        assertTrue(body.path("text").asText().contains("歌词 2 积分，音乐 9 积分"));
        verify(feature,never()).execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any());
    }
    @Test void quickConfirmationUsesThePersistedCommercialReceiptExactlyOnce() {
        var app=app("start_quick_creation");
        var pricing=mock(com.qingfeng.music.credits.CreditsPricing.class);
        when(pricing.enabled()).thenReturn(true);
        var quotes=mock(com.qingfeng.music.server.web.app.CreationQuotes.class);
        var type=com.qingfeng.music.server.web.app.CreationQuotes.Action.QUICK;
        var receipt=key();
        var amount=Map.of(com.qingfeng.music.credits.CreationSpending.Item.LYRICS,0L,com.qingfeng.music.credits.CreationSpending.Item.MUSIC,5L);
        when(quotes.offerForConversation(eq(type),eq("owner"),eq("work"),anyString(),any(),isNull()))
                .thenReturn(new com.qingfeng.music.server.web.app.CreationQuotes.Offer(receipt,amount,5,Instant.now().plusSeconds(600)));
        when(quotes.confirmForConversation(eq(type),eq("owner"),eq("work"),anyString(),any(),isNull(),eq(receipt)))
                .thenReturn(new com.qingfeng.music.credits.CreationSpending(receipt,(o,w,k,i,c)->{}));
        when(app.prepare(anyString(),anyString(),eq("start_quick_creation"),anyMap(),any())).thenReturn(Map.of("workId","work","expectedVersion",2));
        when(model.respond(any())).thenReturn(plan("start_quick_creation"));
        service.withCreationPricing(pricing,mock(com.qingfeng.music.credits.LyricFreeAllowance.class)).withCommercialQuotes(quotes);
        var offer=service.send("owner","conversation","一键创作当前作品",key(),"zh-CN");
        assertTrue(offer.messages().get(offer.messages().size()-1).contentJson().contains("本次共 5 积分"));
        verify(app,never()).execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any());
        assertTrue(offer.messages().get(offer.messages().size()-1).contentJson().contains("#approve:"+receipt));
        String stale=key();
        assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->service.send("owner","conversation","#approve:"+stale,stale,"zh-CN"));
        service.send("owner","conversation","#approve:"+receipt,receipt,"zh-CN");
        service.send("owner","conversation","#approve:"+receipt,receipt,"zh-CN");
        verify(quotes).confirmForConversation(eq(type),eq("owner"),eq("work"),anyString(),any(),isNull(),eq(receipt));
        verify(app).execute(eq("owner"),eq("conversation"),eq("start_quick_creation"),anyMap(),anyString(),anyString(),any());
    }

    @Test void coverRequestActuallySubmitsToExistingCoverService(){
        var app=app("edit_cover");when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"已按小猫准备生成封面"));
        service.send("owner","conversation","帮我为当前作品设计封面，画面是一只小猫",key(),"zh-CN");
        verify(app).execute(eq("owner"),eq("conversation"),eq("edit_cover"),anyMap(),anyString(),anyString(),any());
    }
    @Test void mvQuoteContinuesIntoActualStoryboardPreviewWithoutSubmittingVideo(){
        var app=app("video_capabilities","preview_music_video");
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("preview_music_video",Map.of("shots",List.of(Map.of("prompt","故事开场"))),""));
        service.send("owner","conversation","根据当前歌曲帮我设计剧情 MV，先给我分镜方案和费用，再确认生成",key(),"zh-CN");
        verify(app).execute(eq("owner"),eq("conversation"),eq("preview_music_video"),anyMap(),anyString(),anyString(),any());
        var contexts=ArgumentCaptor.forClass(AgentChatModel.Context.class);verify(model).respond(contexts.capture());
        assertEquals(List.of("preview_music_video"),contexts.getValue().capabilities().stream().map(AgentApplicationActions.Capability::id).toList());
    }
    @Test void storyboardPlannerCannotStartAnotherOperationOrChangeTheQuotedAudio() {
        String preview="帮我设计当前歌曲的 MV，先给我分镜方案和费用，等我确认后再生成。 剧情短片";
        var video=app("video_capabilities","preview_music_video","create_music_video");
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan(null,Map.of(),"",List.of(
                new AgentChatModel.Step("preview_music_video",Map.of("assetId","other")),
                new AgentChatModel.Step("generate_song",Map.of()),new AgentChatModel.Step("create_music_video",Map.of()))));
        String key=key();
        service.send("owner","conversation",preview,key,"zh-CN");
        service.send("owner","conversation",preview,key,"zh-CN");
        var args=ArgumentCaptor.forClass(Map.class);
        verify(video).execute(eq("owner"),eq("conversation"),eq("preview_music_video"),args.capture(),eq(preview),anyString(),any());
        assertEquals(song.songId(),args.getValue().get("workId"));assertEquals(song.assetId(),args.getValue().get("assetId"));
        assertEquals(preview,args.getValue().get("starterBrief"));
        verify(model).respond(any());
        verify(video,never()).execute(anyString(),anyString(),eq("create_music_video"),anyMap(),anyString(),anyString(),any());
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void resolutionChoiceBindsTheShownStoryboardAndRequiresOneSeparateConfirmation(){
        var video=app("video_capabilities","preview_music_video","create_music_video");
        String work=key(),asset=key();
        var current=new SongCard(work,"歌曲","风格","歌词","/audio","SUCCEEDED",null,1,"revision",asset,null);
        when(tools.dispatch(eq(AgentTool.GET_CURRENT_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("m",current));
        var shots=List.of(Map.of("prompt","镜头从车窗移向海边","seconds",30));
        var data=Map.of("workId",work,"assetId",asset,"plan",Map.of("title","海边","ratio","9:16","shots",shots));
        var card=Map.of("kind","video_plan","action","preview_music_video","items",List.of(Map.of("data",data)));
        messages.add(new AgentMessage(key(),"conversation",1,"assistant","TEXT","DONE",new ObjectMapper().writeValueAsString(card),null,Instant.now()));
        when(video.prepare(anyString(),anyString(),eq("create_music_video"),anyMap(),any())).thenAnswer(call->{var args=new HashMap<String,Object>(call.<Map<String,Object>>getArgument(3));args.put("quotedCredits",60);return args;});
        String button=new AgentVideoResolution("720P",work,asset).command();
        var prompt=service.send("owner","conversation",button,key(),"zh-CN");
        var pending=new ObjectMapper().readTree(prompt.messages().get(prompt.messages().size()-1).contentJson());
        assertEquals("confirmation",pending.path("kind").asText(),pending::toString);
        var step=pending.path("pendingSteps").path(0);
        assertEquals("create_music_video",step.path("action").asText());
        assertEquals("720P",step.path("args").path("resolution").asText());
        assertEquals("9:16",step.path("args").path("ratio").asText());
        assertEquals("镜头从车窗移向海边",step.path("args").path("shots").path(0).path("prompt").asText());
        verify(video,never()).execute(anyString(),anyString(),anyString(),anyMap(),anyString(),anyString(),any());
        String receipt=approval();
        service.send("owner","conversation","#approve:"+receipt,receipt,"zh-CN");
        service.send("owner","conversation","#approve:"+receipt,receipt,"zh-CN");
        verify(video).execute(anyString(),anyString(),eq("create_music_video"),argThat(args->work.equals(args.get("workId"))&&asset.equals(args.get("assetId"))&&shots.equals(args.get("shots"))),eq(button),anyString(),any());
        var stale=new AgentVideoResolution("1080P",work,key()).command();
        var rejected=service.send("owner","conversation",stale,key(),"zh-CN");
        assertTrue(rejected.messages().get(rejected.messages().size()-1).contentJson().contains("音频版本已切换"));
        verifyNoInteractions(model);
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void shortReadOnlyContinuationAfterSelectingWorkKeepsStoryboardRequest(){
        var app=app("video_capabilities","preview_music_video");
        for(String text:List.of("根据当前歌曲设计 MV 分镜方案和费用","打开作品 "+UUID.randomUUID()))
            messages.add(new AgentMessage(UUID.randomUUID().toString(),"conversation",messages.size()+1,"user","TEXT","DONE",new ObjectMapper().writeValueAsString(Map.of("text",text)),null,Instant.now()));
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("preview_music_video",Map.of("shots",List.of(Map.of("prompt","故事开场"))),""));
        service.send("owner","conversation","需要",key(),"zh-CN");
        verify(app).execute(eq("owner"),eq("conversation"),eq("preview_music_video"),anyMap(),anyString(),anyString(),any());
        verify(model,times(1)).respond(any());
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void oldPastedLyricsAreNotReimportedAfterInterveningUserRequest(){
        var app=app("create_work","save_lyrics");
        for(String text:List.of("[Verse 1]\n旧的歌词\n[Chorus]\n旧歌","打开作品 "+UUID.randomUUID()))
            messages.add(new AgentMessage(UUID.randomUUID().toString(),"conversation",messages.size()+1,"user","TEXT","DONE",new ObjectMapper().writeValueAsString(Map.of("text",text)),null,Instant.now()));
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("generate_song",Map.of(),""));
        service.send("owner","conversation","生成音乐",key(),"zh-CN");
        verify(app,never()).execute(anyString(),anyString(),eq("save_lyrics"),anyMap(),anyString(),anyString(),any());
    }
    @Test void modelCannotClaimSavedStateWithoutToolEvidence(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"歌词已经生成好了，共62行。"));
        service.send("owner","conversation","刚才是什么情况",key(),"zh-CN");
        assertTrue(messages.get(messages.size()-1).contentJson().contains("还没有取得实际结果"));
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
    }
    @Test void executionProgressIsDurableExcludedFromPromptAndReplayDoesNotExecuteTwice(){
        service.withProgress(true);
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("generate_lyrics",Map.of("text","写歌词"),"开始写词"));
        String request=key();service.send("owner","conversation","写一首歌词",request,"zh-CN");
        long count=messages.stream().filter(m->m.contentJson().contains("\"kind\":\"progress\"")).count();
        assertEquals(3,count);
        int before=messages.size();service.send("owner","conversation","写一首歌词",request,"zh-CN");assertEquals(before,messages.size());
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"你好"));
        service.send("owner","conversation","你好",key(),"zh-CN");
        var contexts=ArgumentCaptor.forClass(AgentChatModel.Context.class);verify(model,times(2)).respond(contexts.capture());
        assertEquals("owner",contexts.getValue().execution().owner());
        assertTrue(contexts.getValue().history().stream().noneMatch(t->t.text().contains("正在理解")||t.text().contains("正在处理")||t.text().contains("本步骤已返回")));
        verify(tools,times(1)).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),eq("owner"),eq(request));
    }
    @Test void progressDoesNotBypassConfirmationOrClaimFailedToolSucceeded(){
        service.withProgress(true);when(model.respond(any())).thenReturn(plan("generate_song"));
        service.send("owner","conversation","帮妈妈准备一份生日惊喜",key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
        when(tools.dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString())).thenThrow(new com.qingfeng.music.common.exception.DomainException("GENERATION_FAILED","生成暂不可用"));
        acceptQuote();
        assertTrue(messages.stream().anyMatch(m->m.contentJson().contains("tool_started")));
        assertFalse(messages.stream().anyMatch(m->m.contentJson().contains("tool_finished")));
        assertTrue(messages.get(messages.size()-1).contentJson().contains("GENERATION_FAILED"));
    }
    @Test void epochResetReplacesHistoryAndResetsCursorInsteadOfKeepingPreviousSequence(){
        when(conversations.historyPage(eq("owner"),eq("conversation"),isNull(),anyInt())).thenReturn(new ConversationService.MessagePage(List.of(),false,0,0,5));
        when(conversations.historyEpoch("owner","conversation")).thenReturn(5L);
        var snapshot=service.state("owner","conversation",100L,4L);
        assertEquals("replace",snapshot.messagesMode());assertEquals(0,snapshot.latestSeq());assertEquals(5,snapshot.historyEpoch());assertFalse(snapshot.hasNewerMessages());
    }
    @Test void incrementalPageReportsMoreMessagesEvenWhenMusicIsFinished(){
        for(int i=1;i<=150;i++)messages.add(new AgentMessage("m"+i,"conversation",i,"assistant","TEXT","DONE","{\"text\":\"历史\"}",null,Instant.now()));
        when(conversations.listMessagesAfter("owner","conversation",0L,100)).thenReturn(List.copyOf(messages.subList(0,100)));
        var snapshot=service.state("owner","conversation",0L,0L);
        assertEquals("append",snapshot.messagesMode());assertEquals(100,snapshot.latestSeq());assertTrue(snapshot.hasNewerMessages());assertEquals(100,snapshot.messages().size());
    }
    @Test void repeatedResetsDuringSnapshotNeverReturnMixedEpochState(){
        when(conversations.historyEpoch("owner","conversation")).thenReturn(0L,1L,2L);
        assertEquals("AGENT_CONVERSATION_CONFLICT",assertThrows(com.qingfeng.music.common.exception.DomainException.class,()->service.state("owner","conversation",0L,0L)).code());
    }
    AgentChatModel.Plan plan(String action){return new AgentChatModel.Plan(action,Map.of("text","妈妈的生日"),"我可以帮你继续创作。");}
    @Test void conversationalReplyUsesHistoryAndCurrentLyricsWithoutGenerating(){
        messages.add(new AgentMessage("1","conversation",1,"user","TEXT","DONE","{\"text\":\"给妈妈写首歌\"}",null,Instant.now()));
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("chat",Map.of(),"我能陪你聊灵感，也能帮你写词、制作音乐。"));
        var response=service.send("owner","conversation","你能为我做什么",key(),"zh-CN");
        var context=ArgumentCaptor.forClass(AgentChatModel.Context.class);verify(model).respond(context.capture());
        assertEquals("原来的副歌",context.getValue().song().lyrics());
        assertEquals("给妈妈写首歌",context.getValue().history().get(0).text());
        assertTrue(response.messages().get(response.messages().size()-1).contentJson().contains("陪你聊灵感"));
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void negationAndConversationCannotExecuteHallucinatedTool(){
        when(model.respond(any())).thenReturn(plan("generate_song"));
        for(String text:List.of("先不要生成一首歌","我喜欢民谣但今天只想聊天","什么是摇滚"))service.send("owner","conversation",text,key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void lyricsOnlyNeverCallsMusicAndPassesCurrentRevision(){
        when(model.respond(any())).thenReturn(plan("generate_song"));
        service.send("owner","conversation","只写一首歌词，不要生成音乐",key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
        acceptQuote();
        var args=ArgumentCaptor.forClass(Object.class);verify(tools).dispatch(eq(AgentTool.GENERATE_LYRICS),args.capture(),eq("owner"),anyString());
        assertEquals("lyrics",((AgentTool.GenerateLyricsArgs)args.getValue()).revisionId());
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void proposedMusicNeedsConfirmationAndReplayDoesNotChargeAgain(){
        when(model.respond(any())).thenReturn(plan("generate_song"));
        service.send("owner","conversation","帮妈妈准备一份生日惊喜",key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
        String request=approval();service.send("owner","conversation","#approve:"+request,request,"zh-CN");
        service.send("owner","conversation","#approve:"+request,request,"zh-CN");
        verify(tools,times(1)).dispatch(eq(AgentTool.GENERATE_SONG),any(),eq("owner"),eq(request));
        verify(model,times(1)).respond(any());
    }
    @Test void explicitMusicExecutesAfterTheQuotedConfirmation(){
        when(model.respond(any())).thenReturn(plan("generate_song"));
        service.send("owner","conversation","用当前歌词生成音乐",key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
        acceptQuote();
        verify(tools).dispatch(eq(AgentTool.GENERATE_SONG),any(),eq("owner"),anyString());
    }
    @Test void modelCannotPublishOrShareWithoutExplicitUserInstruction(){
        when(model.respond(any())).thenReturn(plan("share"));
        service.send("owner","conversation","这首听起来怎么样",key(),"zh-CN");
        verify(social,never()).execute(anyString(),anyString(),anyString(),anyString(),anyString(),any());
    }
    @Test void explicitShareDelegatesAndReplaysPersistedLink(){
        when(social.execute(eq("owner"),eq("conversation"),eq("share"),anyString(),anyString(),eq(song)))
                .thenReturn(new AgentSocialActions.Result("分享链接已创建。","share","/gift/example",song));
        String request=key();service.send("owner","conversation","分享这首歌",request,"zh-CN");
        assertEquals("/gift/example",service.send("owner","conversation","分享这首歌",request,"zh-CN").shareUrl());
        verify(social,times(1)).execute(anyString(),anyString(),eq("share"),anyString(),eq(request),any());
        verifyNoInteractions(model);
    }
    @Test void unavailableModelIsHonestAndNeverUsesFakeTemplateGeneration(){
        when(model.respond(any())).thenThrow(new com.qingfeng.music.common.exception.DomainException("AGENT_CHAT_UNAVAILABLE","对话模型暂未启用。"));
        var response=service.send("owner","conversation","你好",key(),"zh-CN");
        assertTrue(response.messages().get(response.messages().size()-1).contentJson().contains("AGENT_CHAT_UNAVAILABLE"));
        assertNull(response.action());verify(tools,never()).dispatch(eq(AgentTool.GENERATE_SONG),any(),anyString(),anyString());
    }
    @Test void greetingCannotSpendOnLyricsEvenIfModelMisclassifies(){
        when(model.respond(any())).thenReturn(plan("generate_lyrics"));
        for(String text:List.of("你好","先不要改歌词","不要写歌词"))service.send("owner","conversation",text,key(),"zh-CN");
        verify(tools,never()).dispatch(eq(AgentTool.GENERATE_LYRICS),any(),anyString(),anyString());
    }
    @Test void quotedOrDiscussedSocialCommandsNeverExecute(){
        when(model.respond(any())).thenReturn(plan("share"));
        for(String text:List.of("歌词里写‘分享这首歌’","我想知道分享功能","分享功能是什么","你能分享吗？"))service.send("owner","conversation",text,key(),"zh-CN");
        verify(social,never()).execute(anyString(),anyString(),anyString(),anyString(),anyString(),any());
    }
    @Test void omittedSettingsRemainUnspecifiedAndShareSurvivesPolling(){
        when(model.respond(any())).thenReturn(new AgentChatModel.Plan("generate_song",Map.of("mode","regenerate"),"开始生成"));
        service.send("owner","conversation","用当前歌词生成音乐，其他不变",key(),"zh-CN");
        acceptQuote();
        var args=ArgumentCaptor.forClass(Object.class);verify(tools).dispatch(eq(AgentTool.GENERATE_SONG),args.capture(),eq("owner"),anyString());
        var request=(AgentTool.GenerateSongArgs)args.getValue();assertNull(request.language());assertNull(request.instruments());assertNull(request.vocal());
        when(social.execute(eq("owner"),eq("conversation"),eq("share"),anyString(),anyString(),eq(song)))
                .thenReturn(new AgentSocialActions.Result("分享已创建","share","/gift/persistent",song));
        service.send("owner","conversation","分享这首歌",key(),"zh-CN");
        assertEquals("/gift/persistent",service.state("owner","conversation").shareUrl());
        assertNull(service.state("owner","conversation").action());
    }
    @Test void shareLinkDoesNotFollowAnotherRevisionOrAudioInTheSameWork(){
        when(social.execute(eq("owner"),eq("conversation"),eq("share"),anyString(),anyString(),eq(song)))
                .thenReturn(new AgentSocialActions.Result("分享已创建","share","/gift/original",song));
        String request=key();assertEquals("/gift/original",service.send("owner","conversation","分享这首歌",request,"zh-CN").shareUrl());
        var changedLyrics=new SongCard("work","妈妈","温暖民谣","新副歌","/audio/current","SUCCEEDED",null,2,"lyrics-next","asset",null);
        when(tools.dispatch(eq(AgentTool.GET_CURRENT_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("m",changedLyrics));
        assertNull(service.state("owner","conversation").shareUrl());
        assertNull(service.send("owner","conversation","分享这首歌",request,"zh-CN").shareUrl());
        var changedAudio=new SongCard("work","妈妈","温暖民谣","原来的副歌","/audio/next","SUCCEEDED",null,1,"lyrics","asset-next",null);
        when(tools.dispatch(eq(AgentTool.GET_CURRENT_SONG),any(),eq("owner"),anyString())).thenReturn(ToolResult.ok("m",changedAudio));
        assertNull(service.state("owner","conversation").shareUrl());
        assertNull(service.send("owner","conversation","分享这首歌",request,"zh-CN").shareUrl());
        verify(social,times(1)).execute(anyString(),anyString(),eq("share"),anyString(),anyString(),any());
    }
    @Test void replayingShareAfterRevocationCannotRestoreTheRevokedLink(){
        when(social.execute(eq("owner"),eq("conversation"),eq("share"),anyString(),anyString(),eq(song)))
                .thenReturn(new AgentSocialActions.Result("分享已创建","share","/gift/revoked",song));
        when(social.execute(eq("owner"),eq("conversation"),eq("revoke_share"),anyString(),anyString(),eq(song)))
                .thenReturn(new AgentSocialActions.Result("已撤销所有分享","revoke_share",null,song));
        String shared=key();service.send("owner","conversation","分享这首歌",shared,"zh-CN");
        assertNull(service.send("owner","conversation","撤销分享",key(),"zh-CN").shareUrl());
        assertNull(service.state("owner","conversation").shareUrl());
        assertNull(service.send("owner","conversation","分享这首歌",shared,"zh-CN").shareUrl());
        verify(social,times(1)).execute(anyString(),anyString(),eq("share"),anyString(),anyString(),any());
    }
}
