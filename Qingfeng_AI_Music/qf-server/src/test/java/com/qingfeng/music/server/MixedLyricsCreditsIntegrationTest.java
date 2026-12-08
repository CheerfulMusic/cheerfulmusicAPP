package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.creation.*;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.infrastructure.persistence.lyrics.*;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.*;
import com.qingfeng.music.work.api.WorkApi;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("test")
@Import(GenerationSubmissionIntegrationTest.Providers.class)
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:mixed_lyrics_credits;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.lyrics.enabled=true", "qingfeng.credits.enabled=true", "qingfeng.credits.lyrics-cost=5",
    "qingfeng.credits.music-cost=15", "qingfeng.generation.enabled=true", "qingfeng.invite-gate.enabled=false"
})
class MixedLyricsCreditsIntegrationTest {
    @Autowired IdentityApi identity; @Autowired WorkApi works; @Autowired LyricsApi lyrics;
    @Autowired LyricsMapper mapper; @Autowired CompositionRequests requests; @Autowired CreditsLedger credits;
    @Autowired JdbcTemplate db; @Autowired GenerationApi music; @Autowired QuickCreationRepository quickRepository;
    static final String CN="晚风吹过窗前\n我把灯留到天亮";
    static final String EN="I leave a light for you\nThe rain will bring you home";
    static final String BOTH=CN+"\n"+EN;

    static class Writer implements LyricsWriter,PhotoLyricsWriter {
        int initial,corrections; boolean success,incomplete; String body; LyricsStructure structure;
        public boolean isConfigured(){return true;}
        public Draft write(WorkApi.Work work,String language){initial++;return new Draft("晚风",incomplete?body:structured(body));}
        public Draft write(WorkApi.Work work,String language,List<byte[]> photos,Direction direction,LyricsStructure s){structure=s;return write(work,language);}
        String structured(String text){return structure.sections().isEmpty()?text:String.join("\n",structure.sections().stream()
            .map(s->"["+s+"]"+(s.equals("Interlude")?"":"\n"+text)).toList());}
        public String correctMixedLanguage(SectionRepair request){
            corrections++;assertEquals(1,corrections,"Must not correct twice");assertEquals("mixed",request.language());
            assertTrue(request.draft().lyrics().contains(body));return structured(success?BOTH:body);
        }
        public Map<Integer,String> repairSections(SectionRepair request){throw new AssertionError("No unrelated section repair");}
    }

