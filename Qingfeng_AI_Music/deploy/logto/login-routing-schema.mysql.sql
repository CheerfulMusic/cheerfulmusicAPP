CREATE TABLE IF NOT EXISTS logto_login_route (
    locator_hash CHAR(64) NOT NULL PRIMARY KEY,
    issuer VARCHAR(128) NOT NULL,
    subject_hash CHAR(64) NOT NULL,
    canonical_hash CHAR(64) NOT NULL,
    creator_id VARCHAR(36) NOT NULL,
    migrated_from_hash CHAR(64),
    verified_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_logto_login_route_creator FOREIGN KEY (creator_id) REFERENCES creator(id),
    INDEX idx_logto_login_route_creator (creator_id),
    INDEX idx_logto_login_route_migration (migrated_from_hash)
);
