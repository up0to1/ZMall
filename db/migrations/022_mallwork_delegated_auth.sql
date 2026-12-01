CREATE TABLE IF NOT EXISTS mallwork_auth_session (
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_instance_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    role INT NOT NULL,
    account_version BIGINT NOT NULL,
    password_version CHAR(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    access_hash CHAR(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    refresh_hash CHAR(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    access_expires_at DATETIME(6) NOT NULL,
    refresh_expires_at DATETIME(6) NOT NULL,
    device_label VARCHAR(128) NOT NULL,
    remember_me BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL,
    revoked TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY(session_id),
    KEY idx_mallwork_auth_owner(client_id,user_id),
    KEY idx_mallwork_auth_expiry(refresh_expires_at),
    CONSTRAINT ck_mallwork_auth_role CHECK(role IN (1,2,3)),
    CONSTRAINT ck_mallwork_auth_absolute CHECK(refresh_expires_at <= TIMESTAMPADD(DAY,7,created_at)),
    CONSTRAINT ck_mallwork_auth_access CHECK(access_expires_at <= refresh_expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS mallwork_auth_account_version
BEFORE UPDATE ON `user` FOR EACH ROW
BEGIN
    IF NOT (NEW.status <=> OLD.status) OR NOT (NEW.role <=> OLD.role)
       OR NOT (BINARY NEW.password <=> BINARY OLD.password) THEN
        SET NEW.authority_version = GREATEST(OLD.authority_version + 1, NEW.authority_version);
    ELSE
        SET NEW.authority_version = GREATEST(OLD.authority_version, NEW.authority_version);
    END IF;
END$$
DELIMITER ;

CREATE TABLE IF NOT EXISTS mallwork_auth_used_refresh (
    session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    token_hash CHAR(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY(session_id,token_hash),
    CONSTRAINT fk_mallwork_auth_used_session FOREIGN KEY(session_id) REFERENCES mallwork_auth_session(session_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
