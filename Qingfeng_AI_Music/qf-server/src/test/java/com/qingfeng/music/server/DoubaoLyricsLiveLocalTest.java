package com.qingfeng.music.server;

import com.qingfeng.music.infrastructure.provider.*;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import com.qingfeng.music.work.api.WorkApi;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in only: synthetic H2 identities and byte copies; never edits the original song data. */
@EnabledIfEnvironmentVariable(named="QF_DOUBAO_LYRICS_LIVE",matches="true")
class DoubaoLyricsLiveLocalTest extends LyricsPreparationIntegrationTest {
    final ObjectMapper json=new ObjectMapper();
    Path ops(){return Path.of(System.getenv("QF_DOUBAO_LYRICS_OPS"));}
    Path root(){return Path.of(System.getenv("QF_DOUBAO_LYRICS_ROOT"));}
    Fixture copiedSong(String sample)throws Exception {
        var file=root().resolve(".cache/recommendations-20261118/assets/sample-"+sample+"-v1-preview-128.mp3");
        byte[] bytes=Files.readAllBytes(file);
        var resource=getClass().getResourceAsStream("/lyrics/samples/"+sample+".json");assertNotNull(resource);
        var reference=json.readTree(resource.readAllBytes());resource.close();
        assertEquals(reference.path("audioSha256").asText(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        String original=json.readTree(Files.readAllBytes(root().resolve(".cache/lyrics-preparation/authored-lyrics.private.json"))).path(sample).asText();assertFalse(original.isBlank());
        String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("自己","本地验证","仅音频副本","测试","民谣","隔离验证"));
        var revision=lyrics.save(owner,work.id(),0,"隔离验证",original);lyrics.confirm(owner,work.id(),revision.id());
        var task=tasks.submit(owner,work.id(),revision.id(),UUID.randomUUID().toString());
        String asset=media.store(task.id(),work.id(),new ByteArrayInputStream(bytes));
        jdbc.update("UPDATE generation_task SET provider='local-copy',provider_task_id=NULL,audio_url='https://unused.example/copy.mp3',status='SUCCEEDED',asset_id=? WHERE id=?",asset,task.id());
        jdbc.update("UPDATE media_asset SET duration_s=? WHERE id=?",reference.path("duration").asDouble(),asset);
        return new Fixture(owner,work.id(),revision.id(),asset);
    }
    LyricsPreparation worker(AudioTranscriptionProvider provider){return new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,provider,40)
            .withArchivedAudio((work,asset)->media.open(jdbc.queryForObject("SELECT owner_id FROM music_work WHERE id=?",String.class,work),work,asset));}
    @Test void realCloudCandidatesAreValidatedOnlyAgainstAnIsolatedAudioCopy()throws Exception {
        String channel=System.getenv("QF_DOUBAO_LYRICS_CHANNEL");
        if("ark".equals(channel))replayArk();else if("subtitle".equals(channel))exerciseSubtitle();else fail("必须显式选择 ark 或 subtitle 实测通道");
    }
    void replayArk()throws Exception {
        var privateKey=json.readTree(Files.readAllBytes(ops().resolve("ark.private.json"))).path("key").asText();
        var ark=new ArkAudioLyricsProvider(privateKey,"doubao-seed-2-1-lite-260915");var worker=worker(ark);
        var receipt=new ArrayList<Map<String,Object>>();
        for(String sample:List.of("feng-ye-xing","after-midnight")) {
            var f=copiedSong(sample);worker.enqueueArchived(1);
            String stage=sample.equals("feng-ye-xing")?"repair":"alignment";
            String id=json.readTree(Files.readAllBytes(ops().resolve(sample+"."+stage+".private.json"))).path("id").asText();
            String source="asset:"+f.asset();
            jdbc.update("UPDATE lyrics_preparation_job SET mode='ALIGN',state='POLLING',attempts=1,alignment_attempts=1,external_task_id=?,last_submit_at=CURRENT_TIMESTAMP WHERE source_key=?",id,source);
            jdbc.update("INSERT INTO lyrics_preparation_candidate(source_key,attempt,stage,provider,state,external_task_id) VALUES(?,1,'ALIGN',?,'POLLING',?)",source,ark.providerId(),id);
            int reservations=jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation",Integer.class);worker.processOnce();
            assertNotEquals("READY",repository.find(f.asset()).orElseThrow().status());
            assertTrue(repository.find(f.asset()).orElseThrow().words().isEmpty());
            assertTrue(jdbc.queryForObject("SELECT LENGTH(candidate_json) FROM lyrics_preparation_candidate WHERE source_key=? AND attempt=1",Integer.class,source)>100);
            assertEquals(reservations,jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_reservation",Integer.class));
            receipt.add(Map.of("sample",sample,"state",repository.find(f.asset()).orElseThrow().status(),"chargedSubmissions",0,"realResultRetrieved",true));
            jdbc.update("UPDATE lyrics_preparation_job SET state='REVIEW' WHERE source_key=?",source);
        }
        Files.writeString(ops().resolve("ark-isolated-receipt.json"),json.writeValueAsString(receipt));
    }
    void exerciseSubtitle()throws Exception {
        var config=new Properties();try(var input=Files.newInputStream(Path.of(System.getenv("QF_DOUBAO_LYRICS_PRIVATE_CONFIG")))){config.load(new InputStreamReader(input,java.nio.charset.StandardCharsets.UTF_8));}
        String app=config.getProperty("qingfeng.lyrics.preparation.doubao.app-id","");String token=config.getProperty("qingfeng.lyrics.preparation.doubao.access-token","");
        var dedicated=new DoubaoSubtitleProvider(app,token);assertTrue(dedicated.isConfigured(),"专用字幕私有配置不完整");
        var receipts=new ArrayList<Map<String,Object>>();
        for(String sample:List.of("feng-ye-xing","after-midnight")) {
            var f=copiedSong(sample);var recording=new Recorded(dedicated,sample);var worker=worker(recording);worker.enqueueArchived(1);
            long until=System.nanoTime()+java.time.Duration.ofMinutes(5).toNanos();
            while(System.nanoTime()<until) {
                due();worker.processOnce();String state=repository.find(f.asset()).orElseThrow().status();
                if(Set.of("READY","FAILED","UNKNOWN","REVIEW").contains(state))break;
                Thread.sleep(3000);
            }
            var result=repository.find(f.asset()).orElseThrow();
            receipts.add(Map.of("sample",sample,"state",result.status(),"lines",result.words().size(),"attempts",recording.counter));
            Files.writeString(ops().resolve("subtitle-isolated-receipt.json"),json.writeValueAsString(receipts));
            assertEquals("READY",result.status(),"专用服务须实际对齐成功后才算测通；检查私有候选及错误码");
            var reference=json.readTree(getClass().getResourceAsStream("/lyrics/samples/"+sample+".json"));
            var authored=LyricsTimingQuality.originalLines(jdbc.queryForObject("SELECT frozen_lyrics FROM lyrics_preparation_job WHERE asset_id=?",String.class,f.asset()));
            assertEquals(authored.size(),result.words().size());
            // These are the existing reviewed timings, a comparative acceptance sample rather than ground truth for every song.
            var differences=new ArrayList<Double>();
            if(reference.path("words").size()==result.words().size())for(int n=0;n<result.words().size();n++)differences.add(Math.abs(reference.path("words").get(n).path("start").asDouble()-result.words().get(n).start()));
            differences.sort(Double::compareTo);assertFalse(differences.isEmpty());assertTrue(differences.get(differences.size()/2)<=1.0,"多数句的起唱时间须与既有校对版接近");
        }
    }
    final class Recorded implements AudioTranscriptionProvider {
        final AudioTranscriptionProvider delegate;final String sample;int counter;
        Recorded(AudioTranscriptionProvider delegate,String sample){this.delegate=delegate;this.sample=sample;}
        public boolean isConfigured(){return delegate.isConfigured();}public String providerId(){return delegate.providerId();}public boolean supportsAlignment(){return true;}
        public String submit(String audio){throw new AssertionError("必须上传音频副本");}
        public Result start(Audio audio,java.util.function.Consumer<String> accepted) {
            Path saved=ops().resolve(sample+".subtitle-"+(++counter)+".private.json");
            try {
                if(Files.exists(saved)) {
                    var previous=json.readTree(Files.readAllBytes(saved));String id=previous.path("id").asText();
                    if(!id.isBlank()) {
                        if(!providerId().equals(previous.path("provider").asText()))throw new IllegalStateException("旧检查点属于另一字幕应用，不能重定向查询");
                        accepted.accept(id);return new Result("PENDING",List.of());
                    }
                    if(!previous.path("state").asText().equals("REJECTED"))throw new IllegalStateException("上次提交结果未知，禁止重新付费提交");
                    Files.writeString(saved,"{\"intent\":true}");
                }else {
                    Files.writeString(saved,"{\"intent\":true}",StandardOpenOption.CREATE_NEW);
                }
                try {
                    return delegate.start(audio,id->{try{Files.writeString(saved,json.writeValueAsString(Map.of("id",id,"provider",providerId())));}catch(IOException error){throw new IllegalStateException(error);}accepted.accept(id);});
                }catch(AudioTranscriptionProvider.Rejected known){Files.writeString(saved,json.writeValueAsString(Map.of("state","REJECTED","code",known.code)));throw known;}
            }catch(IOException error){throw new IllegalStateException(error);}
        }
        public Result poll(String id){return delegate.poll(id);}
    }
}
