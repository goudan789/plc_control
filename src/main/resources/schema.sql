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

CREATE TABLE IF NOT EXISTS purchase_supplier (
    id CHAR(36) PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,
    name VARCHAR(120) NOT NULL,
    type VARCHAR(40) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    credit_grade VARCHAR(16),
    contact_name VARCHAR(80),
    phone VARCHAR(40),
    address VARCHAR(240),
    note VARCHAR(500),
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_by CHAR(36) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS host (
    id CHAR(36) PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,
    name VARCHAR(80) NOT NULL,
    line_name VARCHAR(80) NOT NULL,
    ingest_hash CHAR(64) NOT NULL UNIQUE,
    last_heartbeat DATETIME(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_plan (
    id CHAR(36) PRIMARY KEY,
    number VARCHAR(32) NOT NULL UNIQUE,
    department VARCHAR(120) NOT NULL,
    purpose VARCHAR(500) NOT NULL,
    needed_on DATE NOT NULL,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL,
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_by CHAR(36) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    INDEX purchase_plan_queue (status, created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_plan_line (
    id CHAR(36) PRIMARY KEY,
    plan_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    material_code VARCHAR(64) NOT NULL,
    material_name VARCHAR(120) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    material VARCHAR(80),
    grade VARCHAR(80),
    width_mm DECIMAL(15,3),
    thickness_mm DECIMAL(15,3),
    width_tolerance_mm DECIMAL(15,3),
    thickness_tolerance_mm DECIMAL(15,3),
    UNIQUE (plan_id, position),
    FOREIGN KEY (plan_id) REFERENCES purchase_plan(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_plan_submission (
    plan_id CHAR(36) NOT NULL,
    submitted_by CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    requested_version BIGINT NOT NULL,
    submitted_version BIGINT NOT NULL,
    submitted_at DATETIME(6) NOT NULL,
    snapshot JSON NOT NULL,
    PRIMARY KEY (plan_id, submitted_by, request_id),
    UNIQUE (plan_id, submitted_version),
    FOREIGN KEY (plan_id) REFERENCES purchase_plan(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_plan_review (
    plan_id CHAR(36) NOT NULL,
    submitted_version BIGINT NOT NULL,
    reviewed_by CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    decision VARCHAR(12) NOT NULL,
    reason VARCHAR(200),
    reviewed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (plan_id, submitted_version),
    UNIQUE (plan_id, reviewed_by, request_id),
    FOREIGN KEY (plan_id, submitted_version) REFERENCES purchase_plan_submission(plan_id, submitted_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_contract (
    id CHAR(36) PRIMARY KEY,
    number VARCHAR(32) NOT NULL UNIQUE,
    supplier_id CHAR(36) NOT NULL,
    signed_on DATE NOT NULL,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL,
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_by CHAR(36) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    activated_by CHAR(36),
    activated_at DATETIME(6),
    FOREIGN KEY (supplier_id) REFERENCES purchase_supplier(id),
    INDEX (status, signed_on, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_contract_line (
    id CHAR(36) PRIMARY KEY,
    contract_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    specification JSON NOT NULL,
    UNIQUE (contract_id, position),
    FOREIGN KEY (contract_id) REFERENCES purchase_contract(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_contract_allocation (
    contract_line_id CHAR(36) NOT NULL,
    plan_line_id CHAR(36) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    coil_count INT,
    position INT NOT NULL,
    PRIMARY KEY (contract_line_id, plan_line_id),
    UNIQUE (contract_line_id, position),
    INDEX (plan_line_id, contract_line_id),
    FOREIGN KEY (contract_line_id) REFERENCES purchase_contract_line(id),
    FOREIGN KEY (plan_line_id) REFERENCES purchase_plan_line(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_contract_activation (
    contract_id CHAR(36) PRIMARY KEY,
    actor_id CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    requested_version BIGINT NOT NULL,
    response_snapshot JSON NOT NULL,
    FOREIGN KEY (contract_id) REFERENCES purchase_contract(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_contract_closure (
    contract_id CHAR(36) PRIMARY KEY,
    actor_id CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    requested_version BIGINT NOT NULL,
    close_type VARCHAR(12) NOT NULL,
    reason VARCHAR(200),
    closed_at DATETIME(6) NOT NULL,
    response_snapshot JSON NOT NULL,
    FOREIGN KEY (contract_id) REFERENCES purchase_contract(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_receipt (
    id CHAR(36) PRIMARY KEY,
    contract_id CHAR(36) NOT NULL,
    delivery_no VARCHAR(64) NOT NULL,
    arrived_at DATETIME(6) NOT NULL,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL,
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_by CHAR(36) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE (contract_id, delivery_no),
    INDEX (contract_id, arrived_at, id),
    INDEX (status, arrived_at, id),
    INDEX ix_purchase_receipt_arrival (arrived_at, id),
    FOREIGN KEY (contract_id) REFERENCES purchase_contract(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @purchase_receipt_arrival_upgrade = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'purchase_receipt' AND index_name = 'ix_purchase_receipt_arrival'
), 'DO 0', 'ALTER TABLE purchase_receipt ADD INDEX ix_purchase_receipt_arrival (arrived_at, id)');
PREPARE purchase_receipt_arrival_upgrade FROM @purchase_receipt_arrival_upgrade;
EXECUTE purchase_receipt_arrival_upgrade;
DEALLOCATE PREPARE purchase_receipt_arrival_upgrade;

CREATE TABLE IF NOT EXISTS warehouse_receipt_preparation (
    id CHAR(36) PRIMARY KEY,
    receipt_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    started_by CHAR(36) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    reversal_started BOOLEAN NOT NULL DEFAULT FALSE,
    finish_reason VARCHAR(200),
    finished_by CHAR(36),
    finished_at DATETIME(6),
    active_receipt_id CHAR(36) GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN receipt_id END) STORED,
    UNIQUE (active_receipt_id),
    INDEX (receipt_id, source_version, started_at),
    FOREIGN KEY (receipt_id) REFERENCES purchase_receipt(id),
    FOREIGN KEY (started_by) REFERENCES workshop_user(id),
    FOREIGN KEY (finished_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_receipt_line (
    receipt_id CHAR(36) NOT NULL,
    contract_line_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    weighed_quantity DECIMAL(15,3) NOT NULL,
    accepted_quantity DECIMAL(15,3) NOT NULL,
    returned_quantity DECIMAL(15,3) NOT NULL,
    accepted_coil_count INT,
    return_reason VARCHAR(200),
    PRIMARY KEY (receipt_id, contract_line_id),
    INDEX (contract_line_id, receipt_id),
    FOREIGN KEY (receipt_id) REFERENCES purchase_receipt(id),
    FOREIGN KEY (contract_line_id) REFERENCES purchase_contract_line(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_receipt_allocation (
    receipt_id CHAR(36) NOT NULL,
    contract_line_id CHAR(36) NOT NULL,
    plan_line_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    PRIMARY KEY (receipt_id, contract_line_id, plan_line_id),
    INDEX (contract_line_id, plan_line_id, receipt_id),
    INDEX (plan_line_id, contract_line_id, receipt_id),
    FOREIGN KEY (receipt_id, contract_line_id) REFERENCES purchase_receipt_line(receipt_id, contract_line_id)
        ON DELETE CASCADE,
    FOREIGN KEY (contract_line_id, plan_line_id) REFERENCES purchase_contract_allocation(contract_line_id, plan_line_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS purchase_receipt_action (
    receipt_id CHAR(36) NOT NULL,
    action VARCHAR(24) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    requested_version BIGINT NOT NULL,
    result_version BIGINT NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    snapshot JSON NOT NULL,
    PRIMARY KEY (receipt_id, action, actor_id, request_id),
    UNIQUE (receipt_id, result_version),
    FOREIGN KEY (receipt_id) REFERENCES purchase_receipt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse (
    id INT PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO warehouse(id) VALUES (1);

CREATE TABLE IF NOT EXISTS warehouse_location (
    id CHAR(36) PRIMARY KEY,
    code VARCHAR(40) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL,
    frozen BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_inbound (
    id CHAR(36) PRIMARY KEY,
    receipt_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL,
    note VARCHAR(200),
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    confirmed_by CHAR(36),
    confirmed_at DATETIME(6),
    INDEX (receipt_id, source_version, status),
    FOREIGN KEY (receipt_id) REFERENCES purchase_receipt(id),
    FOREIGN KEY (created_by) REFERENCES workshop_user(id),
    FOREIGN KEY (confirmed_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_inbound_reversal (
    inbound_id CHAR(36) PRIMARY KEY,
    reason VARCHAR(500) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    FOREIGN KEY (inbound_id) REFERENCES warehouse_inbound(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_inbound_line (
    inbound_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    contract_line_id CHAR(36) NOT NULL,
    location_id CHAR(36) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    PRIMARY KEY (inbound_id, position),
    UNIQUE (inbound_id, contract_line_id, location_id),
    FOREIGN KEY (inbound_id) REFERENCES warehouse_inbound(id),
    FOREIGN KEY (contract_line_id) REFERENCES purchase_contract_line(id),
    FOREIGN KEY (location_id) REFERENCES warehouse_location(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_batch (
    id CHAR(36) PRIMARY KEY,
    receipt_id CHAR(36),
    contract_line_id CHAR(36),
    source_version BIGINT,
    material_name VARCHAR(120) NOT NULL,
    specification JSON NOT NULL,
    UNIQUE (receipt_id, contract_line_id, source_version),
    FOREIGN KEY (receipt_id) REFERENCES purchase_receipt(id),
    FOREIGN KEY (contract_line_id) REFERENCES purchase_contract_line(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Existing installations had purchase-only batches. A count gain has no purchase source.
SET @warehouse_batch_upgrade = IF(EXISTS(
    SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'warehouse_batch'
        AND column_name IN ('receipt_id', 'contract_line_id', 'source_version') AND is_nullable = 'NO'
), 'ALTER TABLE warehouse_batch MODIFY receipt_id CHAR(36) NULL, MODIFY contract_line_id CHAR(36) NULL, MODIFY source_version BIGINT NULL', 'DO 0');
PREPARE warehouse_batch_upgrade FROM @warehouse_batch_upgrade;
EXECUTE warehouse_batch_upgrade;
DEALLOCATE PREPARE warehouse_batch_upgrade;

CREATE TABLE IF NOT EXISTS warehouse_department (
    name VARCHAR(120) PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO warehouse_department(name) VALUES ('冲压车间'), ('机加工车间');

CREATE TABLE IF NOT EXISTS warehouse_requester_department (
    user_id CHAR(36) PRIMARY KEY,
    department VARCHAR(120) NOT NULL,
    FOREIGN KEY (user_id) REFERENCES workshop_user(id),
    FOREIGN KEY (department) REFERENCES warehouse_department(name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_request (
    id CHAR(36) PRIMARY KEY,
    number BIGINT AUTO_INCREMENT NOT NULL UNIQUE,
    department VARCHAR(120) NOT NULL,
    purpose VARCHAR(500) NOT NULL,
    production_order_no VARCHAR(64),
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL,
    has_issued BOOLEAN NOT NULL DEFAULT FALSE,
    requested_by CHAR(36) NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    INDEX (department, status, requested_at, id),
    INDEX (status, requested_at, id),
    FOREIGN KEY (department) REFERENCES warehouse_department(name),
    FOREIGN KEY (requested_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_request_line (
    id CHAR(36) PRIMARY KEY,
    request_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    specification_id CHAR(36) NOT NULL,
    material_name VARCHAR(120) NOT NULL,
    specification JSON NOT NULL,
    requested_quantity DECIMAL(15,3) NOT NULL,
    issued_quantity DECIMAL(15,3) NOT NULL DEFAULT 0,
    returned_quantity DECIMAL(15,3) NOT NULL DEFAULT 0,
    closed_quantity DECIMAL(15,3) NOT NULL DEFAULT 0,
    UNIQUE (request_id, position),
    FOREIGN KEY (request_id) REFERENCES warehouse_material_request(id),
    FOREIGN KEY (specification_id) REFERENCES warehouse_batch(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_request_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id CHAR(36) NOT NULL,
    action VARCHAR(24) NOT NULL,
    reason VARCHAR(500),
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    INDEX (request_id, id),
    FOREIGN KEY (request_id) REFERENCES warehouse_material_request(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_opening_stock (
    id CHAR(36) PRIMARY KEY,
    batch_id CHAR(36) UNIQUE,
    location_id CHAR(36) NOT NULL,
    material_name VARCHAR(120) NOT NULL,
    specification JSON NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    source_note VARCHAR(500) NOT NULL,
    version BIGINT NOT NULL,
    created_by CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    confirmed_by CHAR(36),
    confirmed_at DATETIME(6),
    INDEX (created_at, id),
    FOREIGN KEY (batch_id) REFERENCES warehouse_batch(id),
    FOREIGN KEY (location_id) REFERENCES warehouse_location(id),
    FOREIGN KEY (created_by) REFERENCES workshop_user(id),
    FOREIGN KEY (confirmed_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_transfer (
    id CHAR(36) PRIMARY KEY,
    batch_id CHAR(36) NOT NULL,
    from_location_id CHAR(36) NOT NULL,
    to_location_id CHAR(36) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    note VARCHAR(500),
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    FOREIGN KEY (batch_id) REFERENCES warehouse_batch(id),
    FOREIGN KEY (from_location_id) REFERENCES warehouse_location(id),
    FOREIGN KEY (to_location_id) REFERENCES warehouse_location(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_stock_movement (
    id CHAR(36) PRIMARY KEY,
    batch_id CHAR(36) NOT NULL,
    location_id CHAR(36) NOT NULL,
    source_type VARCHAR(24) NOT NULL,
    source_id CHAR(36) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    balance_after DECIMAL(15,3) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    INDEX (source_type, source_id),
    INDEX (batch_id, location_id),
    FOREIGN KEY (batch_id) REFERENCES warehouse_batch(id),
    FOREIGN KEY (location_id) REFERENCES warehouse_location(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_issue (
    id CHAR(36) PRIMARY KEY,
    number BIGINT AUTO_INCREMENT NOT NULL UNIQUE,
    request_id CHAR(36) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    INDEX (request_id, number),
    FOREIGN KEY (request_id) REFERENCES warehouse_material_request(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_issue_allocation (
    id CHAR(36) PRIMARY KEY,
    issue_id CHAR(36) NOT NULL,
    request_line_id CHAR(36) NOT NULL,
    movement_id CHAR(36) NOT NULL UNIQUE,
    position INT NOT NULL,
    UNIQUE (issue_id, position),
    FOREIGN KEY (issue_id) REFERENCES warehouse_material_issue(id),
    FOREIGN KEY (request_line_id) REFERENCES warehouse_material_request_line(id),
    FOREIGN KEY (movement_id) REFERENCES warehouse_stock_movement(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_issue_correction (
    id CHAR(36) PRIMARY KEY,
    issue_id CHAR(36) NOT NULL,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    requested_by CHAR(36) NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    review_reason VARCHAR(500),
    reviewed_by CHAR(36),
    reviewed_at DATETIME(6),
    active_issue_id CHAR(36) GENERATED ALWAYS AS (CASE WHEN status IN ('PENDING', 'APPROVED') THEN issue_id END) STORED,
    UNIQUE (active_issue_id),
    INDEX (issue_id, requested_at),
    FOREIGN KEY (issue_id) REFERENCES warehouse_material_issue(id),
    FOREIGN KEY (requested_by) REFERENCES workshop_user(id),
    FOREIGN KEY (reviewed_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_issue_correction_movement (
    correction_id CHAR(36) NOT NULL,
    allocation_id CHAR(36) NOT NULL,
    movement_id CHAR(36) NOT NULL UNIQUE,
    PRIMARY KEY (correction_id, allocation_id),
    FOREIGN KEY (correction_id) REFERENCES warehouse_issue_correction(id),
    FOREIGN KEY (allocation_id) REFERENCES warehouse_material_issue_allocation(id),
    FOREIGN KEY (movement_id) REFERENCES warehouse_stock_movement(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_return (
    id CHAR(36) PRIMARY KEY,
    number BIGINT AUTO_INCREMENT NOT NULL UNIQUE,
    issue_id CHAR(36) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    INDEX (issue_id, number),
    FOREIGN KEY (issue_id) REFERENCES warehouse_material_issue(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_material_return_line (
    id CHAR(36) PRIMARY KEY,
    return_id CHAR(36) NOT NULL,
    issue_allocation_id CHAR(36) NOT NULL,
    movement_id CHAR(36) NOT NULL UNIQUE,
    position INT NOT NULL,
    UNIQUE (return_id, position),
    FOREIGN KEY (return_id) REFERENCES warehouse_material_return(id),
    FOREIGN KEY (issue_allocation_id) REFERENCES warehouse_material_issue_allocation(id),
    FOREIGN KEY (movement_id) REFERENCES warehouse_stock_movement(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_action (
    actor_id CHAR(36) NOT NULL,
    action VARCHAR(32) NOT NULL,
    target_id VARCHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    request_snapshot JSON NOT NULL,
    response_snapshot JSON NOT NULL,
    PRIMARY KEY (actor_id, action, target_id, request_id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count (
    id CHAR(36) PRIMARY KEY,
    number VARCHAR(40) NOT NULL UNIQUE,
    location_id CHAR(36) NOT NULL,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL,
    note VARCHAR(200),
    started_by CHAR(36) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    finished_by CHAR(36),
    finished_at DATETIME(6),
    cancel_reason VARCHAR(200),
    active_location_id CHAR(36) GENERATED ALWAYS AS (IF(finished_at IS NULL, location_id, NULL)) STORED,
    UNIQUE (active_location_id),
    INDEX (location_id, started_at, id),
    FOREIGN KEY (location_id) REFERENCES warehouse_location(id),
    FOREIGN KEY (started_by) REFERENCES workshop_user(id),
    FOREIGN KEY (finished_by) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_line (
    id CHAR(36) PRIMARY KEY,
    count_id CHAR(36) NOT NULL,
    batch_id CHAR(36) NOT NULL,
    book_quantity DECIMAL(15,3) NOT NULL,
    actual_quantity DECIMAL(15,3),
    reason VARCHAR(200),
    UNIQUE (count_id, batch_id),
    FOREIGN KEY (count_id) REFERENCES warehouse_count(id),
    FOREIGN KEY (batch_id) REFERENCES warehouse_batch(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_receipt_note (
    count_id CHAR(36) NOT NULL,
    receipt_id CHAR(36) NOT NULL,
    contract_line_id CHAR(36) NOT NULL,
    delivery_no VARCHAR(64) NOT NULL,
    material_name VARCHAR(120) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    quantity DECIMAL(15,3) NOT NULL,
    note VARCHAR(200) NOT NULL,
    PRIMARY KEY (count_id, receipt_id, contract_line_id),
    FOREIGN KEY (count_id) REFERENCES warehouse_count(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_extra (
    id CHAR(36) PRIMARY KEY,
    count_id CHAR(36) NOT NULL,
    position INT NOT NULL,
    material_name VARCHAR(120) NOT NULL,
    specification JSON NOT NULL,
    actual_quantity DECIMAL(15,3) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    batch_id CHAR(36) UNIQUE,
    UNIQUE (count_id, position),
    FOREIGN KEY (count_id) REFERENCES warehouse_count(id),
    FOREIGN KEY (batch_id) REFERENCES warehouse_batch(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_submission (
    count_id CHAR(36) PRIMARY KEY,
    actor_id CHAR(36) NOT NULL,
    submitted_at DATETIME(6) NOT NULL,
    FOREIGN KEY (count_id) REFERENCES warehouse_count(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_review (
    count_id CHAR(36) PRIMARY KEY,
    reviewer_id CHAR(36) NOT NULL,
    decision VARCHAR(12) NOT NULL,
    reason VARCHAR(200),
    reviewed_at DATETIME(6) NOT NULL,
    FOREIGN KEY (count_id) REFERENCES warehouse_count(id),
    FOREIGN KEY (reviewer_id) REFERENCES workshop_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS warehouse_count_adjustment (
    movement_id CHAR(36) PRIMARY KEY,
    reason VARCHAR(200) NOT NULL,
    FOREIGN KEY (movement_id) REFERENCES warehouse_stock_movement(id)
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

CREATE TABLE IF NOT EXISTS collector_sampling (
    collector_id CHAR(36) PRIMARY KEY,
    online_since DATETIME(6) NOT NULL,
    resume_at DATETIME(6),
    sample_session CHAR(36),
    sample_seq BIGINT,
    sampled_at DATETIME(6),
    received_at DATETIME(6),
    FOREIGN KEY (collector_id) REFERENCES collector(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO collector_sampling(collector_id, online_since)
SELECT c.id, COALESCE((SELECT MIN(r.received_at) FROM collector_receipt r
                      WHERE r.collector_id=c.id AND r.result='ACCEPTED'), c.last_heartbeat)
FROM collector c LEFT JOIN collector_sampling s ON s.collector_id=c.id
WHERE c.last_heartbeat IS NOT NULL AND s.collector_id IS NULL;

CREATE TABLE IF NOT EXISTS sample_receipt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    collector_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    heartbeat_seq BIGINT NOT NULL,
    sample_seq BIGINT NOT NULL,
    sampled_at VARCHAR(40) NOT NULL,
    sample_kind VARCHAR(8) NOT NULL,
    received_at DATETIME(6) NOT NULL,
    result VARCHAR(20) NOT NULL,
    new_packet BOOLEAN NOT NULL,
    FOREIGN KEY (collector_id) REFERENCES collector(id),
    INDEX packet (session_id, heartbeat_seq, new_packet)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS data_stale_alert (
    id CHAR(36) PRIMARY KEY,
    collector_id CHAR(36) NOT NULL,
    detected_at DATETIME(6) NOT NULL,
    baseline_at DATETIME(6) NOT NULL,
    last_sampled_at DATETIME(6),
    last_received_at DATETIME(6),
    recovered_at DATETIME(6),
    recovery_sample_seq BIGINT,
    recovery_sampled_at DATETIME(6),
    recovery_received_at DATETIME(6),
    recovery_session CHAR(36),
    active_collector CHAR(36) GENERATED ALWAYS AS (IF(recovered_at IS NULL, collector_id, NULL)) STORED,
    FOREIGN KEY (collector_id) REFERENCES collector(id),
    UNIQUE KEY active_alert (active_collector),
    INDEX collector_history (collector_id, detected_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS retired_ingest_session (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id CHAR(36) NOT NULL UNIQUE,
    subject_type VARCHAR(12) NOT NULL,
    subject_id CHAR(36) NOT NULL,
    started_at VARCHAR(40) NOT NULL,
    INDEX subject_history (subject_type, subject_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS work_order (
    id CHAR(36) PRIMARY KEY,
    number BIGINT AUTO_INCREMENT NOT NULL UNIQUE,
    alert_id CHAR(36) NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL,
    assignee_id CHAR(36),
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    FOREIGN KEY (assignee_id) REFERENCES workshop_user(id),
    INDEX work_order_history (created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS work_order_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    work_order_id CHAR(36) NOT NULL,
    action VARCHAR(20) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    from_status VARCHAR(20),
    to_status VARCHAR(20) NOT NULL,
    detail VARCHAR(1000),
    FOREIGN KEY (work_order_id) REFERENCES work_order(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id),
    INDEX work_order_timeline (work_order_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS monitoring_pause (
    id CHAR(36) PRIMARY KEY,
    host_id CHAR(36) NOT NULL,
    subject_type VARCHAR(12) NOT NULL,
    subject_id CHAR(36) NOT NULL,
    actor_id CHAR(36) NOT NULL,
    request_id CHAR(36) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    ends_at DATETIME(6) NOT NULL,
    actual_ended_at DATETIME(6),
    ended_by CHAR(36),
    end_reason VARCHAR(200),
    active_subject CHAR(36) GENERATED ALWAYS AS (IF(actual_ended_at IS NULL,subject_id,NULL)) STORED,
    FOREIGN KEY (host_id) REFERENCES host(id),
    FOREIGN KEY (actor_id) REFERENCES workshop_user(id),
    FOREIGN KEY (ended_by) REFERENCES workshop_user(id),
    UNIQUE KEY pause_request (actor_id, request_id),
    UNIQUE KEY direct_pause (subject_type, active_subject),
    INDEX host_pauses (host_id, actual_ended_at, ends_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS monitoring_resume (
    host_id CHAR(36) NOT NULL,
    subject_type VARCHAR(12) NOT NULL,
    subject_id CHAR(36) NOT NULL,
    resumed_at DATETIME(6) NOT NULL,
    waiting BOOLEAN NOT NULL,
    PRIMARY KEY (subject_type, subject_id),
    FOREIGN KEY (host_id) REFERENCES host(id),
    INDEX host_windows (host_id, waiting, resumed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
