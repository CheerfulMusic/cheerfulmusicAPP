-- Existing CNY quotes keep their original rate. USD passes never use a conversion.
ALTER TABLE wechat_payment_quote MODIFY COLUMN cny_minor BIGINT NULL;
ALTER TABLE wechat_payment_quote MODIFY COLUMN exchange_rate DECIMAL(18,8) NULL;
ALTER TABLE wechat_payment_quote MODIFY COLUMN rate_at TIMESTAMP(6) NULL;
ALTER TABLE wechat_payment_quote ADD COLUMN pass_method VARCHAR(16);
ALTER TABLE wechat_payment_quote ADD CONSTRAINT chk_pass_payment CHECK (
 (pass_method IS NULL AND cny_minor IS NOT NULL AND exchange_rate IS NOT NULL AND rate_at IS NOT NULL)
 OR (pass_method IS NOT NULL AND pass_method IN ('card','apple_pay','paypal') AND kind='MONTH'
     AND cny_minor IS NULL AND exchange_rate IS NULL AND rate_at IS NULL AND refund_minor<=usd_minor)
);
-- Match the legacy order key even if the database default collation has changed.
SET @qf_pass_refund_ddl = (
 SELECT CONCAT('CREATE TABLE membership_pass_refund (
 order_id VARCHAR(36) NOT NULL,
 refund_id VARCHAR(128) NOT NULL,
 amount_minor BIGINT NOT NULL,
 PRIMARY KEY(order_id,refund_id),
 FOREIGN KEY (order_id) REFERENCES payment_order(id),
 CHECK (amount_minor>0)
) ENGINE=InnoDB DEFAULT CHARACTER SET ', CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME)
 FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='payment_order' AND COLUMN_NAME='id'
);
PREPARE qf_pass_refund_ddl FROM @qf_pass_refund_ddl;
EXECUTE qf_pass_refund_ddl;
DEALLOCATE PREPARE qf_pass_refund_ddl;
SET @qf_pass_refund_ddl = NULL;
