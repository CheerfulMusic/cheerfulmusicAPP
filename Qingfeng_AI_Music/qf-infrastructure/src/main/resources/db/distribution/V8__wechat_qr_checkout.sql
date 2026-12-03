ALTER TABLE distribution_payment ADD COLUMN wechat_qr BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE distribution_payment_attempt ADD COLUMN wechat_qr BOOLEAN NOT NULL DEFAULT FALSE;
