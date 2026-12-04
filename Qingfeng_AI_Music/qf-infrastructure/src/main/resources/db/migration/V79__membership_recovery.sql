-- Approved gross amount is immutable after the provider operation is started.
ALTER TABLE stripe_membership_upgrade ADD COLUMN total_minor BIGINT NULL;
CREATE TABLE membership_recovery_review (
  id VARCHAR(36) PRIMARY KEY,
  kind VARCHAR(24) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  expected_revision BIGINT NOT NULL,
  remote_id VARCHAR(128) NULL,
  employee_id VARCHAR(36) NOT NULL,
  note VARCHAR(1000) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  INDEX idx_membership_recovery_history(kind,target_id,created_at)
);
