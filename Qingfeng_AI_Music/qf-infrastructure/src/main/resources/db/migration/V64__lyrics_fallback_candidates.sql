ALTER TABLE lyrics_preparation_job ADD COLUMN frozen_lyrics TEXT NULL;
ALTER TABLE lyrics_preparation_job ADD COLUMN alignment_text TEXT NULL;
ALTER TABLE lyrics_preparation_job ADD COLUMN source_provider VARCHAR(120) NULL;
ALTER TABLE lyrics_preparation_job ADD COLUMN fallback_provider VARCHAR(160) NOT NULL DEFAULT 'kie';
ALTER TABLE lyrics_preparation_job ADD COLUMN duration_s DOUBLE NULL;
ALTER TABLE lyrics_preparation_job ADD COLUMN alignment_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE lyrics_preparation_job ADD COLUMN recognition_attempts INT NOT NULL DEFAULT 0;

UPDATE lyrics_preparation_job SET
 frozen_lyrics=(SELECT g.lyrics FROM media_asset m JOIN generation_task g ON g.id=m.generation_task_id WHERE m.id=lyrics_preparation_job.asset_id),
 source_provider=(SELECT g.provider FROM media_asset m JOIN generation_task g ON g.id=m.generation_task_id WHERE m.id=lyrics_preparation_job.asset_id),
 duration_s=(SELECT m.duration_s FROM media_asset m WHERE m.id=lyrics_preparation_job.asset_id)
WHERE asset_id IS NOT NULL;

-- Match the V49 parent key even when a legacy schema uses a different database default.
SET @qf_candidate_charset = (SELECT character_set_name FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'lyrics_preparation_job' AND column_name = 'source_key');
SET @qf_candidate_collation = (SELECT collation_name FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'lyrics_preparation_job' AND column_name = 'source_key');
SET @qf_candidate_ddl = CONCAT('CREATE TABLE lyrics_preparation_candidate (
 source_key VARCHAR(160) CHARACTER SET ', @qf_candidate_charset, ' COLLATE ', @qf_candidate_collation, ' NOT NULL,
 attempt INT NOT NULL,
 stage VARCHAR(24) NOT NULL,
 provider VARCHAR(160) NOT NULL,
 state VARCHAR(24) NOT NULL,
 external_task_id VARCHAR(255) NULL,
 candidate_json MEDIUMTEXT NULL,
 words_json MEDIUMTEXT NULL,
 audio_seconds DOUBLE NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(source_key,attempt),
 CONSTRAINT fk_lyrics_candidate_job FOREIGN KEY(source_key) REFERENCES lyrics_preparation_job(source_key)
) ENGINE=InnoDB');
PREPARE qf_candidate_statement FROM @qf_candidate_ddl;
EXECUTE qf_candidate_statement;
DEALLOCATE PREPARE qf_candidate_statement;
CREATE INDEX ix_lyrics_candidate_daily ON lyrics_preparation_candidate(created_at);
