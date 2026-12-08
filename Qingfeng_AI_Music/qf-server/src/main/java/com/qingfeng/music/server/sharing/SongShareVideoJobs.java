package com.qingfeng.music.server.sharing;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Database-time leases serialize identical renders across API nodes and recover interrupted jobs. */
public final class SongShareVideoJobs {
    public record Claim(String key, String payload, String lease, int attempt) {}
    private final JdbcTemplate db;
    public SongShareVideoJobs(JdbcTemplate db) { this.db = db; }

    public void submit(String key, String payload) {
        db.update("""
                INSERT INTO song_share_video_job(job_key,payload,state,attempts,next_attempt_at,created_at,updated_at)
                VALUES (?,?,'PENDING',0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE
                payload=CASE WHEN state='FAILED' THEN VALUES(payload) ELSE payload END,
                attempts=CASE WHEN state='FAILED' THEN 0 ELSE attempts END,
                next_attempt_at=CASE WHEN state='FAILED' THEN CURRENT_TIMESTAMP(6) ELSE next_attempt_at END,
                state=CASE WHEN state='FAILED' THEN 'PENDING' ELSE state END
                """, key, payload);
    }

    public String state(String key) {
        return db.query("SELECT state FROM song_share_video_job WHERE job_key=?",
                (rs, n) -> rs.getString(1), key).stream().findFirst().orElse("MISSING");
    }

    public String phase(String key) {
        var phases=db.query("SELECT COALESCE(phase,'queued') FROM song_share_video_job WHERE job_key=?",
                (rs,n)->rs.getString(1),key);
        return phases.isEmpty()?"queued":phases.get(0);
    }

    public void phase(Claim job, String phase) {
        db.update("UPDATE song_share_video_job SET phase=?,updated_at=CURRENT_TIMESTAMP(6) WHERE job_key=? AND lease_token=? AND state='RUNNING'",
                phase,job.key(),job.lease());
    }

    public Claim claim() {
        // Exhausted leases become terminal, so a process dying on its last attempt cannot leave a stuck task.
        db.update("""
                UPDATE song_share_video_job SET state='FAILED',payload=NULL,updated_at=CURRENT_TIMESTAMP(6)
                WHERE state='RUNNING' AND lease_until<CURRENT_TIMESTAMP(6) AND attempts>=3
                """);
        List<String> keys = db.queryForList("""
                SELECT job_key FROM song_share_video_job WHERE attempts<3 AND
                ((state='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(6))
                 OR (state='RUNNING' AND lease_until<CURRENT_TIMESTAMP(6)))
                ORDER BY created_at LIMIT 8
                """, String.class);
        for (String key : keys) {
            String lease = UUID.randomUUID().toString();
            int claimed = db.update("""
                    UPDATE song_share_video_job SET state='RUNNING',attempts=attempts+1,lease_token=?,
                    lease_until=TIMESTAMPADD(SECOND,300,CURRENT_TIMESTAMP(6)),updated_at=CURRENT_TIMESTAMP(6)
                    WHERE job_key=? AND attempts<3 AND
                    ((state='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(6))
                     OR (state='RUNNING' AND lease_until<CURRENT_TIMESTAMP(6)))
                    """, lease, key);
            if (claimed == 1) return db.query("""
                    SELECT payload,attempts FROM song_share_video_job WHERE job_key=? AND lease_token=?
                    """, (rs,n) -> new Claim(key,rs.getString(1),lease,rs.getInt(2)),key,lease).get(0);
        }
        return null;
    }

    public void finish(Claim job, boolean ready, String stage) {
        // Only transient failures are rescheduled. Input/encoding errors finish immediately.
        boolean retry = !ready && job.attempt()<3 && !"encode".equals(stage) && !"input".equals(stage);
        String state = ready ? "READY" : retry ? "PENDING" : "FAILED";
        db.update("""
                UPDATE song_share_video_job SET state=?,phase=?,payload=CASE WHEN ? THEN payload ELSE NULL END,
                next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),lease_token=NULL,lease_until=NULL,
                updated_at=CURRENT_TIMESTAMP(6) WHERE job_key=? AND lease_token=? AND state='RUNNING'
                """, state, stage, retry, job.attempt()*3, job.key(), job.lease());
    }
}
