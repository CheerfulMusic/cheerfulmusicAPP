CREATE TABLE ops_staff (
    id VARCHAR(36) PRIMARY KEY,
    identity_key CHAR(64) NOT NULL UNIQUE,
    display_name VARCHAR(100) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    can_edit BOOLEAN NOT NULL DEFAULT FALSE,
    can_publish BOOLEAN NOT NULL DEFAULT FALSE,
    can_view_payments BOOLEAN NOT NULL DEFAULT FALSE,
    can_review_distribution BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE ops_placement (
    placement_key VARCHAR(80) PRIMARY KEY,
    draft_revision BIGINT NOT NULL DEFAULT 0,
    published_version BIGINT NOT NULL DEFAULT 0,
    draft_payload TEXT NOT NULL
);

CREATE TABLE ops_placement_release (
    placement_key VARCHAR(80) NOT NULL,
    version BIGINT NOT NULL,
    published_by VARCHAR(36) NOT NULL,
    published_at TIMESTAMP(6) NOT NULL,
    payload TEXT NOT NULL,
    restored_from BIGINT,
    request_id CHAR(36) NOT NULL,
    expected_revision BIGINT NOT NULL,
    expected_version BIGINT NOT NULL,
    PRIMARY KEY (placement_key, version),
    UNIQUE (placement_key, request_id),
    FOREIGN KEY (placement_key) REFERENCES ops_placement (placement_key)
);

INSERT INTO ops_placement (placement_key,draft_payload) VALUES
    ('discover.featured','{"enabled":true,"items":[]}'),
    ('discover.carousel','{"enabled":true,"items":[]}'),
    ('discover.playlist.mandopop','{"enabled":true,"items":[]}'),
    ('discover.playlist.electronic','{"enabled":true,"items":[]}'),
    ('discover.playlist.global-pop','{"enabled":true,"items":[]}'),
    ('discover.playlist.hip-hop-rnb','{"enabled":true,"items":[]}'),
    ('discover.playlist.christmas','{"enabled":true,"items":[]}'),
    -- Jazz and rock are managed as style shelves.
    ('discover.genre.electronic','{"enabled":true,"items":[]}'),
    ('discover.genre.global-pop','{"enabled":true,"items":[]}'),
    ('discover.genre.folk','{"enabled":true,"items":[]}'),
    ('discover.genre.rock','{"enabled":true,"items":[]}'),
    ('discover.genre.jazz-soul','{"enabled":true,"items":[]}'),
    ('home.trending.mandopop','{"enabled":true,"items":[]}'),
    ('home.trending.electronic','{"enabled":true,"items":[]}'),
    ('home.trending.global-pop','{"enabled":true,"items":[]}'),
    ('home.trending.hip-hop-rnb','{"enabled":true,"items":[]}');
