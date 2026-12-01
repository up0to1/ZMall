package com.hmall.item.inventory;

import com.hmall.item.cache.ItemCacheCommitVerifier;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ItemCacheCommitVerifierTest {
    @Test void journalProofHasPriorityAndRpcUnknownNeverBecomesCommit() throws Exception {
        var tc=mock(TransactionManager.class);when(tc.getStatus("xid")).thenThrow(new IllegalStateException("offline"));
        assertEquals(CommitState.COMMITTED,new ItemCacheCommitVerifier(()->tc,xid->CommitState.COMMITTED).status("xid"));
        assertEquals(CommitState.UNKNOWN,new ItemCacheCommitVerifier(()->tc,xid->CommitState.UNKNOWN).status("xid"));
        for(GlobalStatus status:new GlobalStatus[]{GlobalStatus.Finished,GlobalStatus.UnKnown,GlobalStatus.CommitFailed}) {
            doReturn(status).when(tc).getStatus("xid");
            assertEquals(CommitState.UNKNOWN,new ItemCacheCommitVerifier(()->tc,xid->CommitState.UNKNOWN).status("xid"));
        }
    }
    @Test void actualSeataTerminalAndPendingStatusesAreMappedConservatively() throws Exception {
        var tc=mock(TransactionManager.class);var verifier=new ItemCacheCommitVerifier(()->tc,xid->CommitState.UNKNOWN);
        Object[][] cases={{GlobalStatus.Committed,CommitState.COMMITTED},{GlobalStatus.Rollbacked,CommitState.ROLLED_BACK},
                {GlobalStatus.TimeoutRollbacked,CommitState.ROLLED_BACK},{GlobalStatus.AsyncCommitting,CommitState.PENDING},
                {GlobalStatus.Begin,CommitState.PENDING},{GlobalStatus.Rollbacking,CommitState.PENDING}};
        for(var pair:cases){when(tc.getStatus("xid")).thenReturn((GlobalStatus)pair[0]);assertEquals(pair[1],verifier.status("xid"));}
        assertEquals(CommitState.UNKNOWN,verifier.status(""));assertEquals(CommitState.COMMITTED,verifier.status(null));
    }
}
