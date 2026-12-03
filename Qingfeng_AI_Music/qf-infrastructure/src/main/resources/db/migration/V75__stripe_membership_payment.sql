CREATE TABLE stripe_membership_payment (
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  payment_intent_id VARCHAR(128) NOT NULL,
  charge_id VARCHAR(128) NOT NULL,
  customer_id VARCHAR(128) NOT NULL,
  invoice_ref VARCHAR(120) NOT NULL,
  owner_id VARCHAR(36) NOT NULL,
  refund_minor BIGINT NOT NULL,
  refund_review_minor BIGINT NOT NULL,
  dispute_status VARCHAR(32) NOT NULL,
  unfunded BOOLEAN NOT NULL,
  review_required BOOLEAN NOT NULL,
  financial_evidence TEXT NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  checked_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (merchant, environment, payment_intent_id),
  UNIQUE KEY uq_membership_payment_charge (merchant, environment, charge_id),
  UNIQUE KEY uq_membership_payment_invoice (invoice_ref),
  INDEX idx_membership_payment_review (review_required, checked_at, invoice_ref),
  FOREIGN KEY (invoice_ref, owner_id) REFERENCES membership_period(invoice_ref, owner_id),
  CHECK (refund_minor >= 0 AND refund_review_minor >= 0)
) ENGINE=InnoDB;

CREATE TABLE stripe_membership_payment_review (
  invoice_ref VARCHAR(120) NOT NULL,
  financial_revision BIGINT NOT NULL,
  employee_id VARCHAR(36) NOT NULL,
  note VARCHAR(500) NOT NULL,
  reviewed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (invoice_ref, financial_revision),
  FOREIGN KEY (invoice_ref) REFERENCES stripe_membership_payment(invoice_ref)
) ENGINE=InnoDB;
