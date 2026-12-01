package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier;

import java.util.List;
import java.util.Objects;

/**
 * At-least-once outbox dispatcher. Store.due must atomically lease rows; receivers deduplicate by eventId.
 * It deliberately knows nothing about HTTP or credentials so transport can fail closed independently.
 */
public final class ConnectorOutboxRelay {
    public interface Store {
        /** Atomically leases at most {@code limit} due events and returns their immutable source facts. */
        List<Event> due(int limit);
        void markCommitProven(String eventId);
        void markDelivered(String eventId);
        void markDiscarded(String eventId, String reason);
        void retry(String eventId, String reason);
    }
    @FunctionalInterface public interface Publisher { void publish(Event event); }

    public static final class Event {
        private final String eventId, eventType, resourceId, globalXid, payload;
        private final long merchantId, resourceRevision;
        public Event(String eventId, String eventType, long merchantId, String resourceId,
                     long resourceRevision, String globalXid, String payload) {
            if (blank(eventId) || blank(eventType) || merchantId <= 0 || blank(resourceId)
                    || resourceRevision < 0 || blank(payload)) throw new IllegalArgumentException("Invalid connector event");
            this.eventId = eventId; this.eventType = eventType; this.merchantId = merchantId;
            this.resourceId = resourceId; this.resourceRevision = resourceRevision;
            this.globalXid = globalXid; this.payload = payload;
        }
        public String getEventId() { return eventId; }
        public String getEventType() { return eventType; }
        public long getMerchantId() { return merchantId; }
        public String getResourceId() { return resourceId; }
        public long getResourceRevision() { return resourceRevision; }
        public String getGlobalXid() { return globalXid; }
        public String getPayload() { return payload; }
        private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    }

    private final Store store;
    private final GlobalCommitVerifier commits;
    private final Publisher publisher;

    public ConnectorOutboxRelay(Store store, GlobalCommitVerifier commits, Publisher publisher) {
        this.store = Objects.requireNonNull(store, "store");
        this.commits = Objects.requireNonNull(commits, "commits");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
    }

    public int relayBatch(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Relay batch size must be between 1 and 100");
        List<Event> events = store.due(limit);
        if (events == null || events.size() > limit) throw new IllegalStateException("Invalid due event batch");
        int delivered = 0;
        for (Event event : events) {
            GlobalCommitVerifier.CommitState state = null;
            if (event.getGlobalXid() != null) {
                try { state = commits.status(event.getGlobalXid()); }
                catch (RuntimeException unavailable) { state = GlobalCommitVerifier.CommitState.UNKNOWN; }
            }
            ConnectorRelayDecision.Action action = ConnectorRelayDecision.decide(event.getGlobalXid(), state);
            if (action == ConnectorRelayDecision.Action.DISCARD) {
                store.markDiscarded(event.getEventId(), "GLOBAL_ROLLBACK");
                continue;
            }
            if (action == ConnectorRelayDecision.Action.RETRY) {
                store.retry(event.getEventId(), "GLOBAL_STATE_UNCONFIRMED");
                continue;
            }
            try {
                if (event.getGlobalXid() != null) store.markCommitProven(event.getEventId());
                publisher.publish(event);
                store.markDelivered(event.getEventId());
                delivered++;
            } catch (RuntimeException unavailable) {
                store.retry(event.getEventId(), "DELIVERY_FAILED");
            }
        }
        return delivered;
    }
}
