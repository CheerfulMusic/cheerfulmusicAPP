CREATE TABLE summit_pending_check_in (
    token_hash VARCHAR(64) NOT NULL PRIMARY KEY,
    expires_at TIMESTAMP(6) NOT NULL
);
CREATE INDEX idx_summit_pending_expiry ON summit_pending_check_in(expires_at);

CREATE TABLE summit_participant (
    creator_id VARCHAR(36) NOT NULL PRIMARY KEY,
    checked_in_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE summit_work (
    work_id VARCHAR(36) NOT NULL PRIMARY KEY,
    published_asset_id VARCHAR(36)
);

-- Match pre-existing identifiers even when the database default collation has changed.
/*!80000 SET @qf_summit_column = (
    SELECT CONCAT('ALTER TABLE summit_participant MODIFY creator_id VARCHAR(36) CHARACTER SET ',
                  CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NOT NULL')
      FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'creator' AND COLUMN_NAME = 'id'
) */;
/*!80000 PREPARE qf_summit_ddl FROM @qf_summit_column */;
/*!80000 EXECUTE qf_summit_ddl */;
/*!80000 DEALLOCATE PREPARE qf_summit_ddl */;

/*!80000 SET @qf_summit_column = (
    SELECT CONCAT('ALTER TABLE summit_work MODIFY work_id VARCHAR(36) CHARACTER SET ',
                  CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NOT NULL')
      FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'music_work' AND COLUMN_NAME = 'id'
) */;
/*!80000 PREPARE qf_summit_ddl FROM @qf_summit_column */;
/*!80000 EXECUTE qf_summit_ddl */;
/*!80000 DEALLOCATE PREPARE qf_summit_ddl */;

/*!80000 SET @qf_summit_column = (
    SELECT CONCAT('ALTER TABLE summit_work MODIFY published_asset_id VARCHAR(36) CHARACTER SET ',
                  CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NULL')
      FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'artist_song_release' AND COLUMN_NAME = 'asset_id'
) */;
/*!80000 PREPARE qf_summit_ddl FROM @qf_summit_column */;
/*!80000 EXECUTE qf_summit_ddl */;
/*!80000 DEALLOCATE PREPARE qf_summit_ddl */;
/*!80000 SET @qf_summit_column = NULL */;

ALTER TABLE summit_participant
    ADD CONSTRAINT fk_summit_participant FOREIGN KEY (creator_id) REFERENCES creator(id);
ALTER TABLE summit_work
    ADD CONSTRAINT fk_summit_work FOREIGN KEY (work_id) REFERENCES music_work(id);
