CREATE TABLE membership_pack_carry (
  period_ref VARCHAR(120) NOT NULL PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL,
  remainder_cents INTEGER NOT NULL DEFAULT 0,
  FOREIGN KEY (period_ref,owner_id) REFERENCES membership_period(invoice_ref,owner_id),
  CHECK (remainder_cents BETWEEN 0 AND 12)
);

CREATE TABLE membership_pack_payment (
  order_id VARCHAR(36) NOT NULL PRIMARY KEY,
  period_ref VARCHAR(120) NOT NULL,
  principal_cents BIGINT NOT NULL,
  receipt_credits BIGINT NOT NULL,
  net_cents BIGINT NOT NULL,
  frozen BOOLEAN NOT NULL DEFAULT FALSE,
  FOREIGN KEY (order_id) REFERENCES payment_order(id),
  FOREIGN KEY (period_ref) REFERENCES membership_pack_carry(period_ref),
  CHECK (principal_cents >= 100 AND receipt_credits > 0 AND net_cents >= 0 AND net_cents <= principal_cents)
);
