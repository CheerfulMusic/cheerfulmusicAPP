CREATE TABLE membership_subscription (
  subscription_ref VARCHAR(120) NOT NULL PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL,
  UNIQUE KEY uq_membership_subscription_owner (subscription_ref, owner_id),
  FOREIGN KEY (owner_id) REFERENCES creator(id)
) ENGINE=InnoDB;

CREATE TABLE membership_period (
  invoice_ref VARCHAR(120) NOT NULL PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL,
  subscription_ref VARCHAR(120) NOT NULL,
  plan_code VARCHAR(40) NOT NULL,
  starts_at TIMESTAMP(6) NOT NULL,
  ends_at TIMESTAMP(6) NOT NULL,
  monthly_credits BIGINT NOT NULL,
  price_minor BIGINT NOT NULL,
  currency CHAR(3) NOT NULL,
  UNIQUE KEY uq_membership_subscription_cycle (subscription_ref, starts_at),
  UNIQUE KEY uq_membership_period_owner (invoice_ref, owner_id),
  INDEX idx_membership_owner_period (owner_id, ends_at, starts_at),
  FOREIGN KEY (owner_id) REFERENCES creator(id),
  FOREIGN KEY (subscription_ref, owner_id) REFERENCES membership_subscription(subscription_ref, owner_id),
  CHECK (starts_at < ends_at AND monthly_credits > 0 AND price_minor > 0)
) ENGINE=InnoDB;

ALTER TABLE p0_credit_batch ADD COLUMN membership_period_ref VARCHAR(120) NULL;
ALTER TABLE p0_credit_batch ADD CONSTRAINT fk_batch_membership_owner
  FOREIGN KEY (membership_period_ref, owner_id) REFERENCES membership_period(invoice_ref, owner_id);
