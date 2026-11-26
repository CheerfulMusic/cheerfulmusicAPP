CREATE TABLE ops_carousel_image (
    id VARCHAR(36) PRIMARY KEY,
    uploaded_by VARCHAR(36) NOT NULL,
    uploaded_at TIMESTAMP(6) NOT NULL,
    image_bytes MEDIUMBLOB NOT NULL
);
