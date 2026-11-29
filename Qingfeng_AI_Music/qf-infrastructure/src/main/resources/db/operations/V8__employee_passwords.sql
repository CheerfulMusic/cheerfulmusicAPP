CREATE TABLE ops_staff_password (
    staff_id VARCHAR(36) PRIMARY KEY,
    username VARCHAR(100) NOT NULL UNIQUE,
    password_hash VARCHAR(60) NOT NULL,
    session_version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (staff_id) REFERENCES ops_staff (id)
);
