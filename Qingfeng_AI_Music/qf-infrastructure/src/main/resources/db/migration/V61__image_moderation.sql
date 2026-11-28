CREATE TABLE image_moderation (
    queue_position BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    id VARCHAR(36) NOT NULL UNIQUE,
    creator_id VARCHAR(36) NOT NULL,
    target_id VARCHAR(36) NOT NULL,
    kind VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL,
    target_version BIGINT,
    media_type VARCHAR(16) NOT NULL,
    image_bytes MEDIUMBLOB,
    provider_request_id VARCHAR(128),
    provider_labels VARCHAR(1000),
    reviewed_by VARCHAR(36),
    review_note VARCHAR(300),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    reviewed_at TIMESTAMP(6),
    FOREIGN KEY (creator_id) REFERENCES creator(id)
);
CREATE INDEX image_moderation_target ON image_moderation (creator_id, target_id, kind, queue_position);
CREATE INDEX image_moderation_pending ON image_moderation (status, queue_position);
