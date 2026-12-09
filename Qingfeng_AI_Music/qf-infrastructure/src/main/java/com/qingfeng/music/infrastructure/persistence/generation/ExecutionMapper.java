package com.qingfeng.music.infrastructure.persistence.generation;

import com.qingfeng.music.generation.application.MusicAccounts;
import org.apache.ibatis.annotations.*;
import static com.qingfeng.music.generation.application.ExecutionRepository.CHECKING_GRACE_SECONDS;
import java.time.Instant;
import java.util.List;

@Mapper
public interface ExecutionMapper {
    String PHASE_CONDITION =
        "<choose>" +
        "<when test=\"phase == 'SUBMIT'\"> AND status='QUEUED'</when>" +
        "<when test=\"phase == 'QUERY'\"> AND (status IN ('SUBMITTING','RUNNING') OR (status='SUBMISSION_UNKNOWN' AND provider_task_id IS NOT NULL))</when>" +
        "<when test=\"phase == 'ARCHIVE'\"> AND status='SAVING'</when>" +
        "<otherwise>AND (status IN ('QUEUED','SUBMITTING','RUNNING','SAVING') OR (status='SUBMISSION_UNKNOWN' AND provider_task_id IS NOT NULL))</otherwise>" +
        "</choose>";
    @Insert("INSERT INTO generation_worker_lock(provider) VALUES(#{provider}) ON DUPLICATE KEY UPDATE provider=provider")
    void ensureProvider(String provider);
    @Update("UPDATE generation_worker_lock SET lease_token=#{token},lease_until=#{until} WHERE provider=#{provider} AND (lease_until IS NULL OR lease_until<=#{now})")
    int lock(@Param("provider")String provider,@Param("token")String token,@Param("now")Instant now,@Param("until")Instant until);
    @Update("UPDATE generation_worker_lock SET lease_token=NULL,lease_until=NULL WHERE provider=#{provider} AND lease_token=#{token}")
    void unlock(@Param("provider")String provider,@Param("token")String token);
    // 仅序列化领取事务；旧进程尚持有供应商租约时先等待，兼容滚动切换。
    @Select("SELECT provider FROM generation_worker_lock WHERE provider=#{provider} AND (lease_token IS NULL OR lease_until<=#{now} OR lease_token=#{token}) FOR UPDATE")
    String claimGate(@Param("provider")String provider,@Param("token")String token,@Param("now")Instant now);
    @Select("""
        SELECT COUNT(*) FROM generation_task WHERE provider=#{provider} AND (
            status IN ('SUBMITTING','RUNNING')
            OR (status='SUBMISSION_UNKNOWN' AND (provider_task_id IS NOT NULL
                OR updated_at>#{unknownCutoff}))
            OR (status='QUEUED' AND lease_until>#{now}))
        """)
    int countInFlight(@Param("provider")String provider, @Param("now")Instant now,
                      @Param("unknownCutoff")Instant unknownCutoff);
    default int inFlight(String provider, Instant now) {
        return countInFlight(provider, now, now.minusSeconds(CHECKING_GRACE_SECONDS));
    }
    record AccountLoad(String provider, int occupied, int accepted, int uncertain) {}

    @ConstructorArgs({
        @Arg(column="provider", javaType=String.class, id=true),
        @Arg(column="occupied", javaType=int.class),
        @Arg(column="accepted", javaType=int.class),
        @Arg(column="uncertain", javaType=int.class)
    })
    @Select({"<script>", """
        SELECT provider, COUNT(*) AS occupied,
            SUM(CASE WHEN status='RUNNING' AND provider_task_id IS NOT NULL AND provider_task_id &lt;&gt; ''
                AND last_error_code IS NULL THEN 1 ELSE 0 END) AS accepted,
            SUM(CASE WHEN status IN ('SUBMISSION_UNKNOWN','FAILED') THEN 1 ELSE 0 END) AS uncertain
        FROM generation_task WHERE provider IN
        <foreach collection="queues" item="queue" open="(" separator="," close=")">#{queue}</foreach>
        AND (status IN ('SUBMITTING','RUNNING','SUBMISSION_UNKNOWN')
            OR (status='QUEUED' AND lease_token IS NOT NULL AND lease_until &gt; #{now})
            OR (status='FAILED' AND last_error_code='CHECKING_CLOSED' AND provider_task_id IS NULL))
        GROUP BY provider
        """, "</script>"})
    List<AccountLoad> accountLoad(@Param("queues") List<String> queues, @Param("now") Instant now);

    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    // A SQL wall clock can have a different zone from the JDBC connection. Leases require an instant.
    @Select("SELECT CAST(UNIX_TIMESTAMP() AS DECIMAL(20,0))*1000000 + EXTRACT(MICROSECOND FROM CURRENT_TIMESTAMP(6))")
    long databaseEpochMicros();

