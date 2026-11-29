CREATE TABLE ops_uploaded_track (
    id VARCHAR(36) PRIMARY KEY,
    title VARCHAR(120) NOT NULL,
    artist VARCHAR(120) NOT NULL,
    lyrics TEXT NOT NULL,
    storage_key VARCHAR(128) NOT NULL,
    uploaded_by VARCHAR(36) NOT NULL,
    uploaded_at TIMESTAMP(6) NOT NULL,
    INDEX idx_ops_uploaded_track_recent (uploaded_at, id)
);