    @ParameterizedTest
    @CsvSource({"CUSTOM,CN,true","CUSTOM,EN,true","PHOTO,CN,true","PHOTO,EN,true","QUICK,CN,true","QUICK,EN,true",
        "CUSTOM,CN,false","PHOTO,EN,false","QUICK,CN,false","CUSTOM,BOTH,true","PHOTO,BOTH,true","QUICK,BOTH,true",
        "CUSTOM,INCOMPLETE,true","PHOTO,INCOMPLETE,true"})
    void correctsOnceWithinTheOriginalDebitOrRefundsWithoutPublishing(String mode,String initial,boolean success){
        String owner=identity.create().creatorId();
        var work=works.create(owner,new WorkApi.Draft("","","窗前为朋友留灯","","民谣",""));
        var previous=lyrics.save(owner,work.id(),0,"旧版","原有歌词保留");
        credits.credit(owner,20,"test-fund-"+owner);
        db.update("INSERT INTO model_usage_reservation(kind,work_id,request_key,owner_id,usage_day,created_at) VALUES('LYRIC_GRANT',?,'00000000-0000-0000-0000-000000000000',?,CURRENT_DATE,CURRENT_TIMESTAMP)",work.id(),owner);
        db.update("INSERT INTO model_usage_reservation(kind,work_id,request_key,owner_id,usage_day,created_at) VALUES('LYRIC_REDEEM',?,?,?,CURRENT_DATE,CURRENT_TIMESTAMP)",work.id(),UUID.randomUUID().toString(),owner);
        var writer=new Writer();writer.success=success;writer.incomplete=initial.equals("INCOMPLETE");
        writer.body=initial.equals("BOTH")||writer.incomplete?BOTH:initial.equals("CN")?CN:EN;
        writer.structure=new LyricsStructure(mode.equals("QUICK")?"AUTO":"ABCD",false);
        // Include fallback wrappers: a failed correction must not start a second model generation.
        LyricsWriter backup=new LyricsWriter(){public boolean isConfigured(){return true;}public Draft write(WorkApi.Work w,String l){throw new AssertionError("No fallback after correction");}};
        var composer=new LyricsCompositionService(works,lyrics,new MyBatisLyricsRepository(mapper),
            new FallbackLyricsWriter(writer,backup),requests,true).withPhotoWriter(new FallbackPhotoLyricsWriter(writer,
                (w,l,p,d,s)->{throw new AssertionError("No photo fallback after correction");}));
        String key=UUID.randomUUID().toString();
        String originalKey=key;
        java.util.function.Supplier<LyricsApi.Revision> invoke=()->mode.equals("PHOTO")
            ?composer.composePhoto(owner,work.id(),originalKey,composer.photoCommand(0,"mixed",writer.structure),List.of(new byte[]{1}))
            :composer.composeCustom(owner,work.id(),0,originalKey,"mixed","",null,"ABCD",false);
        QuickCreationService quick=mode.equals("QUICK")?new QuickCreationService(quickRepository,works,lyrics,composer,music,true):null;
        if(quick!=null){
            var flow=quick.start(owner,work.id(),0,key,"mixed");assertTrue(quick.runOnce());
            var result=quick.get(owner,work.id(),flow.id());
            assertEquals(success?"QUEUED":"FAILED",result.status());
            key=db.queryForObject("SELECT lyrics_key FROM quick_creation WHERE id=?",String.class,flow.id());
            if(success)assertTrue(MixedLyrics.matches(lyrics.get(owner,work.id(),result.revisionId()).lyrics()));
            else {assertEquals(MixedLyrics.ERROR,result.errorCode());assertNull(result.taskId());}
            assertFalse(quick.runOnce());
        }else if(success){
            var result=invoke.get();assertTrue(MixedLyrics.matches(result.lyrics()));assertEquals(result.id(),invoke.get().id());
        }else assertEquals(MixedLyrics.ERROR,assertThrows(DomainException.class,invoke::get).code());
        int expectedCorrections=initial.equals("BOTH")?0:1;
        assertEquals(1,writer.initial);assertEquals(expectedCorrections,writer.corrections);
        assertEquals(success?(mode.equals("QUICK")?0:15):20,credits.balance(owner));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_consumption WHERE owner_id=? AND consumption_type='LYRICS_GENERATION'",Integer.class,owner));
        assertEquals(success?0:1,db.queryForObject("SELECT refunded FROM credit_consumption WHERE owner_id=? AND consumption_type='LYRICS_GENERATION'",Integer.class,owner));
        assertEquals("原有歌词保留",lyrics.get(owner,work.id(),previous.id()).lyrics());
        if(!success){
            assertEquals(1,lyrics.list(owner,work.id()).size());
            requests.failed(work.id(),key,MixedLyrics.ERROR);requests.failed(work.id(),key,MixedLyrics.ERROR);
            assertEquals(20,credits.balance(owner));
            if(quick==null) assertEquals("LYRICS_REQUEST_FAILED",assertThrows(DomainException.class,invoke::get).code());
            else assertEquals("LYRICS_REQUEST_FAILED",assertThrows(DomainException.class,
                ()->composer.compose(owner,work.id(),0,db.queryForObject("SELECT request_key FROM lyrics_composition_request WHERE work_id=?",String.class,work.id()),"mixed")).code());
            assertEquals(1,writer.initial);assertEquals(expectedCorrections,writer.corrections);
        }
    }
}
