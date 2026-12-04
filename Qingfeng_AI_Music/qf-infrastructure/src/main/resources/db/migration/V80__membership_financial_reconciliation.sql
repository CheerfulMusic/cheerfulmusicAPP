ALTER TABLE paypal_membership_payment ADD COLUMN financial_evidence TEXT NULL;
ALTER TABLE paypal_membership_payment ADD COLUMN revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE stripe_membership_upgrade ADD COLUMN review_required BOOLEAN NULL;
ALTER TABLE stripe_membership_upgrade ADD COLUMN unfunded BOOLEAN NULL;
ALTER TABLE stripe_membership_checkout ADD COLUMN pending_invoice_cursor VARCHAR(128) NULL;
CREATE TABLE stripe_membership_invoice (
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  invoice_id VARCHAR(128) NOT NULL,
  owner_id VARCHAR(36) NOT NULL,
  subscription_id VARCHAR(128) NOT NULL,
  plan_code VARCHAR(40) NOT NULL,
  amount_minor BIGINT NOT NULL,
  monthly_credits BIGINT NOT NULL,
  currency CHAR(3) NOT NULL,
  state VARCHAR(32) NOT NULL,
  starts_at TIMESTAMP(6) NOT NULL,
  ends_at TIMESTAMP(6) NOT NULL,
  provider_created_at TIMESTAMP(6) NOT NULL,
  checked_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  revision BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY(merchant,environment,invoice_id),
  INDEX idx_membership_invoice_owner(owner_id,provider_created_at),
  INDEX idx_membership_invoice_due(merchant,environment,state,checked_at),
  CHECK (amount_minor>=0 AND monthly_credits>0 AND starts_at<ends_at)
);
