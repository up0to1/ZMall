-- Copy legacy delivery state to its sole owner before any legacy column is dropped.
-- Event facts are retained. Ambiguous/in-flight legacy states are conservatively retried;
-- receivers deduplicate by event_id and the relay still verifies any global XID.

INSERT INTO connector_outbox_delivery
  (event_id,commit_proven,status,attempts,next_attempt_at,last_error_code,delivered_at)
SELECT o.event_id,FALSE,
       CASE WHEN o.status IN ('DELIVERED','SUCCESS') THEN 'DELIVERED'
            WHEN o.status IN ('DISCARDED','CANCELED','CANCELLED') THEN 'DISCARDED'
            ELSE 'PENDING' END,
       GREATEST(COALESCE(o.attempts,0),0),
       COALESCE(o.next_attempt_at,o.created_at),o.last_error_code,o.delivered_at
FROM connector_outbox o
LEFT JOIN connector_outbox_delivery d ON d.event_id=o.event_id
WHERE d.event_id IS NULL;
