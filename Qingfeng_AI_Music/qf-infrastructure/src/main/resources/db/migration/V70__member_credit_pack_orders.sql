ALTER TABLE payment_order
  ADD COLUMN topup_period_ref VARCHAR(120) NULL,
  ADD COLUMN topup_ends_at TIMESTAMP(6) NULL,
  ADD CONSTRAINT fk_order_topup_period FOREIGN KEY (topup_period_ref, creator_id)
    REFERENCES membership_period(invoice_ref, owner_id),
  ADD CONSTRAINT chk_order_topup_expiry CHECK (
    (topup_period_ref IS NULL AND topup_ends_at IS NULL) OR
    (topup_period_ref IS NOT NULL AND topup_ends_at IS NOT NULL AND topup_ends_at > created_at)
  );
