package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.item.cache.ItemCacheCommitVerifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/** At-least-once invalidations, independently enabled from connector/history replay. */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "mallwork.item.sync-relay", name = "enabled", havingValue = "true")
public class ItemSyncRelay {
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier verifier;
    private final RabbitMqHelper mq;

    public ItemSyncRelay(JdbcTemplate jdbc, ItemCacheCommitVerifier verifier, RabbitMqHelper mq) {
        this.jdbc = jdbc;
        this.verifier = verifier;
        this.mq = mq;
    }

    @Scheduled(fixedDelayString = "${mallwork.item.sync-relay.delay-ms:1000}")
    public void deliver() {
        try { runBatch(); }
        catch (RuntimeException unavailable) {
            log.warn("商品同步投递暂不可用，事件保留待重试 ({})", unavailable.getClass().getSimpleName());
        }
    }

    public int runBatch() {
        var events = jdbc.queryForList("SELECT e.event_seq,e.event_id,e.item_id,e.global_xid,"
                + "COALESCE(d.commit_proven,FALSE) AS proven,COALESCE(d.attempts,0) AS attempts "
                + "FROM item_sync_event e LEFT JOIN item_sync_delivery d ON d.event_seq=e.event_seq "
                + "WHERE d.event_seq IS NULL OR (d.status='PENDING' AND d.next_attempt_at<=NOW(6)) "
                + "ORDER BY COALESCE(d.next_attempt_at,e.created_at),e.event_seq LIMIT 32");
        int delivered = 0;
        for (var event : events) {
            long seq = ((Number) event.get("event_seq")).longValue();
            long itemId = ((Number) event.get("item_id")).longValue();
            int attempts = ((Number) event.get("attempts")).intValue();
            try {
                String xid = (String) event.get("global_xid");
                Object proven = event.get("proven");
                boolean alreadyProven = Boolean.TRUE.equals(proven) || (proven instanceof Number && ((Number) proven).intValue() != 0);
                if (!alreadyProven && xid != null && verifier.status(xid) != GlobalCommitVerifier.CommitState.COMMITTED) {
                    retry(seq, attempts, "GLOBAL_UNCONFIRMED");
                    continue;
                }
                // Persist proof before publishing. Python can safely read the product only once
                // every visible global mutation has this proof.
                jdbc.update("INSERT INTO item_sync_delivery(event_seq,commit_proven) VALUES(?,TRUE) "
                        + "ON DUPLICATE KEY UPDATE commit_proven=TRUE", seq);
                mq.sendConfirmed(MqConstants.ITEM_SYNC_EXCHANGE, MqConstants.ITEM_SYNC_UPSERT_KEY,
                        Map.of("itemId", itemId, "eventId", event.get("event_id"), "revision", seq));
                jdbc.update("UPDATE item_sync_delivery SET status='DELIVERED',last_error_code=NULL WHERE event_seq=?", seq);
                delivered++;
                log.info("商品同步事件已确认投递: itemId={}, revision={}", itemId, seq);
            } catch (RuntimeException failed) {
                retry(seq, attempts, "DELIVERY_FAILED");
                log.warn("商品同步事件待重试: itemId={}, revision={}, error={}", itemId, seq, failed.getClass().getSimpleName());
            }
        }
        return delivered;
    }

    private void retry(long seq, int attempts, String reason) {
        int seconds = 1 << Math.min(Math.max(attempts, 0), 8);
        jdbc.update("INSERT INTO item_sync_delivery(event_seq,attempts,next_attempt_at,last_error_code) "
                + "VALUES(?,1,DATE_ADD(NOW(6),INTERVAL ? SECOND),?) ON DUPLICATE KEY UPDATE "
                + "attempts=IF(status='PENDING',LEAST(attempts+1,2147483647),attempts),"
                + "next_attempt_at=IF(status='PENDING',DATE_ADD(NOW(6),INTERVAL ? SECOND),next_attempt_at),"
                + "last_error_code=IF(status='PENDING',?,last_error_code)", seq, seconds, reason, seconds, reason);
    }
}
