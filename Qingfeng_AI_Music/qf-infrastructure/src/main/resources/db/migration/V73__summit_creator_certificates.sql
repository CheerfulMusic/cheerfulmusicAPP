CREATE TABLE summit_creator_certificate (
    creator_id VARCHAR(36) NOT NULL PRIMARY KEY,
    id VARCHAR(36) NOT NULL UNIQUE,
    work_id VARCHAR(36) NOT NULL,
    song_title VARCHAR(255) NOT NULL,
    creator_name VARCHAR(255) NOT NULL,
    issued_at TIMESTAMP(6) NOT NULL,
    seen_at TIMESTAMP(6)
);

-- Normalize text from legacy tables to the connection collation before combining their rows.
-- Preserve completed summit creators when upgrading from the gift-only implementation.
INSERT INTO summit_creator_certificate(id,creator_id,work_id,song_title,creator_name,issued_at)
SELECT first_song.task_id,first_song.owner_id,first_song.work_id,first_song.title,
       COALESCE(NULLIF(TRIM(p.stage_name),''),CONCAT('NYC Creator ',UPPER(LEFT(first_song.task_id,8)))),first_song.completed_at
FROM (
    SELECT eligible.*, ROW_NUMBER() OVER (
        PARTITION BY owner_id ORDER BY completed_at, task_id, source_priority
    ) AS sequence_no
    FROM (
        SELECT RTRIM(CAST(t.id AS CHAR(36))) AS task_id,
               RTRIM(CAST(w.owner_id AS CHAR(36))) AS owner_id,
               RTRIM(CAST(w.id AS CHAR(36))) AS work_id,
               RTRIM(CAST(COALESCE(NULLIF(TRIM(t.title),''),NULLIF(TRIM(w.title),''),'Untitled') AS CHAR(255))) AS title,
               COALESCE(t.updated_at,t.created_at) AS completed_at,1 AS source_priority
        FROM generation_task t JOIN music_work w ON w.id=t.work_id
        JOIN summit_work s ON s.work_id=w.id JOIN summit_participant v ON v.creator_id=w.owner_id
        JOIN media_asset a ON a.id=t.asset_id AND a.work_id=w.id
        WHERE t.status='SUCCEEDED' AND a.origin='GENERATED'
        UNION ALL
        -- An older voucher keeps proof of a qualifying completion even after the song is deleted.
        SELECT RTRIM(CAST(task_id AS CHAR(36))),RTRIM(CAST(creator_id AS CHAR(36))),
               RTRIM(CAST(work_id AS CHAR(36))),RTRIM(CAST(song_title AS CHAR(255))),awarded_at,0
        FROM summit_reward
    ) eligible
) first_song LEFT JOIN artist_profile p ON RTRIM(CAST(p.creator_id AS CHAR(36)))=first_song.owner_id
WHERE first_song.sequence_no=1;
