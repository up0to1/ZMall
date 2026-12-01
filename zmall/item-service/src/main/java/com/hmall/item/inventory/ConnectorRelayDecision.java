package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;

/** Fail-closed decision for connector events; an absent xid is safe only after the outbox row is locally visible. */
public final class ConnectorRelayDecision {
    public enum Action { PUBLISH, DISCARD, RETRY }

    private ConnectorRelayDecision() { }

    public static Action decide(String xid, CommitState state) {
        if (xid == null) return Action.PUBLISH;
        if (state == CommitState.COMMITTED) return Action.PUBLISH;
        if (state == CommitState.ROLLED_BACK) return Action.DISCARD;
        return Action.RETRY;
    }
}
