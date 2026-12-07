-- creator.id can retain a legacy collation different from the database default.
-- Match the referenced column without changing existing users or database defaults.
SET @qf_logto_route_ddl = (
  SELECT CONCAT('CREATE TABLE IF NOT EXISTS logto_login_route (
    locator_hash CHAR(64) NOT NULL PRIMARY KEY,
    issuer VARCHAR(128) NOT NULL,
    subject_hash CHAR(64) NOT NULL,
    canonical_hash CHAR(64) NOT NULL,
    creator_id VARCHAR(36) CHARACTER SET ', CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NOT NULL,
    migrated_from_hash CHAR(64),
    verified_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_logto_login_route_creator FOREIGN KEY (creator_id) REFERENCES creator(id),
    INDEX idx_logto_login_route_creator (creator_id),
    INDEX idx_logto_login_route_migration (migrated_from_hash)
) ENGINE=InnoDB')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='creator' AND COLUMN_NAME='id'
);
PREPARE qf_logto_route_ddl FROM @qf_logto_route_ddl;
EXECUTE qf_logto_route_ddl;
DEALLOCATE PREPARE qf_logto_route_ddl;
SET @qf_logto_route_ddl = NULL;
