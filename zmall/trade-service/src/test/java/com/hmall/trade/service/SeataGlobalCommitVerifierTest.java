package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.model.GlobalStatus;
import io.seata.core.model.TransactionManager;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeataGlobalCommitVerifierTest {
    @Test void actualSeataStatusesRequirePositiveTerminalProof() throws Exception {
        Object[][] cases={
                {GlobalStatus.Committed,CommitState.COMMITTED},
                {GlobalStatus.Rollbacked,CommitState.ROLLED_BACK},
                {GlobalStatus.TimeoutRollbacked,CommitState.ROLLED_BACK},
                {GlobalStatus.Begin,CommitState.PENDING},
                {GlobalStatus.Committing,CommitState.PENDING},
                {GlobalStatus.CommitRetrying,CommitState.PENDING},
                {GlobalStatus.Rollbacking,CommitState.PENDING},
                {GlobalStatus.RollbackRetrying,CommitState.PENDING},
                {GlobalStatus.TimeoutRollbacking,CommitState.PENDING},
                {GlobalStatus.TimeoutRollbackRetrying,CommitState.PENDING},
                {GlobalStatus.AsyncCommitting,CommitState.PENDING},
                {GlobalStatus.Finished,CommitState.UNKNOWN},
                {GlobalStatus.UnKnown,CommitState.UNKNOWN},
                {GlobalStatus.CommitFailed,CommitState.UNKNOWN},
                {GlobalStatus.RollbackFailed,CommitState.UNKNOWN},
                {GlobalStatus.TimeoutRollbackFailed,CommitState.UNKNOWN},
                {GlobalStatus.CommitRetryTimeout,CommitState.UNKNOWN},
                {GlobalStatus.RollbackRetryTimeout,CommitState.UNKNOWN}
        };
        for(Object[] entry:cases) {
            var manager=mock(TransactionManager.class); when(manager.getStatus("test-xid")).thenReturn((GlobalStatus)entry[0]);
            var verifier=new SeataGlobalCommitVerifier(manager);
            assertEquals(entry[1],verifier.status("test-xid"),entry[0].toString());
            assertEquals(entry[1]==CommitState.COMMITTED,verifier.committed("test-xid"));
        }
    }
    @Test void queryFailureAndEmptyXidCannotMasqueradeAsGlobalCommit() throws Exception {
        var manager=mock(TransactionManager.class); when(manager.getStatus("offline-xid")).thenThrow(new IllegalStateException("TC offline"));
        var verifier=new SeataGlobalCommitVerifier(manager);
        assertEquals(CommitState.UNKNOWN,verifier.status("offline-xid"));
        assertEquals(CommitState.UNKNOWN,verifier.status(""));
        assertEquals(CommitState.COMMITTED,verifier.status(null)); // No XID represents a locally committed persisted row.
    }
}
