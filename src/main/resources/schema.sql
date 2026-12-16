CREATE TABLE IF NOT EXISTS workshop_user (
    id CHAR(36) PRIMARY KEY,
    username VARCHAR(64) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    user_role VARCHAR(20) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS access_session (
    token_hash CHAR(64) PRIMARY KEY,
    user_id CHAR(36) NOT NULL,
    FOREIGN KEY (user_id) REFERENCES workshop_user(id),
    expires_at DATETIME(6) NOT NULL,
    INDEX (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS host (
    id CHAR(36) PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,
    name VARCHAR(80) NOT NULL,
    line_name VARCHAR(80) NOT NULL,
    ingest_hash CHAR(64) NOT NULL UNIQUE,
    last_heartbeat DATETIME(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ingest_session (
    host_id CHAR(36) PRIMARY KEY,
    session_id CHAR(36) NOT NULL UNIQUE,
    startup_id CHAR(36) NOT NULL,
    started_at VARCHAR(40) NOT NULL,
    last_seq BIGINT NOT NULL DEFAULT 0,
    last_sent_at VARCHAR(40),
    FOREIGN KEY (host_id) REFERENCES host(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS heartbeat_receipt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    host_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    seq BIGINT NOT NULL,
    received_at DATETIME(6) NOT NULL,
    result VARCHAR(20) NOT NULL,
    FOREIGN KEY (host_id) REFERENCES host(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS host_alert (
    id CHAR(36) PRIMARY KEY,
    host_id CHAR(36) NOT NULL,
    alert_type VARCHAR(32) NOT NULL,
    last_valid_at DATETIME(6) NOT NULL,
    detected_at DATETIME(6) NOT NULL,
    recovered_at DATETIME(6),
    active_host CHAR(36) GENERATED ALWAYS AS (IF(recovered_at IS NULL, host_id, NULL)) STORED,
    recovery_session CHAR(36),
    first_at DATETIME(6),
    second_at DATETIME(6),
    FOREIGN KEY (host_id) REFERENCES host(id),
    UNIQUE KEY active_alert (active_host, alert_type),
    INDEX host_history (host_id, detected_at),
    INDEX alert_history (detected_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS replaced_startup (
    host_id CHAR(36) NOT NULL,
    startup_id CHAR(36) NOT NULL,
    PRIMARY KEY (host_id, startup_id),
    FOREIGN KEY (host_id) REFERENCES host(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS collector (
    id CHAR(36) PRIMARY KEY,
    host_id CHAR(36) NOT NULL,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(80) NOT NULL,
    ingest_hash CHAR(64) NOT NULL UNIQUE,
    last_heartbeat DATETIME(6),
    unconfirmed BOOLEAN NOT NULL DEFAULT FALSE,
    resume_since DATETIME(6),
    UNIQUE KEY host_collector_code (host_id, code),
    FOREIGN KEY (host_id) REFERENCES host(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS collector_session (
    collector_id CHAR(36) PRIMARY KEY,
    session_id CHAR(36) NOT NULL UNIQUE,
    startup_id CHAR(36) NOT NULL,
    started_at VARCHAR(40) NOT NULL,
    last_seq BIGINT NOT NULL DEFAULT 0,
    last_sent_at VARCHAR(40),
    FOREIGN KEY (collector_id) REFERENCES collector(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS collector_receipt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    collector_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    seq BIGINT NOT NULL,
    received_at DATETIME(6) NOT NULL,
    result VARCHAR(20) NOT NULL,
    FOREIGN KEY (collector_id) REFERENCES collector(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS collector_alert (
    id CHAR(36) PRIMARY KEY,
    collector_id CHAR(36) NOT NULL,
    alert_type VARCHAR(32) NOT NULL,
    last_valid_at DATETIME(6) NOT NULL,
    detected_at DATETIME(6) NOT NULL,
    recovered_at DATETIME(6),
    active_collector CHAR(36) GENERATED ALWAYS AS (IF(recovered_at IS NULL, collector_id, NULL)) STORED,
    recovery_session CHAR(36),
    first_at DATETIME(6),
    second_at DATETIME(6),
    FOREIGN KEY (collector_id) REFERENCES collector(id),
    UNIQUE KEY active_alert (active_collector, alert_type),
    INDEX host_history (collector_id, detected_at),
    INDEX alert_history (detected_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS collector_replaced (
    collector_id CHAR(36) NOT NULL,
    startup_id CHAR(36) NOT NULL,
    PRIMARY KEY (collector_id, startup_id),
    FOREIGN KEY (collector_id) REFERENCES collector(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
