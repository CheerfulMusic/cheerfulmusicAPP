CREATE TABLE distribution_channel_revision (
    id INTEGER PRIMARY KEY,
    revision BIGINT NOT NULL
);
INSERT INTO distribution_channel_revision (id, revision) VALUES (1, 0);

CREATE TABLE distribution_channel_change (
    revision BIGINT PRIMARY KEY,
    previous_payload TEXT NOT NULL,
    channel_payload TEXT NOT NULL,
    staff_id VARCHAR(36) NOT NULL,
    changed_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE distribution_channel_staff (
    staff_id VARCHAR(36) PRIMARY KEY
);
