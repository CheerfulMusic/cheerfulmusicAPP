-- Legacy payment_order may use a different collation from the database default.
SET @qf_wechat_h5_ddl = (
  SELECT CONCAT('CREATE TABLE wechat_h5_payment (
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
) ENGINE=InnoDB DEFAULT CHARACTER SET ', CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='payment_order' AND COLUMN_NAME='id'
);
PREPARE qf_wechat_h5_ddl FROM @qf_wechat_h5_ddl;
EXECUTE qf_wechat_h5_ddl;
DEALLOCATE PREPARE qf_wechat_h5_ddl;
SET @qf_wechat_h5_ddl = NULL;
