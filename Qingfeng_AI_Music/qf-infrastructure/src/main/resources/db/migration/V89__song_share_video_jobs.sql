CREATE TABLE song_share_video_job (
    job_key VARCHAR(129) NOT NULL PRIMARY KEY,
    payload MEDIUMTEXT NULL,
    state VARCHAR(16) NOT NULL,
    phase VARCHAR(24) NULL,
    attempts INT NOT NULL DEFAULT 0,
    lease_token VARCHAR(36) NULL,
    lease_until TIMESTAMP(6) NULL,
    next_attempt_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    INDEX idx_share_video_pending (state,next_attempt_at,lease_until)
);
