-- hm-trade. The existing dispute is the case header and serializes all transitions.
CREATE TABLE IF NOT EXISTS order_dispute_step (
    dispute_id BIGINT NOT NULL,
    revision INT NOT NULL,
    actor_id BIGINT NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    action VARCHAR(24) NOT NULL,
    phase VARCHAR(24) NOT NULL,
    note VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (dispute_id, revision),
    KEY idx_dispute_step_time (created_at, dispute_id, revision),
    CONSTRAINT fk_dispute_step_case FOREIGN KEY (dispute_id) REFERENCES order_dispute(id),
    CONSTRAINT chk_dispute_step_revision CHECK (revision > 0),
    CONSTRAINT chk_dispute_step_phase CHECK (phase IN ('OPEN','REVIEW','WAIT_BUYER','WAIT_MERCHANT','DECIDED','CLOSED')),
    CONSTRAINT chk_dispute_step_action CHECK (
        (actor_type='PLATFORM' AND action IN ('ACCEPT','ASK_BUYER','ASK_MERCHANT','UPHOLD','DISMISS','MEDIATE','CLOSE'))
        OR (actor_type='BUYER' AND action='EVIDENCE')
        OR (actor_type='MERCHANT' AND action='REPLY'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
