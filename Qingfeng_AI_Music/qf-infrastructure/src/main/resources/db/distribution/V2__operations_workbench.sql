ALTER TABLE distribution_order ADD COLUMN recording_title VARCHAR(500);
ALTER TABLE distribution_order ADD COLUMN submitted_title VARCHAR(200);
ALTER TABLE distribution_order ADD COLUMN workbench_stage VARCHAR(24);
CREATE INDEX ix_distribution_workbench_stage ON distribution_order (workbench_stage, created_at, id);

CREATE TABLE distribution_order_channel (
    order_id VARCHAR(36) NOT NULL,
    platform_id VARCHAR(32) NOT NULL,
    progress VARCHAR(24) NOT NULL,
    PRIMARY KEY (order_id, platform_id),
    FOREIGN KEY (order_id) REFERENCES distribution_order (id)
);
CREATE INDEX ix_distribution_channel_stage ON distribution_order_channel (platform_id, progress, order_id);

ALTER TABLE distribution_review_audit ADD COLUMN note VARCHAR(300);
ALTER TABLE distribution_review_audit ADD COLUMN release_url VARCHAR(500);
ALTER TABLE distribution_review_audit ADD COLUMN recipient VARCHAR(320);
ALTER TABLE distribution_review_audit ADD COLUMN receipt VARCHAR(300);
ALTER TABLE distribution_review_audit ADD COLUMN sent_at TIMESTAMP(6);
