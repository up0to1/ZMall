-- Trade database: retain only positive terminal decisions; never infer commit from missing TC state.
CREATE TABLE IF NOT EXISTS inventory_global_decision (
  xid VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  terminal_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  proof_source VARCHAR(32) NOT NULL DEFAULT 'seata-tc',
  verified_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  CONSTRAINT ck_inventory_global_terminal CHECK (terminal_state IN ('COMMITTED','ROLLED_BACK'))
) ENGINE=InnoDB;
