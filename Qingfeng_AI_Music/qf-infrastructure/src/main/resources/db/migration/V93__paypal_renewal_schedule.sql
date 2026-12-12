-- Preserve the buyer-approved first billing date across retries and worker recovery.
CREATE TABLE paypal_renewal_schedule (
  attempt_id VARCHAR(36) PRIMARY KEY,
  prior_invoice VARCHAR(120) NOT NULL,
  starts_at TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB;
