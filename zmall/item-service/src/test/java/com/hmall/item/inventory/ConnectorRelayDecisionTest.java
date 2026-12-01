package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConnectorRelayDecisionTest {
    @Test void onlyProvenCommitCanPublishAndProvenRollbackCanBeDiscarded() {
        assertEquals(ConnectorRelayDecision.Action.PUBLISH, ConnectorRelayDecision.decide(null, CommitState.UNKNOWN));
        assertEquals(ConnectorRelayDecision.Action.PUBLISH, ConnectorRelayDecision.decide("xid-commit", CommitState.COMMITTED));
        assertEquals(ConnectorRelayDecision.Action.DISCARD, ConnectorRelayDecision.decide("xid-rollback", CommitState.ROLLED_BACK));
        assertEquals(ConnectorRelayDecision.Action.RETRY, ConnectorRelayDecision.decide("xid-pending", CommitState.PENDING));
        assertEquals(ConnectorRelayDecision.Action.RETRY, ConnectorRelayDecision.decide("xid-unknown", CommitState.UNKNOWN));
    }
}
