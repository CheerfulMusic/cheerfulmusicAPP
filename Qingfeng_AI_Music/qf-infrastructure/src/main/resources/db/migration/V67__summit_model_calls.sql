CREATE TABLE summit_lyric_run (
    job_id CHAR(64) NOT NULL PRIMARY KEY,
    provider VARCHAR(12) NOT NULL,
    model_name VARCHAR(100) NOT NULL,
    account_scope VARCHAR(70) NOT NULL,
    day_start TIMESTAMP NOT NULL,
    held_tokens BIGINT NOT NULL,
    held_requests INT NOT NULL,
    outcome VARCHAR(12),
    finished_at TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL,
    INDEX ix_summit_lyric_finish (finished_at,outcome,provider)
);

CREATE TABLE summit_lyric_call (
    job_id CHAR(64) NOT NULL,
    step_no INT NOT NULL,
    attempt INT NOT NULL,
    provider VARCHAR(12) NOT NULL,
    model_name VARCHAR(100) NOT NULL,
    attempt_key CHAR(36) NOT NULL,
    state VARCHAR(12) NOT NULL,
    input_hash CHAR(64) NOT NULL,
    response_body MEDIUMTEXT,
    receipt_id VARCHAR(160),
    reserved_tokens BIGINT NOT NULL,
    actual_tokens BIGINT,
    http_status INT,
    sent_at TIMESTAMP(6) NOT NULL,
    resolved_at TIMESTAMP(6),
    PRIMARY KEY (job_id,step_no,attempt),
    INDEX ix_summit_lyric_state (state,sent_at),
    INDEX ix_summit_lyric_sent (sent_at,provider,step_no,state)
);

CREATE TABLE summit_text_gate (
    account_scope VARCHAR(70) PRIMARY KEY,
    next_send_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE summit_cover_gate (
    id INT PRIMARY KEY,
    next_submit_at TIMESTAMP(6) NOT NULL
);
INSERT INTO summit_cover_gate(id,next_submit_at) VALUES (1,'2000-01-01 00:00:00');

CREATE TABLE summit_cover_attempt (
    attempt_key CHAR(36) PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL,
    stage VARCHAR(12) NOT NULL,
    state VARCHAR(12) NOT NULL,
    sent_at TIMESTAMP(6) NOT NULL,
    resolved_at TIMESTAMP(6),
    provider_code VARCHAR(100),
    INDEX ix_summit_cover_job (job_id,stage,sent_at),
    INDEX ix_summit_cover_state (state,sent_at),
    INDEX ix_summit_cover_sent (sent_at,stage,state)
);
