CREATE TABLE ops_song_metric_adjustment (
    song_source VARCHAR(16) NOT NULL,
    song_id VARCHAR(64) NOT NULL,
    plays_offset BIGINT NOT NULL,
    likes_offset BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (song_source, song_id)
);

CREATE TABLE ops_song_metric_change (
    song_source VARCHAR(16) NOT NULL,
    song_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    staff_id VARCHAR(36) NOT NULL,
    changed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    reason VARCHAR(240) NOT NULL,
    real_plays BIGINT NOT NULL,
    real_likes BIGINT NOT NULL,
    previous_plays_offset BIGINT NOT NULL,
    previous_likes_offset BIGINT NOT NULL,
    plays_offset BIGINT NOT NULL,
    likes_offset BIGINT NOT NULL,
    PRIMARY KEY (song_source, song_id, revision)
);
