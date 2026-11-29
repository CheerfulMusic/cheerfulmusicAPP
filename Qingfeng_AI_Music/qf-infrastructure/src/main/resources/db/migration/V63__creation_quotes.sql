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
) /*!80000 DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci */;

CREATE INDEX idx_creation_quote_expiry ON creation_quote(creator_id, confirmed_at, expires_at);

CREATE TABLE creation_quote_use (
    quote_id CHAR(36) NOT NULL,
    item VARCHAR(16) NOT NULL,
    business_key VARCHAR(100) NOT NULL,
    amount BIGINT NOT NULL,
    PRIMARY KEY (quote_id, item),
    FOREIGN KEY (quote_id) REFERENCES creation_quote(id)
) /*!80000 DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci */;

ALTER TABLE quick_creation ADD COLUMN quote_id CHAR(36) /*!80000 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci */;
