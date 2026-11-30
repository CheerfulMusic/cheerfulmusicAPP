package com.qingfeng.music.server;

import com.aliyun.oss.*;
import com.aliyun.oss.common.auth.DefaultCredentialProvider;
import com.aliyun.oss.common.comm.SignVersion;
import com.qingfeng.music.infrastructure.provider.DoubaoRecordingLyricsProvider;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import com.qingfeng.music.server.hotsong.RecommendationSamples;
import com.qingfeng.music.work.api.WorkApi;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit real-cloud test; all business rows are synthetic H2 copies, all cloud audio access is read-only. */
@EnabledIfEnvironmentVariable(named="QF_DOUBAO_ASR_LIVE",matches="true")
class DoubaoRecordingLiveLocalTest extends LyricsPreparationIntegrationTest {
    final ObjectMapper json=new ObjectMapper();
    Path root(){return Path.of(System.getenv("QF_DOUBAO_LYRICS_ROOT"));}
    Path ops(){return Path.of(System.getenv("QF_DOUBAO_LYRICS_OPS"));}
    boolean replay(){return "true".equals(System.getenv("QF_DOUBAO_ASR_REPLAY"));}
    Properties properties(Path path)throws IOException{var p=new Properties();try(var input=Files.newBufferedReader(path)){p.load(input);}return p;}
    String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    OSS sourceClient(Properties p){
        var config=new ClientBuilderConfiguration();config.setSignatureVersion(SignVersion.V4);config.setConnectionTimeout(5000);config.setSocketTimeout(20000);config.setMaxErrorRetry(0);
        return OSSClientBuilder.create().endpoint(p.getProperty("qingfeng.oss.endpoint")).region(p.getProperty("qingfeng.oss.region"))
                .credentialsProvider(new DefaultCredentialProvider(p.getProperty("qingfeng.oss.access-key-id"),p.getProperty("qingfeng.oss.access-key-secret"))).clientConfiguration(config).build();
    }
    @Test void standardV2RecognizesChineseClassicalAndEnglishWithoutChangingOriginalSongs()throws Exception {
        var config=properties(Path.of(System.getenv("QF_DOUBAO_LYRICS_PRIVATE_CONFIG")));
        var real=new DoubaoRecordingLyricsProvider(config.getProperty("qingfeng.lyrics.preparation.doubao.api-key",""));assertTrue(real.isConfigured());
        // Select only OSS access settings; never load this production file into Spring or its datasource.
        var cloud=properties(root().resolve(".secrets/production-main.local.properties"));var client=sourceClient(cloud);
        var receipt=new ArrayList<Map<String,Object>>();var failed=new ArrayList<String>();
        try {
            var samples=replay()?List.of("liu-lang-shi-ren","feng-ye-xing","after-midnight"):List.of("liu-lang-shi-ren","feng-ye-xing","after-midnight","if-you-wanna-feel-me");
            for(String sample:samples) {
                var report=new LinkedHashMap<String,Object>();report.put("sample",sample);long started=System.nanoTime();
                try {
                    var local=root().resolve(".cache/recommendations-20261118/assets/sample-"+sample+"-v1-preview-128.mp3");byte[] audio=Files.readAllBytes(local);
                    var resource=getClass().getResourceAsStream("/lyrics/samples/"+sample+".json");assertNotNull(resource);var reference=json.readTree(resource.readAllBytes());resource.close();
                    String hash=sha(audio);assertEquals(reference.path("audioSha256").asText(),hash);
                    String object=RecommendationSamples.objectKey("sample-"+sample+"-v1-preview-128.mp3").orElseThrow();
                    // Sign and read an immutable public-catalog object; no PUT, DELETE or ACL changes.
                    String url=client.generatePresignedUrl(cloud.getProperty("qingfeng.oss.bucket"),object,Date.from(Instant.now().plusSeconds(21500)),HttpMethod.GET).toString();
                    if(!replay()){
                        var connection=URI.create(url).toURL().openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(20000);
                        try(var stream=connection.getInputStream()){assertEquals(hash,sha(stream.readNBytes(8_000_001)));}
                    }
                    String original=json.readTree(Files.readAllBytes(root().resolve(".cache/lyrics-preparation/authored-lyrics.private.json"))).path(sample).asText();assertFalse(original.isBlank());
                    String owner=identity.create().creatorId();var work=works.create(owner,new WorkApi.Draft("自己","本地验证","仅音频副本","验证","民谣","隔离验证"));var revision=lyrics.save(owner,work.id(),0,"隔离验证",original);lyrics.confirm(owner,work.id(),revision.id());
                    var task=tasks.submit(owner,work.id(),revision.id(),UUID.randomUUID().toString());String asset=media.store(task.id(),work.id(),new ByteArrayInputStream(audio));
                    jdbc.update("UPDATE generation_task SET provider='isolated-copy',provider_task_id=NULL,audio_url='https://unused.example/source',status='SUCCEEDED',asset_id=? WHERE id=?",asset,task.id());
                    jdbc.update("UPDATE media_asset SET duration_s=? WHERE id=?",reference.path("duration").asDouble(),asset);
                    String ledgerBefore=jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM credit_ledger WHERE owner_id=?",String.class,owner);
                    boolean autoEnglish=sample.equals("after-midnight")&&"true".equals(System.getenv("QF_DOUBAO_ASR_AUTO_ENGLISH"));
                    var recording=new Recorded(real,sample+(autoEnglish?"-auto":""),hash,sha(original.getBytes(java.nio.charset.StandardCharsets.UTF_8)),autoEnglish);
                    var worker=new LyricsPreparation(jdbc,new TransactionTemplate(manager),repository,timing,recording,40)
                            .withArchivedAudio((w,a)->media.open(owner,w,a)).withArchivedAudioUrl((w,a)->url);
                    worker.enqueueTask(task.id());assertEquals("PREPARING",repository.find(asset).orElseThrow().status());
                    long until=System.nanoTime()+Duration.ofMinutes(6).toNanos();
                    while(System.nanoTime()<until){due();worker.processOnce();String state=repository.find(asset).orElseThrow().status();if(Set.of("READY","REVIEW","FAILED","UNKNOWN").contains(state))break;Thread.sleep(5000);}
                    var result=repository.find(asset).orElseThrow();report.put("state",result.status());report.put("lines",result.words().size());
                    report.put("error",Objects.toString(jdbc.queryForObject("SELECT error_code FROM lyrics_preparation_job WHERE asset_id=?",String.class,asset),""));
                    var candidate=jdbc.queryForList("SELECT state,words_json FROM lyrics_preparation_candidate WHERE source_key=? ORDER BY attempt DESC LIMIT 1","asset:"+asset);
                    if(!candidate.isEmpty()&&"READY".equals(candidate.get(0).get("state"))&&candidate.get(0).get("words_json")!=null){var words=List.of(json.readValue((String)candidate.get(0).get("words_json"),PlaybackLyrics.Word[].class));var matched=AsrLyricsMatcher.match(original,words,reference.path("duration").asDouble());report.put("textCoverage",matched.textCoverage());report.put("matchReason",Objects.toString(matched.reason(),""));report.put("omittedBoundaryCharacters",matched.omittedBoundaryCharacters());}
                    assertEquals(ledgerBefore,jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM credit_ledger WHERE owner_id=?",String.class,owner));
                    assertEquals(hash,sha(Files.readAllBytes(local)));assertEquals(original,jdbc.queryForObject("SELECT lyrics FROM generation_task WHERE id=?",String.class,task.id()));
                    assertEquals("READY",result.status(),"真实识别和原稿匹配须实际成功");assertEquals(reference.path("words").size(),result.words().size());
                    var differences=new ArrayList<Double>();for(int n=0;n<result.words().size();n++)differences.add(Math.abs(reference.path("words").get(n).path("start").asDouble()-result.words().get(n).start()));differences.sort(Double::compareTo);
                    double median=differences.get(differences.size()/2),p90=differences.get(Math.min(differences.size()-1,(int)Math.ceil(differences.size()*.9)-1)),max=differences.get(differences.size()-1);
                    report.put("medianStartDifference",median);report.put("p90StartDifference",p90);report.put("maxStartDifference",max);
                    var f=new Fixture(owner,work.id(),revision.id(),asset);var published=publish(f);assertEquals("READY",profiles.publicPlaybackLyrics(published[0],published[1],1).status());
                    lyrics.save(owner,work.id(),0,"新草稿","这段修改不属于已归档歌曲");assertEquals(result.words(),repository.find(asset).orElseThrow().words());
                    report.put("publicReadVerified",true);report.put("draftEditPreservesTimeline",true);
                    assertTrue(median<=.7&&p90<=1.5&&max<=3,"与现有校对版比较的句级起唱差值过大");
                }catch(Exception|AssertionError error){failed.add(sample+":"+error.getClass().getSimpleName());report.put("passed",false);report.put("failureType",error.getClass().getSimpleName());}
                report.putIfAbsent("passed",true);report.put("seconds",(System.nanoTime()-started)/1_000_000_000L);receipt.add(report);Files.writeString(ops().resolve(replay()?"asr2-replay-receipt.json":"asr2-isolated-receipt.json"),json.writeValueAsString(receipt));
            }
        }finally{client.shutdown();}
        assertTrue(failed.isEmpty(),"隔离实测未全部通过，详见私有回执："+String.join(",",failed));
    }
    final class Recorded implements AudioTranscriptionProvider {
        final DoubaoRecordingLyricsProvider delegate;final String sample,hash,lyricsHash;final boolean autoEnglish;
        Recorded(DoubaoRecordingLyricsProvider provider,String sample,String hash,String lyricsHash,boolean autoEnglish){this.delegate=provider;this.sample=sample;this.hash=hash;this.lyricsHash=lyricsHash;this.autoEnglish=autoEnglish;}
        public boolean isConfigured(){return delegate.isConfigured();}public String providerId(){return delegate.providerId();}public boolean usesTranscriptMatching(){return true;}public int resultWaitSeconds(){return delegate.resultWaitSeconds();}
        public String submit(String url){throw new AssertionError("必须走持久化提交");}
        public Result start(Audio audio,java.util.function.Consumer<String> accepted){
            Path file=ops().resolve(sample+".asr2-task.private.json");
            try {
                if(Files.exists(file)){
                    var saved=json.readTree(Files.readAllBytes(file));
                    if(!providerId().equals(saved.path("provider").asText())||!hash.equals(saved.path("sha256").asText())||!lyricsHash.equals(saved.path("lyricsSha256").asText()))throw new IllegalStateException("检查点输入不匹配，不能重复提交或跨密钥查询");
                    String id=saved.path("id").asText();if(id.isBlank())throw new IllegalStateException("提交结果未知，不能重新付费提交");accepted.accept(id);return new Result("PENDING",List.of());
                }
                if(replay())throw new IllegalStateException("离线复验缺少已有检查点，不允许提交");
                var input=autoEnglish?new Audio(audio.url(),audio.lyrics(),audio.duration(),audio.contentType(),audio.source(),""):audio;
                return delegate.start(input,id->{try{Files.writeString(file,json.writeValueAsString(Map.of("id",id,"provider",providerId(),"sha256",hash,"lyricsSha256",lyricsHash)));}catch(IOException error){throw new IllegalStateException(error);}accepted.accept(id);});
            }catch(IOException error){throw new IllegalStateException(error);}
        }
        public Result poll(String id){
            Path resultFile=ops().resolve(sample+".asr2-result.private.json");
            try{
                if(replay())return json.readValue(Files.readAllBytes(resultFile),Result.class);
                var result=delegate.poll(id);Files.writeString(resultFile,json.writeValueAsString(result));return result;
            }catch(IOException error){throw new IllegalStateException(error);}
        }
    }
}
