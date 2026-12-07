package com.qingfeng.music.server.operations;

import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Shared database is the authority across API nodes; network/encoder work never holds row locks. */
final class SongAudioJobs {
    enum Kind { MP3, WAV, SEPARATE, TIMELINE }
    record Job(String id,String recording,String fingerprint,Kind kind,String state,String actor,String actorName,
               String processor,String error,Instant createdAt,Instant updatedAt) {}
    record Claim(Job job,SongManagementCatalog.Source source,String song,String token,String providerTask,String timeline,String lyrics,Double duration) {}
    record Output(String key,String type,long bytes,String vocalKey,String vocalType,long vocalBytes,String timeline,
                  String state,String providerTask) {
        static Output waiting(String task){return new Output(null,null,0,null,null,0,null,"WAITING",task);}
    }
    record Download(String key,String type,long bytes) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    SongAudioJobs(JdbcTemplate db,TransactionTemplate tx,Clock clock){this.db=db;this.tx=tx;this.clock=clock;}
    boolean available() {
        try{
            db.queryForList("SELECT id,source_fingerprint,source_lyrics,source_duration,lease_token,output_key,vocal_key,timeline_payload FROM ops_song_audio_job WHERE 1=0");
            db.queryForList("SELECT actor_id,recording_id,action,job_id FROM ops_song_audio_audit WHERE 1=0");
            return true;
        }
        catch(org.springframework.jdbc.BadSqlGrammarException missing){return false;}
    }
    Job request(SongManagementCatalog.Resource source,Kind kind,String processor,OpsStaff.Profile actor) {
        String id=UUID.randomUUID().toString();var now=Timestamp.from(clock.instant());
        try {
            tx.executeWithoutResult(status->{
                db.update("""
                  INSERT INTO ops_song_audio_job(id,source_type,song_id,recording_id,source_fingerprint,source_lyrics,kind,state,
                    actor_id,actor_name,processor,next_attempt_at,created_at,updated_at)
                  VALUES (?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?,?)
                  """,id,source.source().name(),source.song(),source.recording(),source.fingerprint(),source.lyrics(),kind.name(),actor.id(),actor.name(),processor,now,now,now);
                audit(actor,source,"REQUEST_"+kind.name(),id);
            });
        }catch(DuplicateKeyException existing){/* A committed request or another API node won. Read its receipt. */}
        return db.query("SELECT * FROM ops_song_audio_job WHERE source_type=? AND song_id=? AND recording_id=? AND source_fingerprint=? AND kind=?",SongAudioJobs::map,source.source().name(),source.song(),source.recording(),source.fingerprint(),kind.name()).stream().findFirst().orElseThrow(SongManagementCatalog::missing);
    }
    List<Job> list(SongManagementCatalog.Source source,String song) {
        if(!available())return List.of();
        return db.query("SELECT * FROM ops_song_audio_job WHERE source_type=? AND song_id=? ORDER BY created_at DESC,id DESC LIMIT 100",SongAudioJobs::map,source.name(),song);
    }
    private Job require(String id){return db.query("SELECT * FROM ops_song_audio_job WHERE id=?",SongAudioJobs::map,id).stream().findFirst().orElseThrow(SongManagementCatalog::missing);}
    String providerTask(String id){return db.queryForObject("SELECT provider_task_id FROM ops_song_audio_job WHERE id=?",String.class,id);}
    Job retry(SongManagementCatalog.Resource resource,String id,OpsStaff.Profile actor) {
        return tx.execute(status->{
            var row=checked(resource,id);
            if(!row.state().equals("FAILED"))throw new ResponseStatusException(HttpStatus.CONFLICT,"仅明确失败的任务可重试，处理中或结果待确认的任务请先核对");
            var now=Timestamp.from(clock.instant());
            int changed=db.update("UPDATE ops_song_audio_job SET state='QUEUED',error_code=NULL,provider_task_id=NULL,lease_token=NULL,lease_until=NULL,next_attempt_at=?,updated_at=? WHERE id=? AND state='FAILED'",now,now,id);
            if(changed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"任务状态已变化，请刷新");
            audit(actor,resource,"RETRY_"+row.kind(),id);return require(id);
        });
    }
    Job reconcile(SongManagementCatalog.Resource resource,String id,OpsStaff.Profile actor) {
        return tx.execute(status->{
            var row=checked(resource,id);
            if(row.kind()!=Kind.TIMELINE||!row.state().equals("UNKNOWN")||providerTask(id)==null)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"此任务没有可核对的识别回执，请联系管理员检查处理服务");
            var now=Timestamp.from(clock.instant());
            if(db.update("UPDATE ops_song_audio_job SET state='WAITING',error_code=NULL,lease_token=NULL,lease_until=NULL,next_attempt_at=?,updated_at=? WHERE id=? AND state='UNKNOWN'",now,now,id)!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"任务状态已变化，请刷新");
            audit(actor,resource,"RECONCILE_TIMELINE",id);return require(id);
        });
    }
    Claim claim() {
        if(!available())return null;
        return tx.execute(status->{
            var now=Timestamp.from(clock.instant());
            // Expiry never silently resubmits an external request with an unknown outcome.
            db.update("UPDATE ops_song_audio_job SET state='UNKNOWN',error_code='WORKER_INTERRUPTED',updated_at=? WHERE state='RUNNING' AND lease_until<?",now,now);
            var rows=db.queryForList("SELECT id FROM ops_song_audio_job WHERE state IN ('QUEUED','WAITING') AND next_attempt_at<=? ORDER BY created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",String.class,now);
            if(rows.isEmpty())return null;
            String id=rows.get(0),token=UUID.randomUUID().toString();
            db.update("UPDATE ops_song_audio_job SET state='RUNNING',lease_token=?,lease_until=?,updated_at=? WHERE id=?",token,Timestamp.from(clock.instant().plusSeconds(7200)),now,id);
            var data=db.queryForMap("SELECT source_type,song_id,provider_task_id,timeline_payload,source_lyrics,source_duration FROM ops_song_audio_job WHERE id=?",id);
            return new Claim(require(id),SongManagementCatalog.Source.valueOf(data.get("source_type").toString()),data.get("song_id").toString(),token,(String)data.get("provider_task_id"),(String)data.get("timeline_payload"),(String)data.get("source_lyrics"),data.get("source_duration")==null?null:((Number)data.get("source_duration")).doubleValue());
        });
    }
    void accepted(Claim claim,String task) {
        if(db.update("UPDATE ops_song_audio_job SET provider_task_id=?,updated_at=? WHERE id=? AND state='RUNNING' AND lease_token=?",task,Timestamp.from(clock.instant()),claim.job().id(),claim.token())!=1)
            throw new IllegalStateException("Song processing lease lost");
    }
    void duration(Claim claim,double seconds) {
        if(db.update("UPDATE ops_song_audio_job SET source_duration=? WHERE id=? AND state='RUNNING' AND lease_token=?",seconds,claim.job().id(),claim.token())!=1)
            throw new IllegalStateException("Song processing lease lost");
    }
    boolean finish(Claim claim,Output output) {
        return db.update("""
          UPDATE ops_song_audio_job SET state=?,output_key=?,output_type=?,output_bytes=?,vocal_key=?,vocal_type=?,vocal_bytes=?,
            timeline_payload=?,provider_task_id=?,error_code=NULL,lease_token=NULL,lease_until=NULL,next_attempt_at=?,updated_at=?
          WHERE id=? AND state='RUNNING' AND lease_token=?
          """,output.state(),output.key(),output.type(),output.bytes(),output.vocalKey(),output.vocalType(),output.vocalBytes(),output.timeline(),output.providerTask(),Timestamp.from(clock.instant().plusSeconds(10)),Timestamp.from(clock.instant()),claim.job().id(),claim.token())==1;
    }
    void fail(Claim claim,String code,boolean unknown) {
        db.update("UPDATE ops_song_audio_job SET state=?,error_code=?,lease_token=NULL,lease_until=NULL,updated_at=? WHERE id=? AND state='RUNNING' AND lease_token=?",unknown?"UNKNOWN":"FAILED",code,Timestamp.from(clock.instant()),claim.job().id(),claim.token());
    }
    Job checked(SongManagementCatalog.Resource r,String id) {
        var row=require(id);
        var identity=db.queryForMap("SELECT source_type,song_id FROM ops_song_audio_job WHERE id=?",id);
        if(!identity.get("source_type").equals(r.source().name())||!identity.get("song_id").equals(r.song())||!row.recording().equals(r.recording()))throw SongManagementCatalog.missing();
        if(!row.fingerprint().equals(r.fingerprint()))throw new ResponseStatusException(HttpStatus.CONFLICT,"录音资源已更新，请重新准备下载文件");
        return row;
    }
    Download download(SongManagementCatalog.Resource r,String id,boolean vocal) {
        var row=checked(r,id);
        if(!row.state().equals("READY")||row.kind()==Kind.TIMELINE)throw new ResponseStatusException(HttpStatus.CONFLICT,"文件尚未准备完成，请刷新任务状态");
        if(vocal&&row.kind()!=Kind.SEPARATE)throw SongManagementCatalog.bad("此任务没有人声文件");
        var prefix=vocal?"vocal":"output";
        return db.query("SELECT "+prefix+"_key,"+prefix+"_type,"+prefix+"_bytes FROM ops_song_audio_job WHERE id=?",(rs,n)->new Download(rs.getString(1),rs.getString(2),rs.getLong(3)),id).stream().findFirst().orElseThrow(SongManagementCatalog::missing);
    }
    String timeline(SongManagementCatalog.Resource r,String id,boolean readyOnly) {
        var row=checked(r,id);
        if(row.kind()!=Kind.TIMELINE||!(row.state().equals("READY")||!readyOnly&&row.state().equals("REVIEW")))throw new ResponseStatusException(HttpStatus.CONFLICT,"时间轴尚未完成或未核对");
        return db.queryForObject("SELECT timeline_payload FROM ops_song_audio_job WHERE id=?",String.class,id);
    }
    Job approve(SongManagementCatalog.Resource r,String id,OpsStaff.Profile actor) {
        return tx.execute(status->{
            timeline(r,id,false);
            if(db.update("UPDATE ops_song_audio_job SET state='READY',updated_at=? WHERE id=? AND state='REVIEW'",Timestamp.from(clock.instant()),id)!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"时间轴状态已变化，请刷新");
            audit(actor,r,"APPROVE_TIMELINE",id);return require(id);
        });
    }
    void audit(OpsStaff.Profile actor,SongManagementCatalog.Resource r,String action,String job) {
        db.update("INSERT INTO ops_song_audio_audit(actor_id,actor_name,source_type,song_id,recording_id,action,job_id,occurred_at) VALUES (?,?,?,?,?,?,?,?)",actor.id(),actor.name(),r.source().name(),r.song(),r.recording(),action,job,Timestamp.from(clock.instant()));
    }
    List<Map<String,Object>> audit(SongManagementCatalog.Source source,String song) {
        if(!available())return List.of();
        return db.queryForList("SELECT actor_name,recording_id,action,job_id,occurred_at FROM ops_song_audio_audit WHERE source_type=? AND song_id=? ORDER BY id DESC LIMIT 100",source.name(),song);
    }
    private static Job map(ResultSet rs,int n)throws SQLException {
        return new Job(rs.getString("id"),rs.getString("recording_id"),rs.getString("source_fingerprint"),Kind.valueOf(rs.getString("kind")),rs.getString("state"),rs.getString("actor_id"),rs.getString("actor_name"),rs.getString("processor"),rs.getString("error_code"),rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant());
    }
}
