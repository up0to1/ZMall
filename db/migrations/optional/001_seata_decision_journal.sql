-- Seata 1.5.2 DB-store database ONLY, not item/trade databases.
-- Opt-in deployment prerequisite; never run automatically on an existing TC.
-- 8 = AsyncCommitting: irreversible commit decision (AT phase two cleans undo logs).
-- 9 = Committed; 11/13 = Rollbacked/TimeoutRollbacked. Missing/Finished is NOT proof.
-- Retain this journal independently of TC session cleanup; do not truncate/backfill guesses.
DELIMITER ;;
CREATE TABLE IF NOT EXISTS mallwork_global_decision (
  xid VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  decision VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  seata_status TINYINT NOT NULL,
  application_id VARCHAR(32),
  decided_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  CONSTRAINT ck_mallwork_tc_decision CHECK (
    (decision='COMMITTED' AND seata_status IN (8,9)) OR
    (decision='ROLLED_BACK' AND seata_status IN (11,13))
  )
) ENGINE=InnoDB;;
CREATE TRIGGER mallwork_tc_decision_insert AFTER INSERT ON global_table FOR EACH ROW
BEGIN
  IF NEW.status IN (8,9,11,13) THEN
    INSERT INTO mallwork_global_decision(xid,decision,seata_status,application_id)
    VALUES(NEW.xid,IF(NEW.status IN (8,9),'COMMITTED','ROLLED_BACK'),NEW.status,NEW.application_id);
  END IF;
END;;
CREATE TRIGGER mallwork_tc_decision_update AFTER UPDATE ON global_table FOR EACH ROW
BEGIN
  IF NEW.status IN (8,9,11,13) THEN
    IF EXISTS(SELECT 1 FROM mallwork_global_decision WHERE xid=NEW.xid
      AND decision<>IF(NEW.status IN (8,9),'COMMITTED','ROLLED_BACK')) THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Conflicting durable Seata decision';
    END IF;
    INSERT INTO mallwork_global_decision(xid,decision,seata_status,application_id)
    VALUES(NEW.xid,IF(NEW.status IN (8,9),'COMMITTED','ROLLED_BACK'),NEW.status,NEW.application_id)
    ON DUPLICATE KEY UPDATE xid=xid;
  END IF;
END;;
DELIMITER ;
