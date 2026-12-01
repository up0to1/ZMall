package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.seata.core.model.GlobalStatus;
import io.seata.core.model.TransactionManager;

class SeataDecisionJournalTest {
    private void install(TradeInventoryFixture db) throws Exception {
        db.jdbc.execute("CREATE TABLE global_table (xid VARCHAR(128) PRIMARY KEY,status TINYINT NOT NULL,application_id VARCHAR(32)) ENGINE=InnoDB");
        Path root=Path.of("").toAbsolutePath();
        while(root!=null && !Files.isDirectory(root.resolve("db/migrations"))) root=root.getParent();
        assertNotNull(root);
        Path migration=root.resolve("db/migrations/optional/001_seata_decision_journal.sql");
        assertTrue(Files.isRegularFile(migration),"TC decision journal migration must exist");
        String sql=Files.readString(migration);
        for(String statement:sql.replace("DELIMITER ;;", "").replace("DELIMITER ;", "").split(";;"))
            if(!statement.isBlank()) db.jdbc.execute(statement);
    }
    @Test void commitDecisionSurvivesSessionCleanupAndClientRestart() throws Exception {
        try(var db=new TradeInventoryFixture()) {
            install(db);
            db.jdbc.update("INSERT INTO global_table VALUES ('tc:1',1,'trade-service')");
            assertEquals(0,db.count("SELECT COUNT(*) FROM mallwork_global_decision"));
            db.jdbc.update("UPDATE global_table SET status=8 WHERE xid='tc:1'");
            db.jdbc.update("DELETE FROM global_table WHERE xid='tc:1'");
            assertEquals("COMMITTED",db.jdbc.queryForObject("SELECT decision FROM mallwork_global_decision WHERE xid='tc:1'",String.class));
            assertEquals(8,db.jdbc.queryForObject("SELECT seata_status FROM mallwork_global_decision WHERE xid='tc:1'",Integer.class));
            var tc=mock(TransactionManager.class); when(tc.getStatus("tc:1")).thenReturn(GlobalStatus.Finished);
            var restarted=new SeataGlobalCommitVerifier(tc,new SeataDecisionJournal(db.jdbc.getDataSource()));
            assertEquals(CommitState.COMMITTED,restarted.status("tc:1"));
            assertEquals(CommitState.UNKNOWN,restarted.status("never-recorded"));
        }
    }
    @Test void rolledBackDatabaseWriteCannotCreateCommitProof() throws Exception {
        try(var db=new TradeInventoryFixture()) {
            install(db); db.jdbc.update("INSERT INTO global_table VALUES ('tc:2',1,'trade-service')");
            db.tx.execute(s->{db.jdbc.update("UPDATE global_table SET status=8 WHERE xid='tc:2'"); s.setRollbackOnly(); return null;});
            assertEquals(0,db.count("SELECT COUNT(*) FROM mallwork_global_decision"));
            db.jdbc.update("UPDATE global_table SET status=11 WHERE xid='tc:2'");
            db.jdbc.update("DELETE FROM global_table WHERE xid='tc:2'");
            assertEquals("ROLLED_BACK",db.jdbc.queryForObject("SELECT decision FROM mallwork_global_decision WHERE xid='tc:2'",String.class));
        }
    }
    @Test void unknownFailedAndPendingDeletionDoNotInventProof() throws Exception {
        try(var db=new TradeInventoryFixture()) {
            install(db);
            for(int state:new int[]{0,1,2,3,4,5,6,7,10,12,14,15,16,17}) {
                db.jdbc.update("INSERT INTO global_table VALUES (?,?,'trade-service')","tc:"+state,state);
                db.jdbc.update("DELETE FROM global_table WHERE xid=?","tc:"+state);
            }
            assertEquals(0,db.count("SELECT COUNT(*) FROM mallwork_global_decision"));
        }
    }
    @Test void contradictoryDecisionBlocksTcMutationInsteadOfOverwritingEvidence() throws Exception {
        try(var db=new TradeInventoryFixture()) {
            install(db); db.jdbc.update("INSERT INTO global_table VALUES ('tc:3',8,'trade-service')");
            assertThrows(org.springframework.dao.DataAccessException.class,()->db.jdbc.update("UPDATE global_table SET status=11 WHERE xid='tc:3'"));
            assertEquals("COMMITTED",db.jdbc.queryForObject("SELECT decision FROM mallwork_global_decision WHERE xid='tc:3'",String.class));
        }
    }
    @Test void unavailableJournalAndTcFailClosed() throws Exception {
        try(var db=new TradeInventoryFixture()) {
            var tc=mock(TransactionManager.class); when(tc.getStatus(anyString())).thenThrow(new IllegalStateException("offline"));
            var reader=new SeataDecisionJournal(db.jdbc.getDataSource()); // Deliberately missing journal table.
            assertEquals(CommitState.UNKNOWN,new SeataGlobalCommitVerifier(tc,reader).status("tc:missing"));
        }
    }
}