    default Instant databaseNow() {
        return Instant.EPOCH.plus(databaseEpochMicros(), java.time.temporal.ChronoUnit.MICROS);
    }

    @Update("""
        UPDATE generation_task SET provider=#{provider}, lease_token=#{token}, lease_until=#{until}
        WHERE id=#{id} AND provider=#{waitingQueue} AND status='QUEUED'
          AND submit_attempts=0 AND provider_task_id IS NULL AND next_attempt_at<=#{now}
          AND (lease_until IS NULL OR lease_until<=#{now})
        """)
    int bindUnassigned(@Param("id") String id, @Param("waitingQueue") String waitingQueue,
                       @Param("provider") String provider, @Param("token") String token,
                       @Param("now") Instant now, @Param("until") Instant until);

    @Select("SELECT COUNT(*) FROM generation_task WHERE provider='"+MusicAccounts.UNASSIGNED+"' AND status='QUEUED'")
    int unassignedWaiting();

    @Select("SELECT provider FROM generation_task WHERE id=#{id} AND lease_token=#{token}")
    String leasedProvider(@Param("id") String id, @Param("token") String token);

    @Select("SELECT provider FROM generation_task WHERE id=#{id} AND lease_token=#{token} AND lease_until>#{now} "
        + "AND status='SUBMITTING' AND provider_task_id IS NULL FOR UPDATE")
    String lockFallbackProvider(@Param("id")String id,@Param("token")String token,@Param("now")Instant now);

    @Insert("INSERT INTO generation_attempt(id,task_id,phase,outcome,error_code,started_at,ended_at) "
        + "VALUES(#{id},#{task},'KIE_REJECTED','COMPLETED',#{provider},#{now},#{now})")
    void markKieRejected(@Param("id")String id,@Param("task")String task,
                         @Param("provider")String provider,@Param("now")Instant now);

    @Select("SELECT DISTINCT error_code FROM generation_attempt WHERE task_id=#{id} "
        + "AND phase='KIE_REJECTED' AND outcome='COMPLETED' AND ended_at IS NOT NULL")
    List<String> triedKieAccounts(@Param("id")String id);

