CREATE TABLE creation_quote (
    id CHAR(36) PRIMARY KEY,
    creator_id VARCHAR(64) NOT NULL,
    request_key VARCHAR(100) NOT NULL,
    action_name VARCHAR(32) NOT NULL,
    work_id VARCHAR(64),
    work_version BIGINT NOT NULL,
    quick_flow CHAR(36),
    retry_basis VARCHAR(100),
    intent_hash CHAR(64) NOT NULL,
    music_price BIGINT NOT NULL,
    lyrics_price BIGINT NOT NULL,
    rewrite_price BIGINT NOT NULL,
    avatar_price BIGINT NOT NULL,
    video_price BIGINT NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    confirmed_at TIMESTAMP(6),
    UNIQUE (creator_id, request_key)
);

-- Match the existing task identifiers; the database default may have changed since V28.
/*!80000 SET @qf_quote_charset = (
    SELECT CHARACTER_SET_NAME FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'quick_creation' AND COLUMN_NAME = 'work_id'
) */;
/*!80000 SET @qf_quote_collation = (
    SELECT COLLATION_NAME FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'quick_creation' AND COLUMN_NAME = 'work_id'
) */;
/*!80000 SET @qf_quote_ddl = CONCAT('ALTER TABLE creation_quote CONVERT TO CHARACTER SET ', @qf_quote_charset, ' COLLATE ', @qf_quote_collation) */;
/*!80000 PREPARE qf_quote_statement FROM @qf_quote_ddl */;
/*!80000 EXECUTE qf_quote_statement */;
/*!80000 DEALLOCATE PREPARE qf_quote_statement */;

CREATE INDEX idx_creation_quote_expiry ON creation_quote(creator_id, confirmed_at, expires_at);

CREATE TABLE creation_quote_use (
    quote_id CHAR(36) NOT NULL,
    item VARCHAR(16) NOT NULL,
    business_key VARCHAR(100) NOT NULL,
    amount BIGINT NOT NULL,
    PRIMARY KEY (quote_id, item)
);

/*!80000 SET @qf_quote_ddl = CONCAT('ALTER TABLE creation_quote_use CONVERT TO CHARACTER SET ', @qf_quote_charset, ' COLLATE ', @qf_quote_collation) */;
/*!80000 PREPARE qf_quote_statement FROM @qf_quote_ddl */;
/*!80000 EXECUTE qf_quote_statement */;
/*!80000 DEALLOCATE PREPARE qf_quote_statement */;

ALTER TABLE creation_quote_use ADD CONSTRAINT fk_creation_quote_use_quote FOREIGN KEY (quote_id) REFERENCES creation_quote(id);

ALTER TABLE quick_creation ADD COLUMN quote_id CHAR(36);

/*!80000 SET @qf_quote_ddl = CONCAT('ALTER TABLE quick_creation MODIFY COLUMN quote_id CHAR(36) CHARACTER SET ', @qf_quote_charset, ' COLLATE ', @qf_quote_collation, ' NULL') */;
/*!80000 PREPARE qf_quote_statement FROM @qf_quote_ddl */;
/*!80000 EXECUTE qf_quote_statement */;
/*!80000 DEALLOCATE PREPARE qf_quote_statement */;
/*!80000 SET @qf_quote_charset = NULL, @qf_quote_collation = NULL, @qf_quote_ddl = NULL */;
