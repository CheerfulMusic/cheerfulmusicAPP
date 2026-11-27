CREATE TABLE creator (id VARCHAR(36) PRIMARY KEY);
CREATE TABLE creator_google_identity (creator_id VARCHAR(36) PRIMARY KEY);
CREATE TABLE creator_oidc_identity (creator_id VARCHAR(36) PRIMARY KEY);

CREATE TABLE payment_webhook_inbox (
    provider VARCHAR(24) NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(96) NOT NULL,
    payload TEXT NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL,
    lease_token VARCHAR(36),
    lease_until TIMESTAMP(6),
    last_error VARCHAR(80),
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (provider, event_id)
);
CREATE INDEX idx_payment_inbox_due ON payment_webhook_inbox(status, next_attempt_at, lease_until);
