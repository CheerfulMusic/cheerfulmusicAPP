-- Explicit operations-module migration. Never applied by local daily startup.
CREATE TABLE ops_song_audio_job (
    id VARCHAR(36) PRIMARY KEY,
    source_type VARCHAR(12) NOT NULL,
    song_id VARCHAR(80) NOT NULL,
    recording_id VARCHAR(80) NOT NULL,
    source_fingerprint CHAR(64) NOT NULL,
    source_lyrics TEXT NOT NULL,
    source_duration DOUBLE,
    kind VARCHAR(16) NOT NULL,
    state VARCHAR(16) NOT NULL,
    actor_id VARCHAR(36) NOT NULL,
    actor_name VARCHAR(100) NOT NULL,
    processor VARCHAR(80) NOT NULL,
    provider_task_id VARCHAR(255),
    lease_token VARCHAR(36),
    lease_until TIMESTAMP(6),
    next_attempt_at TIMESTAMP(6) NOT NULL,
    output_key VARCHAR(180), output_type VARCHAR(80), output_bytes BIGINT,
    vocal_key VARCHAR(180), vocal_type VARCHAR(80), vocal_bytes BIGINT,
    timeline_payload MEDIUMTEXT,
    error_code VARCHAR(80),
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_ops_song_derivative UNIQUE (source_type,song_id,recording_id,source_fingerprint,kind)
);
CREATE INDEX idx_ops_song_job_claim ON ops_song_audio_job(state,next_attempt_at,created_at);
CREATE INDEX idx_ops_song_job_song ON ops_song_audio_job(source_type,song_id,created_at);
CREATE TABLE ops_song_audio_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    actor_id VARCHAR(36) NOT NULL, actor_name VARCHAR(100) NOT NULL,
    source_type VARCHAR(12) NOT NULL, song_id VARCHAR(80) NOT NULL,
    recording_id VARCHAR(80), action VARCHAR(32) NOT NULL, job_id VARCHAR(36),
    occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_ops_song_audio_audit_song ON ops_song_audio_audit(source_type,song_id,id);
INSERT INTO ops_access_role_permission(role_id,permission)
SELECT 'administrator',p.permission FROM (
    SELECT 'SONGS_VIEW' AS permission UNION ALL SELECT 'SONGS_DOWNLOAD'
    UNION ALL SELECT 'SONGS_PROCESS' UNION ALL SELECT 'SONGS_EDIT'
) p WHERE EXISTS (SELECT 1 FROM ops_access_role WHERE id='administrator')
AND NOT EXISTS (SELECT 1 FROM ops_access_role_permission r WHERE r.role_id='administrator' AND r.permission=p.permission);