    @Select("SELECT provider FROM generation_worker_lock WHERE provider=#{provider} AND (lease_token IS NULL OR lease_until<=#{now} OR lease_token=#{token}) FOR SHARE")
    String sharedGate(@Param("provider")String provider,@Param("token")String token,@Param("now")Instant now);
    @Select("SELECT MIN(next_attempt_at) FROM generation_task WHERE provider=#{provider} AND status='QUEUED' AND next_attempt_at<=#{now} AND (lease_until IS NULL OR lease_until<=#{now})")
    Instant oldestReadySubmission(@Param("provider")String provider,@Param("now")Instant now);
    @Select({"<script>",
        "SELECT g.id FROM generation_task g WHERE g.provider=#{provider}",
        PHASE_CONDITION,
        "AND g.next_attempt_at &lt;= #{now} AND (g.lease_until IS NULL OR g.lease_until &lt;= #{now})",
        "<if test='!allowSubmission'>AND g.status &lt;&gt; 'QUEUED'</if>",
        "ORDER BY g.next_attempt_at,g.created_at,g.id LIMIT 20",
        "</script>"})
    List<String> candidates(@Param("provider")String provider,@Param("now")Instant now,
                            @Param("phase")String phase,@Param("allowSubmission")boolean allowSubmission);
    // idx_task_scan ends with the InnoDB primary key. Stop at the first due, unlocked row.
    @Select({"<script>",
        "SELECT id FROM generation_task FORCE INDEX (idx_task_scan)",
        "WHERE provider=#{provider} AND status='SAVING' AND next_attempt_at &lt;= #{now}",
        "AND (lease_until IS NULL OR lease_until &lt;= #{now})",
        "ORDER BY next_attempt_at,lease_until,id LIMIT 1",
        "<if test='lockRow'>FOR UPDATE SKIP LOCKED</if>", "</script>"})
    String nextArchive(@Param("provider") String provider, @Param("now") Instant now, @Param("lockRow") boolean lockRow);
    @Update({"<script>","UPDATE generation_task SET lease_token=#{token},lease_until=#{until} WHERE id=#{id} AND provider=#{provider}",
        PHASE_CONDITION,
        "AND next_attempt_at &lt;= #{now} AND (lease_until IS NULL OR lease_until &lt;= #{now})",
        "<if test='!allowSubmission'>AND status &lt;&gt; 'QUEUED'</if>","</script>"})
    int claim(@Param("id")String id,@Param("provider")String provider,@Param("phase")String phase,
              @Param("allowSubmission")boolean allowSubmission,@Param("token")String token,@Param("now")Instant now,@Param("until")Instant until);
    @Select("SELECT * FROM generation_task WHERE id=#{id}") TaskRow find(String id);
    @Select("SELECT COUNT(*) FROM generation_attempt WHERE task_id=#{id} AND phase='SUBMIT'")
    int submissionAttempts(String id);
    record QueryHistory(int queries,Instant acceptedAt) {}
    @ConstructorArgs({@Arg(column="queries", javaType=int.class),@Arg(column="accepted_at", javaType=Instant.class)})
    @Select("""
        SELECT COUNT(CASE WHEN phase='QUERY' THEN 1 END) AS queries,
          COALESCE(MIN(CASE WHEN phase='SUBMIT' AND outcome='ACCEPTED' THEN COALESCE(ended_at,started_at) END),
                   MAX(CASE WHEN phase='SUBMIT' THEN started_at END)) AS accepted_at
        FROM generation_attempt WHERE task_id=#{id}
        """)
    QueryHistory queryHistory(String id);
    @Select("""
        SELECT COALESCE(last_error_code,'') FROM generation_task WHERE id=#{id} AND lease_token=#{token} AND lease_until>#{now}
          AND status IN ('RUNNING','SUBMISSION_UNKNOWN') AND provider_task_id IS NOT NULL AND next_attempt_at IS NOT NULL FOR UPDATE
        """)
    String lockQuery(@Param("id")String id,@Param("token")String token,@Param("now")Instant now);
    @Update("UPDATE generation_task SET lease_token=NULL,lease_until=NULL WHERE id=#{id} AND lease_token=#{token}")
    void release(@Param("id")String id,@Param("token")String token);
    @Update("UPDATE generation_task SET lease_until=#{until} WHERE id=#{id} AND lease_token=#{token} AND lease_until>#{now}")
    int renewTask(@Param("id")String id,@Param("token")String token,@Param("now")Instant now,@Param("until")Instant until);
    @Update("UPDATE generation_task SET status='SUBMITTING',submit_attempts=submit_attempts+1,updated_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND lease_until>#{now} AND status='QUEUED'")
    int start(@Param("id")String id,@Param("token")String token,@Param("now")Instant now);
    @Update("""
        UPDATE generation_task SET status='QUEUED',last_error_code=#{code},next_attempt_at=#{next},updated_at=#{now},
          submit_attempts=GREATEST(0,submit_attempts-1)
        WHERE id=#{id} AND status='SUBMITTING' AND lease_token=#{token} AND lease_until>#{now} AND provider_task_id IS NULL
        """)
    int deferUnaccepted(@Param("id")String id,@Param("token")String token,@Param("code")String code,
                        @Param("now")Instant now,@Param("next")Instant next);
    @Update("""
        UPDATE generation_task SET provider='music-unassigned',status='QUEUED',last_error_code=NULL,
          next_attempt_at=#{now},updated_at=#{now},submit_attempts=0,lease_token=NULL,lease_until=NULL
        WHERE id=#{id} AND status='SUBMITTING' AND lease_token=#{token} AND lease_until>#{now}
          AND provider_task_id IS NULL AND LENGTH(provider)<=64
          AND (provider='kie-suno' OR (provider REGEXP '^kie-suno:[a-z][a-z0-9-]{0,23}$' AND provider<>'kie-suno:primary'))
          AND NOT EXISTS (SELECT 1 FROM generation_audio_reference r WHERE r.task_id=#{id})
          AND NOT EXISTS (SELECT 1 FROM section_edit e WHERE e.task_id=#{id})
          AND EXISTS (SELECT 1 FROM generation_attempt a WHERE a.id=#{attempt} AND a.task_id=#{id}
            AND a.phase='SUBMIT' AND a.ended_at IS NOT NULL AND a.started_at>=generation_task.updated_at
            AND ((a.outcome='NOT_SENT' AND a.error_code IN ('PROVIDER_CONNECT_FAILED','PROVIDER_COOLDOWN'))
              OR (a.outcome='REJECTED' AND a.error_code IN ('PROVIDER_AUTH_FAILED','PROVIDER_BALANCE_LOW',
                  'PROVIDER_ENDPOINT_UNAVAILABLE','PROVIDER_RATE_LIMITED'))))
        """)
    int fallbackUnaccepted(@Param("id")String id,@Param("token")String token,@Param("attempt")String attempt,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='RUNNING',provider_task_id=#{external},last_error_code=NULL,updated_at=#{now},next_attempt_at=#{next} WHERE id=#{id} AND status IN ('SUBMITTING','SUBMISSION_UNKNOWN') AND provider_task_id IS NULL")
    int accepted(@Param("id")String id,@Param("external")String external,@Param("now")Instant now,@Param("next")Instant next);
    @Update("UPDATE generation_task SET status='RUNNING',provider_task_id=#{external},last_error_code=NULL,updated_at=#{now},next_attempt_at=#{next} WHERE id=#{id} AND status='FAILED' AND last_error_code='CHECKING_CLOSED' AND provider_task_id IS NULL")
    int acceptedAfterClose(@Param("id")String id,@Param("external")String external,@Param("now")Instant now,@Param("next")Instant next);
    @Update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN',last_error_code=#{code},updated_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND status IN ('SUBMITTING','RUNNING')")
    int unknown(@Param("id")String id,@Param("token")String token,@Param("code")String code,@Param("now")Instant now);
    @Update("UPDATE generation_attempt SET outcome='UNKNOWN',error_code='WORKER_INTERRUPTED',ended_at=#{now} WHERE task_id=#{id} AND ended_at IS NULL")
    void interrupted(@Param("id")String id,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='RUNNING',query_failures=#{failures},last_error_code=#{code},updated_at=#{now},next_attempt_at=#{next} WHERE id=#{id} AND lease_token=#{token} AND status IN ('RUNNING','SUBMISSION_UNKNOWN')")
    int running(@Param("id")String id,@Param("token")String token,@Param("failures")int failures,@Param("code")String code,@Param("now")Instant now,@Param("next")Instant next);
    @Update("UPDATE generation_task SET status='SUBMISSION_UNKNOWN',last_error_code=#{code},updated_at=#{now},next_attempt_at=NULL WHERE id=#{id} AND lease_token=#{token} AND status IN ('RUNNING','SUBMISSION_UNKNOWN') AND provider_task_id IS NOT NULL")
    int holdQuery(@Param("id")String id,@Param("token")String token,@Param("code")String code,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='SAVING',audio_url=#{url},last_error_code=NULL,updated_at=#{now},next_attempt_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND status IN ('RUNNING','SUBMISSION_UNKNOWN')")
    int saving(@Param("id")String id,@Param("token")String token,@Param("url")String url,@Param("now")Instant now);
    @Update("UPDATE generation_task SET audio_url=#{url} WHERE id=#{id} AND lease_token=#{token} AND status='SAVING'")
    void refreshUrl(@Param("id")String id,@Param("token")String token,@Param("url")String url);
    @Update("UPDATE generation_task SET status='SUCCEEDED',last_error_code=NULL,updated_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND status='SAVING' AND asset_id=#{asset}")
    int finishRepair(@Param("id")String id,@Param("token")String token,@Param("asset")String asset,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status=#{status},archive_attempts=#{attempts},last_error_code='AUDIO_ARCHIVE_FAILED',updated_at=#{now},next_attempt_at=#{next} WHERE id=#{id} AND lease_token=#{token} AND status='SAVING'")
    int archiveFailed(@Param("id")String id,@Param("token")String token,@Param("attempts")int attempts,@Param("status")String status,@Param("now")Instant now,@Param("next")Instant next);
    @Update("UPDATE generation_task SET status='SUCCEEDED',asset_id=#{asset},last_error_code=NULL,updated_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND status='SAVING'")
    int succeeded(@Param("id")String id,@Param("token")String token,@Param("asset")String asset,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='FAILED',last_error_code=#{code},updated_at=#{now} WHERE id=#{id} AND lease_token=#{token} AND status IN ('QUEUED','SUBMITTING','RUNNING','SUBMISSION_UNKNOWN')")
    int failed(@Param("id")String id,@Param("token")String token,@Param("code")String code,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='SAVING',archive_attempts=0,last_error_code=NULL,next_attempt_at=#{now},updated_at=#{now} WHERE id=#{id} AND work_id=#{work} AND status='FAILED' AND last_error_code='AUDIO_ARCHIVE_FAILED' AND provider_task_id IS NOT NULL AND audio_url IS NOT NULL")
    int retry(@Param("work")String work,@Param("id")String id,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='SAVING',archive_attempts=0,last_error_code=NULL,next_attempt_at=#{now},updated_at=#{now} WHERE id=#{id} AND work_id=#{work} AND status='SUCCEEDED' AND asset_id IS NOT NULL AND provider_task_id IS NOT NULL AND audio_url IS NOT NULL")
    int repair(@Param("work")String work,@Param("id")String id,@Param("now")Instant now);
    @Update("UPDATE generation_task SET status='FAILED',last_error_code='CHECKING_CLOSED',updated_at=#{now},lease_token=NULL,lease_until=NULL WHERE work_id=#{work} AND id=#{id} AND status='SUBMISSION_UNKNOWN' AND provider_task_id IS NULL AND updated_at<=#{cutoff} AND (lease_until IS NULL OR lease_until<=#{now})")
    int closeChecking(@Param("work")String work,@Param("id")String id,@Param("now")Instant now,@Param("cutoff")Instant cutoff);
    @Insert("INSERT INTO generation_attempt(id,task_id,phase,outcome,started_at) VALUES(#{id},#{task},#{phase},'STARTED',#{now})")
    void attempt(@Param("id")String id,@Param("task")String task,@Param("phase")String phase,@Param("now")Instant now);
    @Update("UPDATE generation_attempt SET outcome='UNKNOWN',error_code='WORKER_INTERRUPTED',ended_at=#{now} WHERE task_id=#{task} AND phase='ARCHIVE' AND ended_at IS NULL")
    void interruptArchiveAttempts(@Param("task") String task, @Param("now") Instant now);
    @Update("UPDATE generation_attempt SET outcome=#{outcome},error_code=#{code},ended_at=#{now} WHERE task_id=#{task} AND phase='ARCHIVE' AND id=#{token} AND ended_at IS NULL")
    void finishArchiveAttempt(@Param("task") String task, @Param("token") String token,
            @Param("outcome") String outcome, @Param("code") String code, @Param("now") Instant now);
    @Update("UPDATE generation_attempt SET outcome=#{outcome},error_code=#{code},ended_at=#{now} WHERE id=#{id}")
    void finish(@Param("id")String id,@Param("outcome")String outcome,@Param("code")String code,@Param("now")Instant now);
}
