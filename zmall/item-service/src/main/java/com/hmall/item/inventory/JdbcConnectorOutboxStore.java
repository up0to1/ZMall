package com.hmall.item.inventory;

import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;

/** MySQL delivery adapter. It leases only in a short local transaction and never holds locks over HTTP. */
public final class JdbcConnectorOutboxStore implements ConnectorOutboxRelay.Store {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate claims;

    public JdbcConnectorOutboxStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.claims = new TransactionTemplate(Objects.requireNonNull(manager, "manager"));
        this.claims.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.claims.setTimeout(10);
    }

    @Override public List<ConnectorOutboxRelay.Event> due(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Relay batch size must be between 1 and 100");
        assertOutsideProducerTransaction();
        return claims.execute(status -> {
            List<ConnectorOutboxRelay.Event> rows = jdbc.query(
                    "SELECT o.event_id,o.event_type,o.merchant_id,o.resource_id,o.resource_revision,o.global_xid,CAST(o.payload AS CHAR) "
                            + "FROM connector_outbox o LEFT JOIN connector_outbox_delivery d ON d.event_id=o.event_id "
                            + "WHERE d.event_id IS NULL OR (d.status='PENDING' AND d.next_attempt_at<=NOW(6)) "
                            + "OR (d.status='IN_FLIGHT' AND d.lease_until<=NOW(6)) "
                            + "ORDER BY COALESCE(d.next_attempt_at,o.created_at),o.event_id LIMIT ? FOR UPDATE SKIP LOCKED",
                    (rs, row) -> new ConnectorOutboxRelay.Event(rs.getString(1), rs.getString(2), rs.getLong(3),
                            rs.getString(4), rs.getLong(5), rs.getString(6), rs.getString(7)), limit);
            for (ConnectorOutboxRelay.Event event : rows) {
                jdbc.update("INSERT INTO connector_outbox_delivery(event_id,status,lease_until) VALUES(?,'IN_FLIGHT',DATE_ADD(NOW(6),INTERVAL 60 SECOND)) "
                                + "ON DUPLICATE KEY UPDATE status='IN_FLIGHT',lease_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND)",
                        event.getEventId());
            }
            return rows;
        });
    }

    @Override public void markCommitProven(String eventId) {
        jdbc.update("UPDATE connector_outbox_delivery SET commit_proven=TRUE WHERE event_id=? AND status='IN_FLIGHT'", eventId);
    }

    @Override public void markDelivered(String eventId) {
        jdbc.update("UPDATE connector_outbox_delivery SET status='DELIVERED',delivered_at=NOW(6),lease_until=NULL,last_error_code=NULL "
                + "WHERE event_id=? AND status='IN_FLIGHT'", eventId);
    }

    @Override public void markDiscarded(String eventId, String reason) {
        jdbc.update("UPDATE connector_outbox_delivery SET status='DISCARDED',lease_until=NULL,last_error_code=? "
                + "WHERE event_id=? AND status='IN_FLIGHT'", safeReason(reason), eventId);
    }

    @Override public void retry(String eventId, String reason) {
        jdbc.update("UPDATE connector_outbox_delivery SET status='PENDING',attempts=LEAST(attempts+1,2147483647), "
                        + "next_attempt_at=DATE_ADD(NOW(6),INTERVAL LEAST(POW(2,LEAST(attempts,8)),256) SECOND), "
                        + "lease_until=NULL,last_error_code=? WHERE event_id=? AND status='IN_FLIGHT'",
                safeReason(reason), eventId);
    }

    private static String safeReason(String reason) {
        if (reason == null || !reason.matches("[A-Z0-9_]{1,64}")) throw new IllegalArgumentException("Invalid relay reason");
        return reason;
    }

    private static void assertOutsideProducerTransaction() {
        if (RootContext.getXID() != null || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Connector relay must run outside producer transactions");
        }
    }
}
