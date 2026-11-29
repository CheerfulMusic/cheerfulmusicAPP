CREATE TABLE ops_access_state (
    id INT PRIMARY KEY,
    initialized BOOLEAN NOT NULL
);
INSERT INTO ops_access_state (id,initialized) VALUES (1,FALSE);

CREATE TABLE ops_access_role (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE ops_access_role_permission (
    role_id VARCHAR(36) NOT NULL,
    permission VARCHAR(32) NOT NULL,
    PRIMARY KEY (role_id,permission),
    FOREIGN KEY (role_id) REFERENCES ops_access_role (id)
);
CREATE TABLE ops_access_employee (
    staff_id VARCHAR(36) PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (staff_id) REFERENCES ops_staff (id)
);
CREATE TABLE ops_access_employee_role (
    staff_id VARCHAR(36) NOT NULL,
    role_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (staff_id,role_id),
    INDEX idx_ops_access_employee_role (role_id,staff_id),
    FOREIGN KEY (staff_id) REFERENCES ops_access_employee (staff_id),
    FOREIGN KEY (role_id) REFERENCES ops_access_role (id)
);
CREATE TABLE ops_access_employee_permission (
    staff_id VARCHAR(36) NOT NULL,
    permission VARCHAR(32) NOT NULL,
    PRIMARY KEY (staff_id,permission),
    FOREIGN KEY (staff_id) REFERENCES ops_access_employee (staff_id)
);
CREATE TABLE ops_access_audit (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    actor_id VARCHAR(36) NOT NULL,
    actor_name VARCHAR(100) NOT NULL,
    target_type VARCHAR(12) NOT NULL,
    target_id VARCHAR(36) NOT NULL,
    action VARCHAR(24) NOT NULL,
    before_json TEXT NULL,
    after_json TEXT NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
INSERT INTO ops_access_role (id,name) VALUES ('administrator','系统管理员');
INSERT INTO ops_access_role_permission (role_id,permission) VALUES
    ('administrator','CONTENT_VIEW'),('administrator','CONTENT_EDIT'),('administrator','CONTENT_PUBLISH'),
    ('administrator','PAYMENTS_VIEW'),('administrator','DISTRIBUTION_REVIEW'),
    ('administrator','CHANNEL_MANAGE'),('administrator','REFUND_REVIEW'),
    ('administrator','IMAGE_REVIEW'),('administrator','SONG_METRICS_ADJUST'),('administrator','STAFF_MANAGE');
