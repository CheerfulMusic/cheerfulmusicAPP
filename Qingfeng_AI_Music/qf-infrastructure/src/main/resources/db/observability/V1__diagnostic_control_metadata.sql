-- Separate, explicitly operated observability migration stream, never core Flyway startup.
-- Small control metadata only. Trace/SQL records are stored in the independent observability backend.
CREATE TABLE diagnostic_authorization (
 subject_id VARCHAR(36) PRIMARY KEY,
 creator_id VARCHAR(36) NOT NULL,
 token_hash CHAR(64) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL,
 revoked_at TIMESTAMP(6) NULL,
 purge_after TIMESTAMP(6) NULL,
 purged_at TIMESTAMP(6) NULL,
 INDEX ix_diagnostic_creator (creator_id, expires_at),
 UNIQUE INDEX uq_diagnostic_token_hash (token_hash),
 INDEX ix_diagnostic_purge (revoked_at, purged_at)
);
CREATE TABLE diagnostic_task_context (
 task_id VARCHAR(36) PRIMARY KEY,
 subject_id VARCHAR(36) NOT NULL,
 traceparent VARCHAR(55) NOT NULL,
 queued_at TIMESTAMP(6) NOT NULL,
 attempts INTEGER NOT NULL DEFAULT 0,
 expires_at TIMESTAMP(6) NOT NULL,
 INDEX ix_diagnostic_task_subject (subject_id, expires_at)
);
