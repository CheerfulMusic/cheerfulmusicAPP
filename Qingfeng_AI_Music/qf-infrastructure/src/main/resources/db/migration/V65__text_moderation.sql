CREATE TABLE text_moderation (
    queue_position BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    id VARCHAR(36) NOT NULL UNIQUE,
    creator_id VARCHAR(36) NOT NULL,
    target_id VARCHAR(36) NOT NULL,
    target_version BIGINT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL,
    body VARCHAR(500) NOT NULL,
    previous_body VARCHAR(500) NOT NULL,
    provider_request_id VARCHAR(128),
    provider_labels VARCHAR(500),
    reviewed_by VARCHAR(36),
    review_note VARCHAR(300),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    reviewed_at TIMESTAMP(6)
);
CREATE INDEX text_moderation_target ON text_moderation (creator_id, target_id, target_version, kind, queue_position);
CREATE INDEX text_moderation_pending ON text_moderation (status, queue_position);
