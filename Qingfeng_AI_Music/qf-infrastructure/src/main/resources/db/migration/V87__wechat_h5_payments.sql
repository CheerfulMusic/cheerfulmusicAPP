CREATE TABLE wechat_h5_payment (
  order_id VARCHAR(36) NOT NULL PRIMARY KEY,
  merchant VARCHAR(128) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  return_url VARCHAR(512) NOT NULL,
  confirmation_at TIMESTAMP(6) NULL,
  checkout_url VARCHAR(2048) NULL,
  cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
  next_check TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  CONSTRAINT fk_wechat_h5_order FOREIGN KEY (order_id) REFERENCES payment_order(id),
  INDEX idx_wechat_h5_due (merchant, environment, next_check)
) ENGINE=InnoDB;
