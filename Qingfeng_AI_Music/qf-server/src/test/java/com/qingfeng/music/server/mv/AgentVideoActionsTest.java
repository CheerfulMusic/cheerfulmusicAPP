package com.qingfeng.music.server.mv;
import org.junit.jupiter.api.Test;
import com.qingfeng.music.conversation.application.ConversationService;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class AgentVideoActionsTest {
 @Test void lyricsOnlyConceptAcceptsRealCreativeShotsWithoutInventingTimingOrSubmittingVideo(){
  var service=mock(MusicVideoService.class);
  var actions=new AgentVideoActions(service,mock(ConversationService.class),true);
  var current=new com.qingfeng.music.agent.api.SongCard("w","泡水的碗","民谣","厨房的灯 把影子拉得很长","","LYRICS_READY",null,1,"r",null,null);
  var result=actions.execute("owner","c","preview_music_video",Map.of("shots",List.of(Map.of("prompt","厨房暖灯落在水面，人物放下碗，镜头顺着倒影移向窗外。"))),"剧情短片","key",current);
  assertEquals("video_concept",result.kind());assertTrue(result.items().get(0).subtitle().contains("厨房暖灯"));
  assertTrue(result.reply().contains("未编排精确时长"));assertEquals("action",result.commands().get(0).kind());
  verifyNoInteractions(service);
 }
 @Test void missingCreativePlanFallsBackToActualLyricsAndLabelsTheFallback(){
  var service=mock(MusicVideoService.class);var actions=new AgentVideoActions(service,mock(ConversationService.class),true);
  var kitchen=new com.qingfeng.music.agent.api.SongCard("w","碗","民谣","厨房灯光\n水面倒影","","LYRICS_READY",null,1,"r",null,null);
  var space=new com.qingfeng.music.agent.api.SongCard("w","星空","电子","飞船远航\n星际救援","","LYRICS_READY",null,1,"r",null,null);
  var a=actions.execute("o","c","preview_music_video",Map.of(),"剧情短片","k",kitchen);
  var b=actions.execute("o","c","preview_music_video",Map.of(),"剧情短片","k",space);
  assertNotEquals(a.items().get(0).subtitle(),b.items().get(0).subtitle());assertTrue(a.reply().contains("暂未取得 AI 分镜"));
  verifyNoInteractions(service);
 }
 @Test void previewUsesOwnedAudioAndCanReturnAStarterStoryboardWhenGenerationIsOffline(){
  var service=mock(MusicVideoService.class);
  when(service.quote("owner","w","a","480P")).thenReturn(new MusicVideoService.Quote(45000,45,45,"480P"));
  when(service.prepare(eq("owner"),eq("w"),eq("a"),any())).thenAnswer(c->
      MusicVideoService.fit(c.getArgument(3),new MusicVideoService.Quote(45000,45,45,"480P")));
  var video=new AgentVideoActions(service,mock(ConversationService.class));
  var card=new com.qingfeng.music.agent.api.SongCard("w","旅行","","","","READY",null,1,"r","a",null);
  var quote=video.execute("owner","c","video_capabilities",Map.of(),"先看分镜和报价","k",card);
  assertEquals(3,quote.items().size());assertTrue(quote.items().get(2).subtitle().contains("135 积分"));
  assertTrue(quote.commands().isEmpty());
  var result=video.execute("owner","c","preview_music_video",Map.of("starterBrief","旅行影像"),"先看分镜和报价","k",card);
  assertTrue(result.reply().contains("基础分镜"));assertTrue(result.reply().contains("列车"));assertTrue(result.reply().contains("30–45 秒"));
  assertTrue(result.reply().contains("720P 90 积分"));
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
 }
 @Test void affordabilityUsesTheOwnedPreviousAudioWithoutSelectingItOrCreatingAVideo(){
  var service=mock(MusicVideoService.class);
  var previous=new com.qingfeng.music.media.api.MediaApi.Asset("a1","w","GENERATED","audio/mpeg",50,"hash",java.time.Instant.EPOCH,false,"task","",null,0,1);
  when(service.previousAudio("owner","w","a2")).thenReturn(Optional.of(previous));
  when(service.quote("owner","w","a1","480P")).thenReturn(new MusicVideoService.Quote(18000,18,18,"480P"));
  when(service.availableCredits("owner")).thenReturn(21L);
  var current=new com.qingfeng.music.agent.api.SongCard("w","歌","","","","SUCCEEDED",null,1,"r2","a2","task2");
  var actions=new AgentVideoActions(service,mock(ConversationService.class));
  var result=actions.execute("owner","c","video_capabilities",Map.of("assetId","wrong"),"看看我的积分够不够给上一版做 MV。","key",current);
  assertTrue(result.reply().contains("V1"));assertTrue(result.items().get(0).subtitle().contains("积分足够"));
  assertTrue(result.items().get(1).subtitle().contains("还差 15"));assertEquals("a1",result.items().get(2).data().get("assetId"));
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
 }
 @Test void previewWithoutResolutionShowsAllPricesAndDoesNotSubmit(){
  var service=mock(MusicVideoService.class);when(service.available()).thenReturn(true);
  when(service.prepare(anyString(),anyString(),anyString(),any())).thenAnswer(c->c.getArgument(3));
  var actions=new AgentVideoActions(service,mock(ConversationService.class));
  var result=actions.execute("o","c","preview_music_video",Map.of("workId","w","assetId","a","title","歌","durationMillis",30000L,"shots",List.of(Map.of("prompt","故事开场","seconds",30,"imageSeconds",10,"imageId","img"))),"先预览","k",null);
  assertTrue(result.reply().contains("尚未选择分辨率"));assertTrue(result.reply().contains("720P 40 积分"));assertTrue(result.reply().contains("1080P 60 积分"));
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
 }
 @Test void confirmationFreezesStoryboardAndPriceAndRejectsChangedQuote(){
  var service=mock(MusicVideoService.class);when(service.available()).thenReturn(true);var plan=new MusicVideoService.Plan("旅行","16:9","720P",5000,List.of(new MusicVideoService.Shot("海边旅人",5)));when(service.prepare(anyString(),anyString(),anyString(),any())).thenReturn(plan);
  var actions=new AgentVideoActions(service,mock(ConversationService.class));
  var prepared=actions.prepare("owner","conversation","create_music_video",Map.of("workId","w","assetId","a","title","旅行","shots",List.of(Map.of("prompt","海边旅人","seconds",5))),null);
  assertEquals(10,prepared.get("quotedCredits"));assertTrue(prepared.get("confirmationSummary").toString().contains("海边旅人"));
  prepared.put("resolution","1080P");
  assertThrows(RuntimeException.class,()->actions.execute("owner","conversation","create_music_video",prepared,"确认","key",null));
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
 }
 @Test void uploadedImagesPassThroughPreviewAndOnlyVideoSecondsAreCharged(){
  var service=mock(MusicVideoService.class);when(service.available()).thenReturn(true);
  when(service.prepare(anyString(),anyString(),anyString(),any())).thenAnswer(call->call.getArgument(3));
  var actions=new AgentVideoActions(service,mock(ConversationService.class));
  var args=new LinkedHashMap<String,Object>(Map.of("workId","w","assetId","a","title","旅行","ratio","16:9","resolution","720P","durationMillis",30000L,"shots",List.of(Map.of("prompt","海边","seconds",30,"imageId","owned-image","imageSeconds",10))));
  var prepared=actions.prepare("owner","c","create_music_video",args,null);
  assertEquals(40,prepared.get("quotedCredits"));assertTrue(prepared.get("confirmationSummary").toString().contains("免费图片 10 秒"));
  actions.execute("owner","c","preview_music_video",args,"预览","key",null);
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
  var capture=org.mockito.ArgumentCaptor.forClass(MusicVideoService.Plan.class);verify(service,atLeastOnce()).prepare(eq("owner"),eq("w"),eq("a"),capture.capture());assertEquals("owned-image",capture.getValue().shots().get(0).imageId());
 }
 @Test void uploadCommandContainsOnlyOwnedWorkAndAudioAndDoesNotCreateVideo(){
  var service=mock(MusicVideoService.class);var actions=new AgentVideoActions(service,mock(ConversationService.class));
  var result=actions.execute("owner","c","upload_video_image",Map.of("workId","w","assetId","a"),"上传图片","key",null);
  verify(service).quote("owner","w","a","480P");assertEquals("feature",result.commands().get(0).kind());assertTrue(result.commands().get(0).text().contains("mv_image"));
  verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());
 }
 @Test void failedShotIsConfirmedAndRetriedWithOwnedTaskAndOriginalPrompt(){
  var service=mock(MusicVideoService.class);var actions=new AgentVideoActions(service,mock(ConversationService.class));
  when(service.get("o","p")).thenReturn(Map.of("state","FAILED","plan_json","{}","shots",List.of(Map.of("shot_index",6,"state","FAILED","prompt","原画面"))));
  var prepared=actions.prepare("o","c","retry_music_video_shot",Map.of("projectId","p","shotNumber",7,"prompt","新画面"),null);
  assertTrue(prepared.get("confirmationSummary").toString().contains("不额外扣积分"));
  actions.execute("o","c","retry_music_video_shot",prepared,"补齐失败镜头","k",null);verify(service).retryShot("o","p",6,"新画面");
  var changed=new HashMap<>(prepared);changed.put("expectedPrompt","过期画面");assertThrows(RuntimeException.class,()->actions.execute("o","c","retry_music_video_shot",changed,"重试","k2",null));
  for(var cap:actions.capabilities())assertTrue(com.qingfeng.music.infrastructure.provider.AgentToolSchemaCatalog.supports(cap.id()),cap.id());
  assertTrue(com.qingfeng.music.agent.application.AgentChatPolicy.requiresConfirmation("retry_music_video_shot"));
  assertTrue(com.qingfeng.music.agent.application.AgentChatPolicy.actionRequested("retry_music_video_shot","把剩下的失败镜头补齐"));
 }
 @Test void unavailableProviderDoesNotAskUserToPay(){var service=mock(MusicVideoService.class);var actions=new AgentVideoActions(service,mock(ConversationService.class));assertThrows(RuntimeException.class,()->actions.prepare("o","c","create_music_video",Map.of(),null));verify(service,never()).create(anyString(),anyString(),anyString(),anyString(),any());}
}
