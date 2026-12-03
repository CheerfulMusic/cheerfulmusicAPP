CREATE TABLE distribution_payment_financial_event (
    provider VARCHAR(32) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    environment VARCHAR(16) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    resource_id VARCHAR(128) NOT NULL,
    order_id VARCHAR(36) NOT NULL,
    capture_id VARCHAR(128) NOT NULL,
    currency CHAR(3) NOT NULL,
    paid_minor BIGINT NOT NULL,
    affected_minor BIGINT NOT NULL,
    state VARCHAR(20) NOT NULL,
    version BIGINT NOT NULL,
    loss_minor BIGINT NOT NULL DEFAULT 0,
    withdrawal_id VARCHAR(128),
    return_id VARCHAR(128),
    proof_json TEXT,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (provider,merchant,environment,kind,resource_id),
    UNIQUE (provider,merchant,environment,withdrawal_id),
    UNIQUE (provider,merchant,environment,return_id),
    FOREIGN KEY (order_id) REFERENCES distribution_payment(order_id)
);
CREATE INDEX ix_distribution_financial_order ON distribution_payment_financial_event(order_id,state);
