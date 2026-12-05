package com.qingfeng.music.infrastructure.persistence.usage;

/** Shared predicates for the two bounded stages. Aliases are fixed to g and q/w. */
public final class BoundedMusicAdmission {
    private BoundedMusicAdmission() {}

    public static final String ACTIVE_GENERATION = """
        (g.status IN ('QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN')
          OR (g.provider_task_id IS NULL AND g.last_error_code='CHECKING_CLOSED'))
        """;

    public static final String PRE_GENERATION = """
        (q.status IN ('QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC','SUBMISSION_UNKNOWN','MUSIC_QUEUED')
          OR (q.status='FAILED' AND q.error_code='LYRICS_SUBMISSION_UNKNOWN'))
        AND NOT EXISTS (
          SELECT 1 FROM generation_task g JOIN music_work gw ON gw.id=g.work_id
          WHERE g.work_id=q.work_id AND g.request_key=q.music_key AND gw.owner_id=w.owner_id)
        """;
}
