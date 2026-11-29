CREATE TABLE distribution_payment_attempt (
    id VARCHAR(32) PRIMARY KEY,
    order_id VARCHAR(36) NOT NULL,
    method VARCHAR(20) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    environment VARCHAR(16) NOT NULL,
    currency CHAR(3) NOT NULL,
    amount_minor BIGINT NOT NULL,
    platform_amounts TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    remote_id VARCHAR(128),
    transaction_id VARCHAR(128),
    actual_method VARCHAR(20),
    created_at TIMESTAMP(6) NOT NULL,
    capture_started_at TIMESTAMP(6),
    checked_at TIMESTAMP(6),
    UNIQUE (provider, merchant, environment, remote_id),
    UNIQUE (provider, merchant, environment, transaction_id),
    FOREIGN KEY (order_id) REFERENCES distribution_payment (order_id)
);

ALTER TABLE distribution_payment ADD COLUMN active_attempt_id VARCHAR(32);
CREATE INDEX ix_distribution_attempt_reconcile
    ON distribution_payment_attempt (provider, merchant, environment, status, checked_at, created_at);
CREATE INDEX ix_distribution_attempt_order ON distribution_payment_attempt (order_id, created_at);
