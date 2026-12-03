-- Administrative gifts are independent of paid invoices and subscription billing.
CREATE TABLE ops_user_entitlement_operation (
    request_id VARCHAR(36) NOT NULL PRIMARY KEY,
    actor_id VARCHAR(36) NOT NULL,
    actor_name VARCHAR(100) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    amount BIGINT NOT NULL DEFAULT 0,
    plan_code VARCHAR(40),
    days INTEGER NOT NULL DEFAULT 0,
    reason VARCHAR(24) NOT NULL,
    note VARCHAR(1000) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    balance_before BIGINT NOT NULL,
    balance_after BIGINT NOT NULL,
    starts_at TIMESTAMP(6),
    ends_at TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (owner_id) REFERENCES creator(id),
    CHECK ((kind='CREDITS' AND amount>0 AND days=0 AND plan_code IS NULL AND starts_at IS NULL AND ends_at IS NULL)
        OR (kind='MEMBERSHIP' AND amount=0 AND days>0 AND plan_code IS NOT NULL
            AND starts_at IS NOT NULL AND ends_at IS NOT NULL AND starts_at<ends_at))
);
CREATE INDEX idx_ops_entitlement_owner ON ops_user_entitlement_operation(owner_id,created_at,request_id);
CREATE INDEX idx_ops_entitlement_actor ON ops_user_entitlement_operation(actor_id,created_at);

CREATE TABLE membership_gift (
    operation_id VARCHAR(36) NOT NULL PRIMARY KEY,
    owner_id VARCHAR(36) NOT NULL,
    plan_code VARCHAR(40) NOT NULL,
    starts_at TIMESTAMP(6) NOT NULL,
    ends_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (operation_id) REFERENCES ops_user_entitlement_operation(request_id),
    FOREIGN KEY (owner_id) REFERENCES creator(id),
    CHECK (starts_at<ends_at)
);
CREATE INDEX idx_membership_gift_owner ON membership_gift(owner_id,starts_at,ends_at);
