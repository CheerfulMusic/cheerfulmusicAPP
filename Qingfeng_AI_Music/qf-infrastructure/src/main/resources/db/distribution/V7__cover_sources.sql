-- Preserve the uploaded artwork independently of the approved delivery image.
CREATE TABLE IF NOT EXISTS distribution_cover_source (
    order_id VARCHAR(36) NOT NULL,
    delivery_digest VARCHAR(64) NOT NULL,
    original_digest VARCHAR(64) NOT NULL,
    original_type VARCHAR(64) NOT NULL,
    original_data LONGBLOB NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (order_id, delivery_digest, original_digest),
    FOREIGN KEY (order_id) REFERENCES distribution_order(id)
);
