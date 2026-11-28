CREATE TABLE creator (id VARCHAR(36) PRIMARY KEY);
CREATE TABLE creator_google_identity (creator_id VARCHAR(36) PRIMARY KEY);
CREATE TABLE creator_oidc_identity (creator_id VARCHAR(36) PRIMARY KEY);
CREATE TABLE ops_staff (id VARCHAR(36) PRIMARY KEY, display_name VARCHAR(100) NOT NULL);

CREATE TABLE payment_webhook_inbox (
    provider VARCHAR(24) NOT NULL,
    merchant_scope VARCHAR(128) NOT NULL,
    env_scope VARCHAR(16) NOT NULL,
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
    PRIMARY KEY (provider, merchant_scope, env_scope, event_id)
);
CREATE INDEX idx_payment_inbox_due ON payment_webhook_inbox(provider, merchant_scope, env_scope, status, next_attempt_at, lease_until);

CREATE TABLE payment_inbox_review (
  id VARCHAR(36) NOT NULL PRIMARY KEY,
  provider VARCHAR(24) NOT NULL,
  merchant_scope VARCHAR(128) NOT NULL,
  env_scope VARCHAR(16) NOT NULL,
  event_id VARCHAR(128) NOT NULL,
  reviewer VARCHAR(128) NOT NULL,
  reason VARCHAR(1000) NOT NULL,
  action VARCHAR(24) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY(provider, merchant_scope, env_scope, event_id)
    REFERENCES payment_webhook_inbox(provider, merchant_scope, env_scope, event_id),
  CHECK(action='RESUME')
);

CREATE TABLE payment_inbox_attempt (
  id VARCHAR(36) NOT NULL PRIMARY KEY,
  provider VARCHAR(24) NOT NULL,
  merchant_scope VARCHAR(128) NOT NULL,
  env_scope VARCHAR(16) NOT NULL,
  event_id VARCHAR(128) NOT NULL,
  attempt INTEGER NOT NULL,
  result VARCHAR(24) NOT NULL,
  evidence_id VARCHAR(512),
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT fk_payment_inbox_attempt_event FOREIGN KEY(provider,merchant_scope,env_scope,event_id)
    REFERENCES payment_webhook_inbox(provider,merchant_scope,env_scope,event_id),
  CONSTRAINT chk_payment_inbox_attempt_number CHECK(attempt>=0),
  CONSTRAINT chk_payment_inbox_attempt_result CHECK(result IN('WAITING','DONE','FAILED','MANUAL'))
);
CREATE INDEX idx_payment_attempt_scope_created ON payment_inbox_attempt(provider,merchant_scope,env_scope,event_id,created_at);
