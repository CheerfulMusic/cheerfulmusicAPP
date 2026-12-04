-- USD catalog price and immutable CNY payment snapshot. No recurring mandate is created.
CREATE TABLE wechat_payment_quote (
  id VARCHAR(36) NOT NULL PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL,
  merchant VARCHAR(80) NOT NULL,
  environment VARCHAR(16) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  sku VARCHAR(120) NOT NULL,
  plan_code VARCHAR(40),
  from_plan VARCHAR(40),
  period_ref VARCHAR(120),
  starts_at TIMESTAMP(6),
  ends_at TIMESTAMP(6),
  credits BIGINT NOT NULL,
  usd_minor BIGINT NOT NULL,
  cny_minor BIGINT NOT NULL,
  exchange_rate DECIMAL(18,8) NOT NULL,
  rate_at TIMESTAMP(6) NOT NULL,
  expires_at TIMESTAMP(6) NOT NULL,
  order_id VARCHAR(36) UNIQUE,
  refund_minor BIGINT NOT NULL DEFAULT 0,
  unfunded BOOLEAN NOT NULL DEFAULT FALSE,
  review_required BOOLEAN NOT NULL DEFAULT FALSE,
  next_check TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  FOREIGN KEY (owner_id) REFERENCES creator(id),
  FOREIGN KEY (order_id) REFERENCES payment_order(id),
  CHECK (kind='MONTH' OR kind='TOPUP' OR kind='UPGRADE'),
  CHECK (usd_minor>0 AND cny_minor>0 AND credits>0 AND exchange_rate>0),
  CHECK (refund_minor>=0 AND refund_minor<=cny_minor)
) ENGINE=InnoDB;
CREATE INDEX idx_wechat_quote_owner ON wechat_payment_quote(owner_id,created_at);
CREATE INDEX idx_wechat_quote_period ON wechat_payment_quote(period_ref,kind);
CREATE INDEX idx_wechat_quote_sweep ON wechat_payment_quote(merchant,environment,next_check);
