-- Keep the last public value while a private candidate is retried or manually reviewed.
ALTER TABLE text_moderation MODIFY COLUMN body VARCHAR(1500) NOT NULL;
ALTER TABLE text_moderation MODIFY COLUMN previous_body VARCHAR(1500) NOT NULL;
ALTER TABLE text_moderation ADD COLUMN error_code VARCHAR(80) NULL;
ALTER TABLE text_moderation ADD COLUMN attempts INT NOT NULL DEFAULT 0;
ALTER TABLE text_moderation ADD COLUMN next_attempt_at TIMESTAMP(6) NULL;
ALTER TABLE text_moderation ADD COLUMN lease_token VARCHAR(36) NULL;
ALTER TABLE text_moderation ADD COLUMN lease_until TIMESTAMP(6) NULL;
ALTER TABLE text_moderation ADD COLUMN appealed_at TIMESTAMP(6) NULL;
CREATE INDEX text_moderation_retry ON text_moderation(status,next_attempt_at);
