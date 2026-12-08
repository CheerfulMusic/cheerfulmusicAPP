ALTER TABLE media_asset ADD COLUMN discover_title_locked BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE media_asset a
JOIN artist_song_release r ON r.asset_id = a.id AND r.work_id = a.work_id
SET a.discover_title_locked = TRUE
WHERE r.discover_published_at IS NOT NULL;

UPDATE media_asset a
JOIN task_event_outbox e ON JSON_UNQUOTE(JSON_EXTRACT(
    CASE WHEN JSON_VALID(e.payload) THEN e.payload ELSE '{}' END, '$.asset')) = a.id
SET a.discover_title_locked = TRUE
WHERE e.topic = 'music.finalized.publish' AND e.state = 'SENT';
