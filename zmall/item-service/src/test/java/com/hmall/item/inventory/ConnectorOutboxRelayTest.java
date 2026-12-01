package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConnectorOutboxRelayTest {
    @Test void publishesOnlyCommittedEventsAndKeepsUnknownTransactionsForRetry() {
        MemoryStore store = new MemoryStore(event("committed", "xid-1"), event("rolled-back", "xid-2"),
                event("pending", "xid-3"), event("unknown", "xid-4"), event("local", null));
        List<String> published = new ArrayList<>();
        ConnectorOutboxRelay relay = new ConnectorOutboxRelay(store,
                xid -> "xid-1".equals(xid) ? GlobalCommitVerifier.CommitState.COMMITTED
                        : "xid-2".equals(xid) ? GlobalCommitVerifier.CommitState.ROLLED_BACK
                        : "xid-3".equals(xid) ? GlobalCommitVerifier.CommitState.PENDING
                        : GlobalCommitVerifier.CommitState.UNKNOWN,
                event -> published.add(event.getEventId()));

        assertEquals(2, relay.relayBatch(20));
        assertEquals(Arrays.asList("committed", "local"), published);
        assertEquals(Arrays.asList("rolled-back"), store.discarded);
        assertEquals(Arrays.asList("pending", "unknown"), store.retried);
        assertEquals(Arrays.asList("committed", "local"), store.delivered);
        assertEquals(Arrays.asList("committed"), store.commitProven);
    }

    @Test void publisherFailureSchedulesRetryAndNeverMarksEventDelivered() {
        MemoryStore store = new MemoryStore(event("event-1", "xid-1"));
        ConnectorOutboxRelay relay = new ConnectorOutboxRelay(store,
                xid -> GlobalCommitVerifier.CommitState.COMMITTED,
                event -> { throw new IllegalStateException("receiver unavailable"); });

        assertEquals(0, relay.relayBatch(1));
        assertEquals(Arrays.asList("event-1"), store.commitProven);
        assertEquals(Arrays.asList("event-1"), store.retried);
        assertTrue(store.delivered.isEmpty());
    }

    private static ConnectorOutboxRelay.Event event(String id, String xid) {
        return new ConnectorOutboxRelay.Event(id, "inventory.changed", 7, "101", 4, xid, "{\"stock_qty\":2}");
    }

    private static final class MemoryStore implements ConnectorOutboxRelay.Store {
        private final List<ConnectorOutboxRelay.Event> events;
        final List<String> commitProven = new ArrayList<>(), delivered = new ArrayList<>(), discarded = new ArrayList<>(), retried = new ArrayList<>();
        MemoryStore(ConnectorOutboxRelay.Event... events) { this.events = Arrays.asList(events); }
        public List<ConnectorOutboxRelay.Event> due(int limit) { return events.subList(0, Math.min(limit, events.size())); }
        public void markCommitProven(String eventId) { commitProven.add(eventId); }
        public void markDelivered(String eventId) { delivered.add(eventId); }
        public void markDiscarded(String eventId, String reason) { discarded.add(eventId); }
        public void retry(String eventId, String reason) { retried.add(eventId); }
    }
}
