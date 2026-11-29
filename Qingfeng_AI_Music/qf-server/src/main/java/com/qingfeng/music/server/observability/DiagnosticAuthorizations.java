package com.qingfeng.music.server.observability;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Account-scoped control metadata, not a trace store. Mutations serialize only the same account. */
public final class DiagnosticAuthorizations {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public DiagnosticAuthorizations(JdbcTemplate jdbc,TransactionTemplate tx){this.jdbc=jdbc;this.tx=tx;}
    public record Grant(String subject,String token){}
    static String hash(String token){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    public Grant grant(String creator){return tx.execute(status->{
        if(jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,creator).isEmpty())throw new IllegalStateException("Session unavailable");
        revokeRows(creator);
        String subject=UUID.randomUUID().toString(),token=UUID.randomUUID().toString()+UUID.randomUUID();
        jdbc.update("INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at) VALUES(?,?,?,TIMESTAMPADD(HOUR,24,CURRENT_TIMESTAMP(6)))",subject,creator,hash(token));
        return new Grant(subject,token);
    });}
    public Optional<String> authorize(String creator,String token){
        if(token==null || !token.matches("[a-f0-9-]{72}"))return Optional.empty();
        return jdbc.queryForList("SELECT subject_id FROM diagnostic_authorization WHERE creator_id=? AND token_hash=? AND revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6)",String.class,creator,hash(token)).stream().findFirst();
    }
    public boolean visible(String subject){return jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_authorization WHERE subject_id=? AND revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6)",Long.class,subject)>0;}
    public List<String> subjects(String creator){return jdbc.queryForList("SELECT subject_id FROM diagnostic_authorization WHERE creator_id=? AND revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6)",String.class,creator);}
    public List<String> visibleSubjects(){return jdbc.queryForList("SELECT subject_id FROM diagnostic_authorization WHERE revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6) LIMIT 10001",String.class);}
    public Map<String,String> visibleOwners(){var out=new HashMap<String,String>();jdbc.query("SELECT subject_id,creator_id FROM diagnostic_authorization WHERE revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6) LIMIT 10001",r->{out.put(r.getString(1),r.getString(2));});return out;}
    public Map<String,String> visibleOwners(Collection<String> subjects){
        if(subjects.isEmpty())return Map.of();
        if(subjects.size()>100)throw new IllegalArgumentException("Too many diagnostic subjects");
        var out=new HashMap<String,String>();
        jdbc.query("SELECT subject_id,creator_id FROM diagnostic_authorization WHERE revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6) AND subject_id IN ("+String.join(",",Collections.nCopies(subjects.size(),"?"))+")",r->{out.put(r.getString(1),r.getString(2));},subjects.toArray());return out;
    }
    public void revoke(String creator){tx.executeWithoutResult(status->{jdbc.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,creator);revokeRows(creator);});}
    private void revokeRows(String creator){jdbc.update("UPDATE diagnostic_authorization SET revoked_at=CURRENT_TIMESTAMP(6),purge_after=TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP(6)) WHERE creator_id=? AND revoked_at IS NULL",creator);}
    public String cleanupStatus(String creator){return jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_authorization WHERE creator_id=? AND revoked_at IS NOT NULL AND (purged_at IS NULL OR purge_after>CURRENT_TIMESTAMP(6) OR purged_at<purge_after)",Long.class,creator)>0?"PENDING":"COMPLETE";}
    public void saveTask(String taskId){
        String subject=DiagnosticScope.subject();if(subject==null)return;
        var span=io.opentelemetry.api.trace.Span.current().getSpanContext();if(!span.isValid())return;
        String root=io.opentelemetry.api.baggage.Baggage.current().getEntryValue(DiagnosticScope.REQUEST);
        String parent="00-"+span.getTraceId()+"-"+(io.opentelemetry.api.trace.SpanId.isValid(root)?root:span.getSpanId())+"-01";
        jdbc.update("INSERT INTO diagnostic_task_context(task_id,subject_id,traceparent,queued_at,expires_at) SELECT ?,subject_id,?,CURRENT_TIMESTAMP(6),expires_at FROM diagnostic_authorization WHERE subject_id=? AND revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP(6)",taskId,parent,subject);
    }
    public record Task(String subject,String traceparent,Instant queuedAt){}
    public Optional<Task> task(String taskId){return jdbc.query("SELECT t.subject_id,t.traceparent,t.queued_at FROM diagnostic_task_context t JOIN diagnostic_authorization a ON a.subject_id=t.subject_id WHERE t.task_id=? AND a.revoked_at IS NULL AND a.expires_at>CURRENT_TIMESTAMP(6) AND t.expires_at>CURRENT_TIMESTAMP(6)",(r,n)->new Task(r.getString(1),r.getString(2),r.getTimestamp(3).toInstant()),taskId).stream().findFirst();}
    public long queueMicros(String taskId){return jdbc.queryForObject("SELECT GREATEST(0,TIMESTAMPDIFF(MICROSECOND,COALESCE(q.next_attempt_at,t.queued_at),CURRENT_TIMESTAMP(6))) FROM diagnostic_task_context t LEFT JOIN quick_creation q ON q.id=t.task_id WHERE t.task_id=?",Long.class,taskId);}
    public long nextAttempt(String taskId){jdbc.update("UPDATE diagnostic_task_context SET attempts=attempts+1 WHERE task_id=?",taskId);return jdbc.queryForObject("SELECT attempts FROM diagnostic_task_context WHERE task_id=?",Long.class,taskId);}
    public JdbcTemplate jdbc(){return jdbc;}
}
