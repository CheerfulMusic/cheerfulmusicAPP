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
    reviewed_at TIMESTAMP(6)
);

-- Existing creator IDs can have a different collation from the current database default.
/*!80000 SET @qf_image_review_creator_column = (
    SELECT CONCAT('ALTER TABLE image_moderation MODIFY COLUMN creator_id VARCHAR(36) CHARACTER SET ',
                  CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NOT NULL')
      FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'creator' AND COLUMN_NAME = 'id'
) */;

/*!80000 PREPARE qf_image_review_creator_ddl FROM @qf_image_review_creator_column */;

/*!80000 EXECUTE qf_image_review_creator_ddl */;

/*!80000 DEALLOCATE PREPARE qf_image_review_creator_ddl */;

/*!80000 SET @qf_image_review_creator_column = NULL */;

ALTER TABLE image_moderation
    ADD CONSTRAINT fk_image_moderation_creator FOREIGN KEY (creator_id) REFERENCES creator(id);

CREATE INDEX image_moderation_target ON image_moderation (creator_id, target_id, kind, queue_position);

CREATE INDEX image_moderation_pending ON image_moderation (status, queue_position);
