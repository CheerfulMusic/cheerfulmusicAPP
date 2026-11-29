ALTER TABLE distribution_order_channel ADD COLUMN refunded BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE distribution_payment_attempt ADD COLUMN failure_code VARCHAR(80);

CREATE TABLE distribution_attempt_check (
    id VARCHAR(36) PRIMARY KEY,
    attempt_id VARCHAR(32) NOT NULL,
    source VARCHAR(16) NOT NULL,
    result VARCHAR(24) NOT NULL,
    failure_code VARCHAR(80),
    checked_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (attempt_id) REFERENCES distribution_payment_attempt (id)
);
CREATE INDEX ix_distribution_attempt_check ON distribution_attempt_check (attempt_id,checked_at,id);

CREATE TABLE distribution_refund_staff (
    staff_id VARCHAR(36) PRIMARY KEY
);

CREATE TABLE distribution_channel_refund (
    id VARCHAR(36) PRIMARY KEY,
    order_id VARCHAR(36) NOT NULL,
    platform_id VARCHAR(32) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    environment VARCHAR(16) NOT NULL,
    status VARCHAR(20) NOT NULL,
    request_reason VARCHAR(300) NOT NULL,
    requested_by VARCHAR(36) NOT NULL,
    requested_at TIMESTAMP(6) NOT NULL,
    reviewed_by VARCHAR(36),
    reviewed_at TIMESTAMP(6),
    review_note VARCHAR(300),
    receipt_id VARCHAR(128),
    receipt_by VARCHAR(36),
    receipt_at TIMESTAMP(6),
    resolved_at TIMESTAMP(6),
    FOREIGN KEY (order_id) REFERENCES distribution_payment (order_id),
    UNIQUE (provider,merchant,environment,receipt_id)
);
CREATE INDEX ix_distribution_channel_refund ON distribution_channel_refund (order_id,platform_id,status);
