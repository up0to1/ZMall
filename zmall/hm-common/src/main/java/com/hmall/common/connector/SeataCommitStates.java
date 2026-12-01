package com.hmall.common.connector;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;

/** Seata 1.5.2 decision policy shared without making common depend on a Seata client. */
public final class SeataCommitStates {
    private SeataCommitStates() { }
    public static CommitState rpc(String status) {
        if(status==null)return CommitState.UNKNOWN;
        switch(status) {
            case "Committed":return CommitState.COMMITTED;
            case "Rollbacked":case "TimeoutRollbacked":return CommitState.ROLLED_BACK;
            case "Begin":case "Committing":case "CommitRetrying":case "Rollbacking":case "RollbackRetrying":
            case "TimeoutRollbacking":case "TimeoutRollbackRetrying":case "AsyncCommitting":return CommitState.PENDING;
            default:return CommitState.UNKNOWN;
        }
    }
    public static CommitState journal(String decision,int status) {
        if("COMMITTED".equals(decision)&&(status==8||status==9))return CommitState.COMMITTED;
        if("ROLLED_BACK".equals(decision)&&(status==11||status==13))return CommitState.ROLLED_BACK;
        return CommitState.UNKNOWN;
    }
}
