ALTER TABLE p0_credit_batch ADD COLUMN available_from TIMESTAMP(6) NULL;
ALTER TABLE p0_credit_batch ADD COLUMN available_until TIMESTAMP(6) NULL;
ALTER TABLE p0_credit_batch ADD CONSTRAINT chk_membership_credit_window CHECK (
  (available_from IS NULL AND available_until IS NULL) OR
  (source_type = 'MONTHLY' AND membership_period_ref IS NOT NULL
    AND available_from IS NOT NULL AND available_until IS NOT NULL
    AND available_from < available_until)
);
