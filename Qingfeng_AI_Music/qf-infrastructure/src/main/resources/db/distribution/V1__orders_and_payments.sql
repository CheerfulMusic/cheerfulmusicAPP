CREATE TABLE distribution_order (
    id VARCHAR(36) PRIMARY KEY,
    creator_id VARCHAR(64) NOT NULL,
    request_key VARCHAR(36) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    revision BIGINT NOT NULL,
    payload TEXT NOT NULL,
    audio_type VARCHAR(64) NOT NULL,
    audio_data LONGBLOB NOT NULL,
    cover_data MEDIUMBLOB,
    evidence_data MEDIUMBLOB,
    CONSTRAINT uq_distribution_request UNIQUE (creator_id, request_key)
);

CREATE TABLE distribution_submission (
    order_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    payload TEXT NOT NULL,
    cover_data MEDIUMBLOB,
    evidence_data MEDIUMBLOB,
    PRIMARY KEY (order_id, revision),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);

CREATE TABLE distribution_review_audit (
    order_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    staff_id VARCHAR(36) NOT NULL,
    action VARCHAR(24) NOT NULL,
    platform_id VARCHAR(32),
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (order_id, revision),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);

CREATE TABLE distribution_payment (
    order_id VARCHAR(36) PRIMARY KEY,
    creator_id VARCHAR(64) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    environment VARCHAR(16) NOT NULL,
    currency CHAR(3) NOT NULL,
    amount_minor BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    session_id VARCHAR(128),
    intent_id VARCHAR(128),
    failure_code VARCHAR(80),
    refunded_minor BIGINT NOT NULL DEFAULT 0,
    refund_status VARCHAR(20) NOT NULL DEFAULT 'NONE',
    created_at TIMESTAMP(6) NOT NULL,
    checked_at TIMESTAMP(6),
    UNIQUE (provider, merchant, environment, session_id),
    UNIQUE (provider, merchant, environment, intent_id),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);

CREATE INDEX ix_distribution_payment_creator ON distribution_payment (creator_id, created_at, order_id);
CREATE INDEX ix_distribution_payment_status ON distribution_payment (status, checked_at, created_at);

CREATE TABLE distribution_refund (
    provider VARCHAR(32) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    environment VARCHAR(16) NOT NULL,
    refund_id VARCHAR(128) NOT NULL,
    order_id VARCHAR(36) NOT NULL,
    amount_minor BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (provider, merchant, environment, refund_id),
    FOREIGN KEY (order_id) REFERENCES distribution_payment (order_id)
);

CREATE INDEX ix_distribution_refund_order ON distribution_refund (order_id);
