CREATE TABLE stripe_checkout_request (
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  reference_id VARCHAR(36) NOT NULL,
  request_json LONGTEXT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (merchant,environment,kind,reference_id)
) ENGINE=InnoDB;
