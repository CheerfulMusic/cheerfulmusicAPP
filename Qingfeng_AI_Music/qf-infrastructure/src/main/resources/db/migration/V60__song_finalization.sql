-- Existing recordings keep their sharing and publication behavior.
-- The new default applies to recordings archived after this migration.
ALTER TABLE media_asset ADD COLUMN finalization_required BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE media_asset ADD COLUMN finalized_title VARCHAR(100) NULL;
ALTER TABLE media_asset ALTER COLUMN finalization_required SET DEFAULT TRUE;
