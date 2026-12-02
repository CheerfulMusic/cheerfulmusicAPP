CREATE TABLE summit_reward_campaign (
    id VARCHAR(32) NOT NULL PRIMARY KEY,
    capacity INTEGER NOT NULL,
    issued INTEGER NOT NULL DEFAULT 0,
    CHECK (capacity = 118),
    CHECK (issued >= 0 AND issued <= capacity)
);
INSERT INTO summit_reward_campaign(id,capacity,issued) VALUES ('new-york-2026',118,0);

CREATE TABLE summit_reward (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    creator_id VARCHAR(36) NOT NULL UNIQUE,
    work_id VARCHAR(36) NOT NULL,
    task_id VARCHAR(36) NOT NULL,
    song_title VARCHAR(255) NOT NULL,
    serial_no INTEGER UNIQUE,
    awarded_at TIMESTAMP(6) NOT NULL,
    seen_at TIMESTAMP(6),
    claimed_at TIMESTAMP(6),
    claimed_by VARCHAR(36),
    claim_request VARCHAR(36) UNIQUE,
    code_hash VARCHAR(64) UNIQUE,
    code_expires_at TIMESTAMP(6),
    CHECK (serial_no IS NULL OR (serial_no >= 1 AND serial_no <= 118)),
    CHECK ((claimed_at IS NULL AND claimed_by IS NULL AND claim_request IS NULL)
        OR (serial_no IS NOT NULL AND claimed_at IS NOT NULL AND claimed_by IS NOT NULL AND claim_request IS NOT NULL))
);
CREATE INDEX idx_summit_reward_work ON summit_reward(work_id);

CREATE TABLE summit_reward_code (
    token_hash VARCHAR(64) NOT NULL PRIMARY KEY,
    reward_id VARCHAR(36) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE summit_reward_staff_limit (
    staff_id VARCHAR(36) NOT NULL PRIMARY KEY,
    window_start BIGINT NOT NULL,
    attempts INTEGER NOT NULL
);
