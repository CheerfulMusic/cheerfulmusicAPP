package com.qingfeng.music.server;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.RewriteCharges;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties="qingfeng.lyrics.enabled=true") @ActiveProfiles("test") @Import(QwenLyricsFlowTest.Offline.class)
class QwenLyricsFlowTest {
 @TestConfiguration(proxyBeanMethods=false) static class Offline {
  @Bean @Primary FakeWriter fakeWriter(){return new FakeWriter();}
 }
 static class FakeWriter implements LyricsWriter {
  public String source(){return "QWEN";}
  WorkApi.Work lastWork;String lastLanguage;String instructions;String output;
  public Draft write(WorkApi.Work work,String language,String instructions,String previous){this.instructions=instructions;return output==null?write(work,language):new Draft("结构测试",output);}
  AtomicInteger calls=new AtomicInteger();public boolean isConfigured(){return true;}
  public Draft write(WorkApi.Work work,String language){lastWork=work;lastLanguage=language;calls.incrementAndGet();return new Draft("风中的故事",language.equals("mixed")?"[Verse]\n把你的名字写在风里\n每个日落都想起你\nI leave a light for you\nThe rain will bring you home":language.equals("en")?"[Verse]\nA little memory stays with me":"[Verse]\n把你的名字写在风里\n[Chorus]\n每个日落都想起你");}
 }
 @Autowired IdentityApi identity;@Autowired WorkApi works;@Autowired LyricsApi lyrics;@Autowired LyricsCompositionService composer;@Autowired FakeWriter writer;
 @Autowired RewriteCharges rewriteCharges;
 @Test void selectionPreviewKeepsOriginalPositionsAndDoesNotCreateAVersion(){
  String owner=identity.create().creatorId(),other=identity.create().creatorId();
  var work=works.create(owner,new WorkApi.Draft("","","晚饭后的故事","","民谣",""));
  String source="[Verse 1]\n晚饭后的碗还泡在水里\n  这一晚没有特别的事。  \n\n[Chorus]\n这一晚没有特别的事。\n就让它慢慢地过\n";
  var calls=new AtomicInteger();
  var previewWriter=new InspirationRewriter(){
   public boolean isConfigured(){return true;}
   public String rewrite(String prompt,String language){throw new AssertionError("Selection needs structured replacements");}
   public List<Replacement> rewriteSelection(String prompt,String language,List<Integer> targetIndices){
    calls.incrementAndGet();
    assertTrue(prompt.contains("原样保留的行号：[2, 5]"));
    assertTrue(prompt.contains("2\t  这一晚没有特别的事。  \n3\t\n4\t[Chorus]"));
    assertEquals(List.of(1,6), targetIndices);
    return List.of(new Replacement(6,"让灯亮着，听一会儿风"),new Replacement(1,"洗碗池里的水渐渐凉了"));
   }
  };
  var service=new LyricSelectionRewriteService(works,new InspirationRewriteService(previewWriter,true,2,rewriteCharges));
  UUID key=UUID.randomUUID();
  assertThrows(DomainException.class,()->service.preview(other,work.id(),0,key,source,List.of(2,5),"zh-CN"));
  assertEquals("WORK_VERSION_CONFLICT",assertThrows(DomainException.class,
      ()->service.preview(owner,work.id(),1,key,source,List.of(2,5),"zh-CN")).code());
  String expected="[Verse 1]\n洗碗池里的水渐渐凉了\n  这一晚没有特别的事。  \n\n[Chorus]\n这一晚没有特别的事。\n让灯亮着，听一会儿风\n";
  assertEquals(expected,service.preview(owner,work.id(),0,key,source,List.of(2,5),"zh-CN"));
  assertEquals(expected,service.preview(owner,work.id(),0,key,source,List.of(5,2),"zh-CN"));
  assertEquals(1,calls.get());
  assertTrue(lyrics.list(owner,work.id()).isEmpty());
 }
 @Test void selectionPreviewRejectsMissingDuplicateAndProtectedPositions(){
  String owner=identity.create().creatorId();
  var work=works.create(owner,new WorkApi.Draft("","","晚饭后的故事","","民谣",""));
  String source="[Verse]\n第一句\n要保留的句子\n最后一句";
  var first = new InspirationRewriter.Replacement(1,"新句");
  var last = new InspirationRewriter.Replacement(3,"新末句");
  for(var answer:List.of(
      List.of(first),
      List.of(first,new InspirationRewriter.Replacement(1,"另一个新句")),
      List.of(first,new InspirationRewriter.Replacement(2,"改掉原句")),
      List.of(new InspirationRewriter.Replacement(1,"第一句"),last),
      List.of(new InspirationRewriter.Replacement(1,"新句\n多一行"),last))){
   var previewWriter=new InspirationRewriter(){
    public boolean isConfigured(){return true;}
    public String rewrite(String prompt,String language){throw new AssertionError("Selection needs structured replacements");}
    public List<Replacement> rewriteSelection(String prompt,String language,List<Integer> targetIndices){return answer;}
   };
   var service=new LyricSelectionRewriteService(works,new InspirationRewriteService(previewWriter,true,2,rewriteCharges));
   UUID key=UUID.randomUUID();
   assertEquals("INVALID_REWRITE_RESPONSE",assertThrows(DomainException.class,
       ()->service.preview(owner,work.id(),0,key,source,List.of(2),"zh-CN")).code());
   assertEquals("REWRITE_REQUEST_FAILED",assertThrows(DomainException.class,
       ()->service.preview(owner,work.id(),0,key,source,List.of(2),"zh-CN")).code());
  }
  assertTrue(lyrics.list(owner,work.id()).isEmpty());
 }
 @Test void selectionPreviewTimeoutReleasesCapacityWithoutRerunningTheSameKey(){
  String owner=identity.create().creatorId();
  var work=works.create(owner,new WorkApi.Draft("","","晚饭后的故事","","民谣",""));
  String source="[Verse]\n第一句\n要保留的句子";
  var calls=new AtomicInteger();
  var previewWriter=new InspirationRewriter(){
   public boolean isConfigured(){return true;}
   public String rewrite(String prompt,String language){throw new AssertionError("Selection needs structured replacements");}
   public List<Replacement> rewriteSelection(String prompt,String language,List<Integer> targetIndices){
    if(calls.incrementAndGet()==1)throw new DomainException("REWRITE_PROVIDER_RESULT_UNKNOWN","AI改写等待模型响应超时");
    return List.of(new Replacement(1,"新的第一句"));
   }
  };
  var service=new LyricSelectionRewriteService(works,new InspirationRewriteService(previewWriter,true,2,rewriteCharges));
  UUID key=UUID.randomUUID();
  assertEquals("REWRITE_PROVIDER_RESULT_UNKNOWN",assertThrows(DomainException.class,
      ()->service.preview(owner,work.id(),0,key,source,List.of(2),"zh-CN")).code());
  assertEquals("REWRITE_PROVIDER_RESULT_UNKNOWN",assertThrows(DomainException.class,
      ()->service.preview(owner,work.id(),0,key,source,List.of(2),"zh-CN")).code());
  assertEquals(1,calls.get());
  assertEquals("[Verse]\n新的第一句\n要保留的句子",
      service.preview(owner,work.id(),0,UUID.randomUUID(),source,List.of(2),"zh-CN"));
  assertEquals(2,calls.get());
  assertTrue(lyrics.list(owner,work.id()).isEmpty());
 }
 @Test void templateReachesWriterAndMismatchNeverCreatesRevisionOrRetries(){
  String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("","","一段真实的故事","","民谣",""));
  var structure=new LyricsStructure("ABC",true);String key=UUID.randomUUID().toString();
  try{
   writer.output=String.join("\n",structure.sections().stream().map(s->"["+s+"]"+(s.equals("Interlude")?"":"\n今天仍然有风\n窗前灯光温暖\nI leave a light for you\nThe rain will bring you home")).toList());
   var result=composer.compose(owner,work.id(),0,key,"mixed","保留真实细节",null,"ABC",true);
   assertEquals("mixed",result.language());assertEquals("ABC",result.templateId());assertEquals(Boolean.TRUE,result.chorusFirst());
   assertTrue(writer.instructions.contains(structure.instruction()));assertTrue(writer.instructions.startsWith("保留真实细节"));
   assertEquals(result.id(),composer.compose(owner,work.id(),0,key,"mixed","保留真实细节",null,"ABC",true).id());
   var conflict=assertThrows(DomainException.class,()->composer.compose(owner,work.id(),0,key,"mixed","保留真实细节",null,"ABCD",true));
   assertEquals("REQUEST_KEY_CONFLICT",conflict.code());
   int count=lyrics.list(owner,work.id()).size();writer.output="[Verse]\n不符合模板";
   var failure=assertThrows(DomainException.class,()->composer.compose(owner,work.id(),0,UUID.randomUUID().toString(),"zh-CN","",null,"ABC",false));
   assertEquals("LYRICS_STRUCTURE_MISMATCH",failure.code());assertEquals(count,lyrics.list(owner,work.id()).size());
  }finally{writer.output=null;}
 }
 @Test void freeInspirationAndMixedLanguageReachWriterWithoutInventedRecipient(){
  String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("","","海边旅行与重新出发","","流行",""));
  String key=UUID.randomUUID().toString();int before=writer.calls.get();
  var generated=composer.compose(owner,work.id(),0,key,"mixed");
  assertEquals("mixed",writer.lastLanguage);assertEquals("",writer.lastWork.recipient());assertEquals("",writer.lastWork.occasion());
  assertEquals("海边旅行与重新出发",writer.lastWork.story());assertFalse(generated.confirmed());
  assertEquals(generated.id(),composer.compose(owner,work.id(),0,key,"mixed").id());assertEquals(before+1,writer.calls.get());
 }
 @Test void savesUnconfirmedAiVersionAndReusesSuccessfulRequestWithoutCallingAgain(){
  String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("小雨","纪念","相识的故事","愿你快乐","民谣","故事"));
  var manual=lyrics.save(owner,work.id(),0,"原歌词","不要替换我的旧歌词");String key=UUID.randomUUID().toString();int before=writer.calls.get();
  var generated=composer.compose(owner,work.id(),0,key,"zh-CN");assertFalse(generated.confirmed());assertEquals("QWEN",generated.source());
  var edited=lyrics.save(owner,work.id(),0,generated.title(),generated.lyrics()+"\n最后一句",generated.id());
  assertEquals("zh-CN",edited.language());assertEquals("AUTO",edited.templateId());assertEquals(Boolean.FALSE,edited.chorusFirst());
  assertNull(manual.language());assertNull(manual.templateId());
  assertEquals(generated.id(),composer.compose(owner,work.id(),0,key,"zh-CN").id());assertEquals(before+1,writer.calls.get());
  assertEquals("不要替换我的旧歌词",lyrics.get(owner,work.id(),manual.id()).lyrics());assertTrue(lyrics.confirm(owner,work.id(),generated.id()).confirmed());
 }
 @Test void linePreviewIsOwnerBoundIdempotentAndDoesNotWriteVersions(){
  String owner=identity.create().creatorId(),other=identity.create().creatorId();
  var work=works.create(owner,new WorkApi.Draft("","","海边旅行","","民谣",""));
  var calls=new AtomicInteger();
  var writer=new InspirationRewriter(){
   public boolean isConfigured(){return true;}
   public String rewrite(String text,String language){calls.incrementAndGet();return "晚风落进海里";}
  };
  var service=new LyricLineRewriteService(works,new InspirationRewriteService(writer,true,2),1);
  var key=UUID.randomUUID();var action=LyricLineRewriteService.Action.RHYME;
  assertThrows(DomainException.class,()->service.preview(other,work.id(),key,action,"晚风吹来","","zh-CN"));
  assertEquals("晚风落进海里",service.preview(owner,work.id(),key,action,"晚风吹来","","zh-CN"));
  assertEquals("晚风落进海里",service.preview(owner,work.id(),key,action,"晚风吹来","","zh-CN"));
  assertEquals("REQUEST_KEY_CONFLICT",assertThrows(DomainException.class,()->service.preview(owner,work.id(),key,action,"另一句","","zh-CN")).code());
  assertEquals("LYRIC_REWRITE_LIMIT",assertThrows(DomainException.class,()->service.preview(owner,work.id(),UUID.randomUUID(),action,"晚风吹来","","zh-CN")).code());
  assertEquals(1,calls.get());
  assertTrue(lyrics.list(owner,work.id()).isEmpty());
 }
 @Test void supportsConversationalSuggestionsAndRejectsARewriteThatDoesNotShorten(){
  String owner=identity.create().creatorId();
  var work=works.create(owner,new WorkApi.Draft("","","海边旅行","","民谣",""));
  var writer=new InspirationRewriter(){
   public boolean isConfigured(){return true;}
   public String rewrite(String text,String language){return text.startsWith("操作：COLLOQUIAL")?"我想你了":"我还是很想你";}
  };
  var service=new LyricLineRewriteService(works,new InspirationRewriteService(writer,true,2),4);
  assertEquals("我想你了",service.preview(owner,work.id(),UUID.randomUUID(),LyricLineRewriteService.Action.COLLOQUIAL,"我甚是思念你","","zh-CN"));
  assertEquals("我还是很想你",service.preview(owner,work.id(),UUID.randomUUID(),LyricLineRewriteService.Action.SHORTEN,"我现在还是非常想念你","","zh-CN"));
  assertEquals("INVALID_REWRITE_RESPONSE",assertThrows(DomainException.class,
      ()->service.preview(owner,work.id(),UUID.randomUUID(),LyricLineRewriteService.Action.SHORTEN,"我想你","","zh-CN")).code());
  assertTrue(lyrics.list(owner,work.id()).isEmpty());
 }
 @Test void refusesOtherOwnersAndStaleStoriesBeforeCallingProvider(){
  String owner=identity.create().creatorId(),other=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("朋友","毕业","故事","祝福","爵士","回忆"));int before=writer.calls.get();
  assertThrows(DomainException.class,()->composer.compose(other,work.id(),0,UUID.randomUUID().toString(),"en"));
  assertThrows(DomainException.class,()->composer.compose(owner,work.id(),1,UUID.randomUUID().toString(),"en"));assertEquals(before,writer.calls.get());
 }
 @Test void unknownRequestIsNotAutomaticallySubmittedAgain(){
  String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("朋友","生日","故事","祝福","民谣","回忆"));
  var repo=new CompositionRequests(){public java.util.Optional<Entry> find(String w,String k){return java.util.Optional.of(new Entry("UNKNOWN",null));}public boolean claim(String w,String k){throw new AssertionError();}public void complete(String w,String k,String r){throw new AssertionError();}public void failed(String w,String k){throw new AssertionError();}public void unknown(String w,String k,String c){throw new AssertionError();}};
  var service=new LyricsCompositionService(works,lyrics,null,writer,repo,true);int before=writer.calls.get();assertThrows(DomainException.class,()->service.compose(owner,work.id(),0,UUID.randomUUID().toString(),"en"));assertEquals(before,writer.calls.get());
 }
}
