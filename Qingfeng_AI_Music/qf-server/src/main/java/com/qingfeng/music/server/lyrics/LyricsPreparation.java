package com.qingfeng.music.server.lyrics;

import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.hotsong.RecommendationSamples;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Durable, opt-in background preparation. Public playback never calls processOnce or enqueue. */
public final class LyricsPreparation {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final PlaybackLyricsRepository timelines;
    private final LyricsTimingProvider original;
    private final AudioTranscriptionProvider transcription;
    private final Map<String,AudioTranscriptionProvider> fallbackProviders=new HashMap<>();
    public LyricsPreparation withFallbackProviders(Collection<AudioTranscriptionProvider> providers){
        for(var provider:providers)if(provider.isConfigured())fallbackProviders.put(provider.providerId(),provider);return this;
    }
    private AudioTranscriptionProvider fallback(Job job){
        if(transcription.providerId().equals(job.fallback()))return transcription;
        var saved=fallbackProviders.get(job.fallback());return saved!=null&&saved.providerId().equals(job.fallback())?saved:null;
    }
    private final ObjectMapper json=new ObjectMapper();
    private final int dailyLimit;
    private java.util.function.BiFunction<String,String,com.qingfeng.music.media.api.MediaApi.Content> archivedAudio;
    private java.util.function.BiFunction<String,String,String> archivedAudioUrl;
    private boolean modelTimestampsApproved;
    private double dailySeconds=7200;
    public LyricsPreparation withArchivedAudio(java.util.function.BiFunction<String,String,com.qingfeng.music.media.api.MediaApi.Content> reader) {this.archivedAudio=reader;return this;}
    public LyricsPreparation withArchivedAudioUrl(java.util.function.BiFunction<String,String,String> reader){this.archivedAudioUrl=reader;return this;}
    /** General audio LLMs stay experimental until separately accepted against held-out audio. */
    public LyricsPreparation withModelTimestampsApproved(boolean approved){this.modelTimestampsApproved=approved;return this;}
    public LyricsPreparation withDailySeconds(double limit){this.dailySeconds=Math.max(0,Math.min(limit,86400));return this;}
    public LyricsPreparation(JdbcTemplate db,TransactionTemplate tx,PlaybackLyricsRepository timelines,
            LyricsTimingProvider original,AudioTranscriptionProvider transcription,int dailyLimit) {
        this.db=db;this.tx=tx;this.timelines=timelines;this.original=original;this.transcription=transcription;
        this.dailyLimit=Math.max(0,Math.min(dailyLimit,200));
    }
    private static String key(String asset) { return "asset:"+asset; }
    public static String sampleKey(String sample) {
        var song=RecommendationSamples.SONGS.stream().filter(s->s.id().equals(sample)).findFirst().orElseThrow();
        String object=RecommendationSamples.objectKey(song.audio().substring("/media/".length())).orElseThrow();
        return "sample:"+sample+":"+UUID.nameUUIDFromBytes(object.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    /** A bounded scan covers old public songs and new audio versions after successful archive. */
    public int enqueueArchived(int limit) { return enqueueArchived(limit,null); }
    /** Called after archive commit; the durable generation row remains the recovery scan's source. */
    public void enqueueTask(String task) {
        var rows=db.queryForList("""
                SELECT m.id,m.work_id,g.provider_task_id,COALESCE(m.source_audio_url,g.audio_url) AS audio
                FROM media_asset m JOIN generation_task g ON g.id=m.generation_task_id
                WHERE g.id=? AND g.status='SUCCEEDED' AND m.origin='GENERATED'
                AND COALESCE(m.source_audio_url,g.audio_url) IS NOT NULL
                """,task);
        for(var row:rows)enqueue(key((String)row.get("id")),(String)row.get("id"),(String)row.get("work_id"),null,(String)row.get("audio"),(String)row.get("provider_task_id"));
    }
    public int enqueueNewAndPublished(int limit) {
        Instant since=tx.execute(status->{
            lock();
            var saved=db.query("SELECT started_at FROM lyrics_preparation_control WHERE control_key='new_audio_since'",(r,n)->r.getTimestamp(1).toInstant());
            if(!saved.isEmpty())return saved.get(0);
            Instant start=Instant.now().minusSeconds(60);
            db.update("INSERT INTO lyrics_preparation_control(control_key,started_at) VALUES('new_audio_since',?)",Timestamp.from(start));return start;
        });
        return enqueueArchived(limit,since);
    }
    private int enqueueArchived(int limit,Instant since) {
        var rows=db.queryForList("""
                SELECT m.id,m.work_id,g.provider_task_id,COALESCE(m.source_audio_url,g.audio_url) AS audio
                FROM media_asset m JOIN music_work w ON w.id=m.work_id
                JOIN generation_task g ON g.id=m.generation_task_id
                LEFT JOIN media_asset_annotation a ON a.asset_id=m.id
                LEFT JOIN media_lyrics_timeline l ON l.asset_id=m.id
                LEFT JOIN lyrics_preparation_job j ON j.source_key=CONCAT('asset:',m.id)
                WHERE w.deleted_at IS NULL AND a.deleted_at IS NULL AND g.status='SUCCEEDED'
                  AND m.origin='GENERATED' AND COALESCE(m.source_audio_url,g.audio_url) IS NOT NULL
                  AND j.source_key IS NULL AND (l.asset_id IS NULL OR l.state='NOT_REQUESTED')
                  AND (? IS NULL OR m.created_at>=? OR EXISTS (
                    SELECT r.id FROM artist_song_release r JOIN artist_profile p ON p.creator_id=r.creator_id
                    WHERE r.asset_id=m.id AND r.show_on_profile=TRUE AND r.discover_published_at IS NOT NULL AND p.published=TRUE))
                ORDER BY m.created_at,m.id LIMIT ?
                """,since==null?null:Timestamp.from(since),since==null?null:Timestamp.from(since),Math.max(1,Math.min(limit,100)));
        int count=0;
        for(var row:rows) if(enqueue(key((String)row.get("id")),(String)row.get("id"),(String)row.get("work_id"),null,
                (String)row.get("audio"),(String)row.get("provider_task_id")))count++;
        return count;
    }
    /** Only the curated catalog is eligible. A temporary upload URL may be used for local backfill. */
    public boolean enqueueSample(String sample,String audioUrl) {
        sampleKey(sample);
        if(packagedSample(sample).isPresent())return false;
        return enqueue(sampleKey(sample),null,null,sample,audioUrl,null);
    }
    private boolean enqueue(String source,String asset,String work,String sample,String audio,String task) {
        return Boolean.TRUE.equals(tx.execute(status->{
            lock();
            if(!db.queryForList("SELECT source_key FROM lyrics_preparation_job WHERE source_key=?",source).isEmpty())return false;
            String request=UUID.randomUUID().toString();
            if(asset!=null) {
                if(!visible(work,asset))return false;
                var existing=timelines.find(asset);
                if(existing.isPresent()&&!existing.get().status().equals("NOT_REQUESTED"))return false;
                if(existing.isEmpty())db.update("INSERT INTO media_lyrics_timeline(asset_id,work_id,state,request_key,updated_at) VALUES(?,?,'PREPARING',?,CURRENT_TIMESTAMP)",asset,work,request);
                else db.update("UPDATE media_lyrics_timeline SET state='PREPARING',request_key=?,updated_at=CURRENT_TIMESTAMP WHERE asset_id=?",request,asset);
            }
            db.update("""
                    INSERT INTO lyrics_preparation_job(source_key,asset_id,work_id,sample_id,audio_url,original_task_id,mode,state,request_key,next_attempt_at)
                    VALUES(?,?,?,?,?,?,?,'PENDING',?,CURRENT_TIMESTAMP)
                    """,source,asset,work,sample,audio,task,task==null?"TRANSCRIBE":"ORIGINAL",request);
            if(asset!=null) {
                db.update("""
                        UPDATE lyrics_preparation_job SET frozen_lyrics=(SELECT g.lyrics FROM generation_task g JOIN media_asset m ON m.generation_task_id=g.id WHERE m.id=?),
                        source_provider=(SELECT g.provider FROM generation_task g JOIN media_asset m ON m.generation_task_id=g.id WHERE m.id=?),
                        duration_s=(SELECT m.duration_s FROM media_asset m WHERE m.id=?),fallback_provider=? WHERE source_key=?
                        """,asset,asset,asset,transcription.providerId(),source);
                if(task==null&&transcription.supportsAlignment())db.update("UPDATE lyrics_preparation_job SET mode='ALIGN' WHERE source_key=? AND frozen_lyrics IS NOT NULL AND frozen_lyrics<>''",source);
            }else db.update("UPDATE lyrics_preparation_job SET fallback_provider=? WHERE source_key=?",transcription.providerId(),source);
            return true;
        }));
    }
    private void lock(){db.queryForObject("SELECT kind FROM model_usage_lock WHERE kind='TIMING' FOR UPDATE",String.class);}
    private boolean visible(String work,String asset){return !db.queryForList("""
            SELECT m.id FROM media_asset m JOIN music_work w ON w.id=m.work_id
            LEFT JOIN media_asset_annotation a ON a.asset_id=m.id
            WHERE m.id=? AND m.work_id=? AND w.deleted_at IS NULL AND a.deleted_at IS NULL
            """,asset,work).isEmpty();}
    record Job(String source,String asset,String work,String sample,String audio,String task,String mode,String state,
               String request,String external,int attempts,String token,String lyrics,String alignment,String provider,
               String fallback,double duration,int alignAttempts,int recognitionAttempts) {}
    private Optional<Job> claim() {
        return tx.execute(status->{
            lock();
            // A lost submission cannot be retried. Known external tasks can safely resume polling.
            db.update("UPDATE lyrics_preparation_job SET state=CASE WHEN external_task_id IS NULL THEN 'UNKNOWN' ELSE 'POLLING' END,error_code='SUBMISSION_INTERRUPTED',lease_token=NULL,lease_until=NULL WHERE state='SUBMITTING' AND lease_until<CURRENT_TIMESTAMP");
            db.update("UPDATE lyrics_preparation_job SET state='POLLING',lease_token=NULL,lease_until=NULL WHERE state='READING' AND lease_until<CURRENT_TIMESTAMP");
            var routes=new HashMap<>(fallbackProviders);routes.put(transcription.providerId(),transcription);
            for(var route:routes.entrySet())db.update("UPDATE lyrics_preparation_job SET state='UNKNOWN',error_code='PROVIDER_WAIT_EXPIRED' WHERE state='POLLING' AND fallback_provider=? AND last_submit_at<?",route.getKey(),Timestamp.from(Instant.now().minusSeconds(Math.max(300,Math.min(21600,route.getValue().resultWaitSeconds())))));
            db.update("""
                    UPDATE media_lyrics_timeline SET state='UNKNOWN',updated_at=CURRENT_TIMESTAMP
                    WHERE state IN ('PREPARING','FETCHING') AND asset_id IN
                    (SELECT j.asset_id FROM lyrics_preparation_job j WHERE j.state='UNKNOWN' AND j.request_key=media_lyrics_timeline.request_key)
                    """);
            var rows=db.query("""
                    SELECT source_key,asset_id,work_id,sample_id,audio_url,original_task_id,mode,state,request_key,external_task_id,attempts,
                        frozen_lyrics,alignment_text,source_provider,fallback_provider,duration_s,alignment_attempts,recognition_attempts
                    FROM lyrics_preparation_job WHERE state IN ('PENDING','POLLING') AND next_attempt_at<=CURRENT_TIMESTAMP
                    ORDER BY CASE WHEN state='POLLING' THEN 0 ELSE 1 END,created_at,source_key LIMIT 1 FOR UPDATE
                    """,(r,n)->new Job(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getInt(11),UUID.randomUUID().toString(),r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getDouble(16),r.getInt(17),r.getInt(18)));
            if(rows.isEmpty())return Optional.empty();var job=rows.get(0);
            if(job.asset()!=null&&(!visible(job.work(),job.asset())||!timelines.find(job.asset()).map(s->job.request().equals(s.requestKey())).orElse(false))) {
                db.update("UPDATE lyrics_preparation_job SET state='CANCELLED',error_code='AUDIO_UNAVAILABLE' WHERE source_key=?",job.source());return Optional.empty();
            }
            boolean poll=job.state().equals("POLLING");
            var provider=fallback(job);
            if(!job.mode().equals("ORIGINAL")&&provider==null) {
                db.update("UPDATE lyrics_preparation_job SET state='UNKNOWN',error_code='FALLBACK_PROVIDER_CHANGED' WHERE source_key=?",job.source());return Optional.empty();
            }
            if(!poll) {
                // A slow ASR task may queue for hours; it must not block other songs' native timing reads.
                String occupied=job.mode().equals("ORIGINAL")?"'SUBMITTING','READING'":"'SUBMITTING','READING','POLLING'";
                if(db.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_job WHERE state IN ("+occupied+")",Integer.class)>0)return Optional.empty();
                var today=Timestamp.from(LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant());
                int used=db.queryForObject("SELECT COUNT(*) FROM lyrics_preparation_candidate WHERE created_at>=?",Integer.class,today);
                double seconds=db.queryForObject("SELECT COALESCE(SUM(audio_seconds),0) FROM lyrics_preparation_candidate WHERE created_at>=?",Double.class,today);
                if(used>=dailyLimit||seconds+(job.mode().equals("ORIGINAL")?0:job.duration())>dailySeconds||job.attempts()>=(provider!=null&&provider.supportsAlignment()?4:2))return Optional.empty();
                if(job.mode().equals("ORIGINAL")&&(!original.isConfigured()||!Set.of("kie-suno",com.qingfeng.music.generation.application.SectionEditingService.VOCAL_ADJUSTMENT_QUEUE).contains(Objects.toString(job.provider(),"")))) {
                    changeStage(job,firstFallback(job),null,"NATIVE_PROVIDER_UNAVAILABLE",false);return Optional.empty();
                }
                if(!job.mode().equals("ORIGINAL")&&!provider.isConfigured()) {
                    db.update("UPDATE lyrics_preparation_job SET state='FAILED',error_code='FALLBACK_NOT_CONFIGURED' WHERE source_key=?",job.source());
                    if(job.asset()!=null)db.update("UPDATE media_lyrics_timeline SET state='FAILED',updated_at=CURRENT_TIMESTAMP WHERE asset_id=? AND request_key=? AND state='PREPARING'",job.asset(),job.request());
                    return Optional.empty();
                }
            }
            db.update("""
                    UPDATE lyrics_preparation_job SET state=?,lease_token=?,lease_until=?,updated_at=CURRENT_TIMESTAMP,
                      attempts=attempts+?,last_submit_at=CASE WHEN ?=1 THEN CURRENT_TIMESTAMP ELSE last_submit_at END WHERE source_key=?
                    """,poll?"READING":"SUBMITTING",job.token(),Timestamp.from(Instant.now().plusSeconds(150)),poll?0:1,poll?0:1,job.source());
            if(!poll) {
                db.update("INSERT INTO lyrics_preparation_candidate(source_key,attempt,stage,provider,state,audio_seconds) VALUES(?,?,?,?,'SUBMITTING',?)",job.source(),job.attempts()+1,job.mode(),job.mode().equals("ORIGINAL")?Objects.toString(job.provider(),"native"):job.fallback(),job.mode().equals("ORIGINAL")?0:job.duration());
                if(job.mode().startsWith("ALIGN"))db.update("UPDATE lyrics_preparation_job SET alignment_attempts=alignment_attempts+1 WHERE source_key=?",job.source());
                if(job.mode().equals("TRANSCRIBE"))db.update("UPDATE lyrics_preparation_job SET recognition_attempts=recognition_attempts+1 WHERE source_key=?",job.source());
            }
            return Optional.of(job);
        });
    }
    public void processOnce() {
        var next=claim();if(next.isEmpty())return;var job=next.get();
        var provider=fallback(job);
        try {
            if(job.state().equals("POLLING")) {
                var result=provider.poll(job.external());
                db.update("UPDATE lyrics_preparation_job SET poll_failures=0 WHERE source_key=? AND lease_token=?",job.source(),job.token());
                acceptResult(job,result);
            } else if(job.mode().equals("ORIGINAL")) {
                var words=original.fetch(job.task(),job.audio());
                saveCandidate(job,new AudioTranscriptionProvider.Result("READY",words));
                if(PlaybackLyrics.lines(words).isEmpty()||job.duration()>0&&!LyricsTimingQuality.validTimes(words,job.duration()))rejected(job,"NATIVE_TIMING_UNAVAILABLE");
                else finish(job,"READY",words);
            } else {
                var content=archivedAudio==null||job.asset()==null?null:archivedAudio.apply(job.work(),job.asset());
                String lyrics=job.mode().startsWith("ALIGN")?Objects.toString(job.alignment(),Objects.toString(job.lyrics(),"")):provider.usesTranscriptMatching()?Objects.toString(job.lyrics(),""):"";
                String url=job.audio();
                if(provider.usesTranscriptMatching()){
                    if(archivedAudioUrl==null||job.asset()==null)throw new AudioTranscriptionProvider.Rejected("ARCHIVED_AUDIO_URL_REQUIRED");
                    url=archivedAudioUrl.apply(job.work(),job.asset());
                }
                var audio=new AudioTranscriptionProvider.Audio(url,lyrics,job.duration(),content==null?"audio/mpeg":content.contentType(),content==null?null:content.source()::open,AudioTranscriptionProvider.Audio.languageFor(job.lyrics()));
                var result=provider.start(audio,id->{
                    if(db.update("UPDATE lyrics_preparation_job SET external_task_id=? WHERE source_key=? AND lease_token=?",id,job.source(),job.token())!=1)throw new IllegalStateException("歌词任务租约已失效");
                    db.update("UPDATE lyrics_preparation_candidate SET external_task_id=?,updated_at=CURRENT_TIMESTAMP WHERE source_key=? AND attempt=?",id,job.source(),job.attempts()+1);
                });
                acceptResult(job,result);
            }
        }catch(AudioTranscriptionProvider.Rejected error){rejected(job,error.code);}
        catch(LyricsTimingProvider.Rejected error){rejected(job,"ORIGINAL_UNAVAILABLE");}
        catch(RuntimeException error){
            if(job.state().equals("POLLING")) {
                int failures=db.queryForObject("SELECT poll_failures FROM lyrics_preparation_job WHERE source_key=?",Integer.class,job.source());
                db.update("UPDATE lyrics_preparation_job SET poll_failures=poll_failures+1 WHERE source_key=? AND lease_token=?",job.source(),job.token());
                reschedule(job,failures<4?"POLLING":"UNKNOWN","RESULT_READ_FAILED",30);
            } else {
                boolean known=!db.queryForList("SELECT external_task_id FROM lyrics_preparation_job WHERE source_key=? AND lease_token=? AND external_task_id IS NOT NULL",job.source(),job.token()).isEmpty();
                reschedule(job,known?"POLLING":"UNKNOWN",known?"RESULT_READ_FAILED":"SUBMISSION_UNKNOWN",30);
            }
        }
    }
    private void saveCandidate(Job job,AudioTranscriptionProvider.Result result) {
        db.update("UPDATE lyrics_preparation_candidate SET state=?,candidate_json=?,words_json=?,updated_at=CURRENT_TIMESTAMP WHERE source_key=? AND attempt=?",result.state(),result.candidate(),json.writeValueAsString(result.words()),job.source(),job.state().equals("POLLING")?job.attempts():job.attempts()+1);
    }
    private void acceptResult(Job job,AudioTranscriptionProvider.Result result) {
        saveCandidate(job,result);
        if(result.state().equals("PENDING")){reschedule(job,"POLLING",null,10);return;}
        if(result.state().equals("FAILED")){rejected(job,"TRANSCRIPTION_FAILED");return;}
        var provider=fallback(job);
        if(provider.usesTranscriptMatching()){
            if(!result.state().equals("READY")){finish(job,"REVIEW",List.of());return;}
            if(result.durationSeconds()>0&&Math.abs(result.durationSeconds()-job.duration())>Math.max(1,job.duration()*.01)){
                finish(job,"REVIEW",List.of());
                db.update("UPDATE lyrics_preparation_job SET error_code='AUDIO_DURATION_MISMATCH' WHERE source_key=? AND request_key=?",job.source(),job.request());return;
            }
            var matched=AsrLyricsMatcher.match(job.lyrics(),result.words(),job.duration());
            finish(job,matched.ready()?"READY":"REVIEW",matched.lines());
            if(!matched.ready())db.update("UPDATE lyrics_preparation_job SET error_code=? WHERE source_key=? AND request_key=?",matched.reason(),job.source(),job.request());
            return;
        }
        if(!provider.supportsAlignment()) {finish(job,result.state(),result.words());return;}
        if(provider.providerId().startsWith("ark:")&&!modelTimestampsApproved){finish(job,"REVIEW",List.of());return;}
        boolean valid=result.state().equals("READY")&&LyricsTimingQuality.validTimes(result.words(),job.duration());
        if(job.mode().equals("TRANSCRIBE")&&valid) {
            var ordered=LyricsTimingQuality.recognizedOrder(result.words(),job.lyrics());
            if(ordered.isPresent()&&job.alignAttempts()<2){changeStage(job,"ALIGN_REPAIR",ordered.get(),null,true);return;}
        }
        String expected=Objects.toString(job.alignment(),Objects.toString(job.lyrics(),""));
        boolean covered=valid&&LyricsTimingQuality.coversOriginal(result.words(),expected);
        if(job.mode().startsWith("ALIGN")&&covered) {
            finish(job,"READY",LyricsTimingQuality.mapToOriginal(result.words(),expected));return;
        }
        if(job.mode().equals("ALIGN")&&job.recognitionAttempts()<1){changeStage(job,"TRANSCRIBE",null,"ALIGNMENT_NEEDS_RECOGNITION",true);return;}
        finish(job,"REVIEW",List.of());
    }
    private String firstFallback(Job job){var provider=fallback(job);return provider!=null&&provider.supportsAlignment()&&!LyricsTimingQuality.originalLines(job.lyrics()).isEmpty()?"ALIGN":"TRANSCRIBE";}
    private void changeStage(Job job,String mode,String text,String code,boolean leased) {
        db.update("UPDATE lyrics_preparation_job SET mode=?,alignment_text=?,state='PENDING',external_task_id=NULL,poll_failures=0,lease_token=NULL,lease_until=NULL,next_attempt_at=?,error_code=?,updated_at=CURRENT_TIMESTAMP WHERE source_key=?"+(leased?" AND lease_token=?":""),
                leased?new Object[]{mode,text,Timestamp.from(Instant.now().plusSeconds(1)),code,job.source(),job.token()}:new Object[]{mode,text,Timestamp.from(Instant.now().plusSeconds(1)),code,job.source()});
    }
    private void rejected(Job job,String code) {
        db.update("UPDATE lyrics_preparation_candidate SET state='FAILED',updated_at=CURRENT_TIMESTAMP WHERE source_key=? AND attempt=?",job.source(),job.state().equals("POLLING")?job.attempts():job.attempts()+1);
        var provider=fallback(job);
        // Only a definite rejection can lead to a new bounded attempt. Model authorization is terminal.
        if(job.mode().equals("ORIGINAL")&&job.attempts()<1&&provider!=null&&provider.isConfigured()) {
            changeStage(job,firstFallback(job),null,code,true);
        }else if(provider!=null&&!provider.supportsAlignment()&&!provider.usesTranscriptMatching()&&job.attempts()<1&&!code.equals("PROVIDER_401")&&!code.equals("PROVIDER_402")&&!code.equals("PROVIDER_403"))reschedule(job,"PENDING",code,60);
        else { finish(job,"FAILED",List.of());db.update("UPDATE lyrics_preparation_job SET error_code=? WHERE source_key=?",code,job.source()); }
    }
    private void reschedule(Job job,String state,String error,int seconds) {
        db.update("UPDATE lyrics_preparation_job SET state=?,error_code=?,lease_token=NULL,lease_until=NULL,next_attempt_at=?,updated_at=CURRENT_TIMESTAMP WHERE source_key=? AND lease_token=?",state,error,Timestamp.from(Instant.now().plusSeconds(seconds)),job.source(),job.token());
    }
    private void finish(Job job,String state,List<PlaybackLyrics.Word> words) {
        tx.executeWithoutResult(status->{
            lock();
            if(job.asset()!=null&&!visible(job.work(),job.asset()))stateCancelled(job);
            else if(db.update("UPDATE lyrics_preparation_job SET state=?,result_json=?,lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP WHERE source_key=? AND lease_token=?",state,json.writeValueAsString(words),job.source(),job.token())==1&&job.asset()!=null) {
                db.update("UPDATE media_lyrics_timeline SET state=?,words_json=?,updated_at=CURRENT_TIMESTAMP WHERE asset_id=? AND request_key=? AND state IN ('PREPARING','FETCHING','UNKNOWN')",state,json.writeValueAsString(words),job.asset(),job.request());
            }
        });
    }
    private void stateCancelled(Job job){db.update("UPDATE lyrics_preparation_job SET state='CANCELLED',lease_token=NULL,lease_until=NULL WHERE source_key=? AND lease_token=?",job.source(),job.token());}
    private Optional<PlaybackLyrics.Snapshot> packagedSample(String sample) {
        sampleKey(sample);
        // Curated, version-bound backfills are packaged with the release; playback stays read-only.
        var resource=new org.springframework.core.io.ClassPathResource("lyrics/samples/"+sample+".json");
        if(resource.exists())try(var stream=resource.getInputStream()) {
            var saved=json.readTree(stream.readAllBytes());
            if(sampleKey(sample).equals(saved.path("sourceKey").asText())) {
                var words=List.of(json.treeToValue(saved.path("words"),PlaybackLyrics.Word[].class));
                var lines=PlaybackLyrics.lines(words);
                if(!lines.isEmpty())return Optional.of(new PlaybackLyrics.Snapshot("READY",lines.stream().map(PlaybackLyrics.Line::text).collect(java.util.stream.Collectors.joining("\n")),lines,false));
            }
        }catch(java.io.IOException error){throw new IllegalStateException("热歌歌词时间轴读取失败",error);}

        return Optional.empty();
    }
    public PlaybackLyrics.Snapshot sample(String sample) {
        var packaged=packagedSample(sample);if(packaged.isPresent())return packaged.get();
        var rows=db.queryForList("SELECT state,result_json FROM lyrics_preparation_job WHERE source_key=?",sampleKey(sample));
        if(rows.isEmpty())return new PlaybackLyrics.Snapshot("EMPTY","",List.of(),false);
        var row=rows.get(0);String state=(String)row.get("state");
        List<PlaybackLyrics.Word> words=row.get("result_json")==null?List.of():List.of(json.readValue((String)row.get("result_json"),PlaybackLyrics.Word[].class));
        var lines=state.equals("READY")?PlaybackLyrics.lines(words):List.<PlaybackLyrics.Line>of();
        return new PlaybackLyrics.Snapshot(Set.of("PENDING","SUBMITTING","READING","POLLING").contains(state)?"PREPARING":state,
                lines.stream().map(PlaybackLyrics.Line::text).collect(java.util.stream.Collectors.joining("\n")),lines,false);
    }
}
