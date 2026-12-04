CREATE TABLE paypal_membership_checkout (
  id VARCHAR(36) PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL,
  active_owner VARCHAR(36) NULL,
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  plan_code VARCHAR(40) NOT NULL,
  plan_id VARCHAR(128) NOT NULL,
  price_minor INT NOT NULL,
  monthly_credits INT NOT NULL,
  subscription_id VARCHAR(128) NULL,
  state VARCHAR(32) NOT NULL DEFAULT 'CREATING',
  cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  next_check TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  revision BIGINT NOT NULL DEFAULT 0,
  UNIQUE KEY uq_paypal_membership_owner (active_owner),
  UNIQUE KEY uq_paypal_membership_subscription (merchant,environment,subscription_id),
  INDEX idx_paypal_membership_due (next_check)
);

CREATE TABLE paypal_membership_payment (
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  transaction_id VARCHAR(128) NOT NULL,
  subscription_id VARCHAR(128) NOT NULL,
  owner_id VARCHAR(36) NOT NULL,
  invoice_ref VARCHAR(120) NOT NULL,
  paid_at TIMESTAMP(6) NOT NULL,
  unfunded BOOLEAN NOT NULL DEFAULT FALSE,
  checked_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (merchant,environment,transaction_id),
  UNIQUE KEY uq_paypal_membership_invoice (invoice_ref),
  INDEX idx_paypal_membership_payment_owner (owner_id,subscription_id)
);
