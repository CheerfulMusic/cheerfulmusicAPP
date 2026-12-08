-- Candidates stay private until approved. Never rewrite earlier moderation decisions.
ALTER TABLE image_moderation ADD COLUMN source_cover_id VARCHAR(36) NULL;
ALTER TABLE image_moderation ADD COLUMN generated_candidate BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE image_moderation ADD COLUMN error_code VARCHAR(80) NULL;
ALTER TABLE image_moderation ADD COLUMN attempts INT NOT NULL DEFAULT 0;
ALTER TABLE image_moderation ADD COLUMN next_attempt_at TIMESTAMP(6) NULL;
ALTER TABLE image_moderation ADD COLUMN lease_token VARCHAR(36) NULL;
ALTER TABLE image_moderation ADD COLUMN lease_until TIMESTAMP(6) NULL;
ALTER TABLE image_moderation ADD COLUMN appealed_at TIMESTAMP(6) NULL;
ALTER TABLE image_moderation ADD COLUMN retained_until TIMESTAMP(6) NULL;
CREATE INDEX image_moderation_retry ON image_moderation(status,next_attempt_at);
CREATE INDEX image_moderation_cover ON image_moderation(target_id,source_cover_id);
CREATE INDEX image_moderation_retention ON image_moderation(retained_until);
