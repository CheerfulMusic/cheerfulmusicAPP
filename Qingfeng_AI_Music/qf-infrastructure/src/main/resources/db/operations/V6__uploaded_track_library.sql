ALTER TABLE ops_uploaded_track
    ADD COLUMN cover_key VARCHAR(255) NULL;

ALTER TABLE ops_uploaded_track
    ADD COLUMN media_revision BIGINT NOT NULL DEFAULT 0;
