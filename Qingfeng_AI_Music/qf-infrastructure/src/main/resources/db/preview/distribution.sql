CREATE TABLE IF NOT EXISTS distribution_order (
    id VARCHAR(36) PRIMARY KEY,
    creator_id VARCHAR(64) NOT NULL,
    request_key VARCHAR(36) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    revision BIGINT NOT NULL,
    payload TEXT NOT NULL,
    audio_type VARCHAR(64) NOT NULL,
    audio_data LONGBLOB NOT NULL,
    cover_data MEDIUMBLOB,
    evidence_data MEDIUMBLOB,
    CONSTRAINT uq_distribution_request UNIQUE (creator_id, request_key)
);

CREATE TABLE IF NOT EXISTS distribution_submission (
    order_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    payload TEXT NOT NULL,
    cover_data MEDIUMBLOB,
    evidence_data MEDIUMBLOB,
    PRIMARY KEY (order_id, revision),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);

CREATE TABLE IF NOT EXISTS distribution_review_audit (
    order_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    staff_id VARCHAR(36) NOT NULL,
    action VARCHAR(24) NOT NULL,
    platform_id VARCHAR(32),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (order_id, revision),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);
