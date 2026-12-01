CREATE TABLE recommendation_source_sync (
  instance_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT NOT NULL,
  client_id VARCHAR(128) NOT NULL,
  buyer_id VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  active BOOLEAN NOT NULL DEFAULT FALSE,
  revoke_pending BOOLEAN NOT NULL DEFAULT FALSE,
  account_version BIGINT NULL,
  account_role INT NULL,
  password_version VARCHAR(43) CHARACTER SET ascii COLLATE ascii_bin NULL,
  PRIMARY KEY (instance_id, user_id)
) ENGINE=InnoDB;

CREATE TABLE recommendation_source_consent (
  instance_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT NOT NULL,
  store_id BIGINT NOT NULL,
  consent_active BOOLEAN NOT NULL DEFAULT FALSE,
  revision BIGINT NOT NULL DEFAULT 0,
  policy_version VARCHAR(64) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (instance_id, user_id, store_id)
) ENGINE=InnoDB;

CREATE TABLE recommendation_source_outbox (
  event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  instance_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT NOT NULL,
  store_id BIGINT NOT NULL,
  consent_revision BIGINT NOT NULL,
  merchant_user_id BIGINT NOT NULL,
  payload TEXT NOT NULL,
  state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
  attempts INT NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (event_id),
  KEY recommendation_source_due (instance_id, state, next_attempt_at),
  KEY recommendation_source_subject (instance_id, user_id, store_id)
) ENGINE=InnoDB;
