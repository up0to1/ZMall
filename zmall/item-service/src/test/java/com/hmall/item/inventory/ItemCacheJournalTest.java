package com.hmall.item.inventory;

import com.hmall.item.cache.ItemCacheJournal;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ItemCacheJournalTest {
    @Test void onlyMatchingTerminalJournalDecisionsProveCommitOrRollback() throws Exception {
        try(var fixture=MysqlFixture.open()) {
            fixture.execute("CREATE TABLE mallwork_global_decision(xid VARCHAR(128) PRIMARY KEY,decision VARCHAR(20),seata_status INT)");
            fixture.execute("INSERT INTO mallwork_global_decision VALUES('committed','COMMITTED',9),('async','COMMITTED',8),('rolled','ROLLED_BACK',11),('mismatch','COMMITTED',11),('pending','PENDING',1)");
            var journal=new ItemCacheJournal(fixture.newDataSource());
            assertEquals(CommitState.COMMITTED,journal.status("committed"));assertEquals(CommitState.COMMITTED,journal.status("async"));
            assertEquals(CommitState.ROLLED_BACK,journal.status("rolled"));
            for(String xid:new String[]{"mismatch","pending","absent","", "x".repeat(129)})assertEquals(CommitState.UNKNOWN,journal.status(xid));
            fixture.execute("DROP TABLE mallwork_global_decision");assertEquals(CommitState.UNKNOWN,journal.status("committed"));
        }
    }
    @Test void journalPoolRequiresExplicitMySqlCredentials() {
        assertThrows(IllegalArgumentException.class,()->new ItemCacheJournal("jdbc:h2:mem:test","user","password"));
        assertThrows(IllegalArgumentException.class,()->new ItemCacheJournal("jdbc:mysql://localhost/test","", "password"));
        assertThrows(IllegalArgumentException.class,()->new ItemCacheJournal("jdbc:mysql://localhost/test","user", ""));
    }
}
