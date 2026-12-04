-- A history cursor may advance while paid receipts still await owner-scoped booking.
CREATE TABLE stripe_membership_receipt_check (
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  invoice_id VARCHAR(128) NOT NULL,
  attempt_id CHAR(36) NOT NULL,
  owner_id VARCHAR(36) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (merchant,environment,invoice_id),
  INDEX idx_membership_receipt_attempt (attempt_id,owner_id),
  FOREIGN KEY (attempt_id) REFERENCES stripe_membership_checkout(id),
  FOREIGN KEY (owner_id) REFERENCES creator(id)
) ENGINE=InnoDB;
